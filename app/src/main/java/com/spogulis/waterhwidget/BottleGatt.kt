package com.spogulis.waterhwidget

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import java.time.Duration
import java.time.LocalDateTime

/**
 * One sync with the bottle over BLE (protocol: [BottleProtocol]).
 *
 * connect → bottle info → fix the clock if it drifted → read sips →
 * [persist] (must store them durably) → ack (the bottle deletes them) →
 * [afterAck] (upload; returns Garmin's total and goal) → set the bottle's goal
 * if it differs → show the total on the bottle → disconnect.
 * The ack is sent only after [persist] returned, so sips are never lost.
 */
class BottleGatt(private val ctx: Context, private val mac: String) {

    class BottleException(message: String) : Exception(message)

    data class Result(
        val info: BottleProtocol.Info?,
        val sips: Int,
        val clockFixed: Boolean,
        /** Goal written to the bottle this session, or null if left unchanged. */
        val goalSet: Int? = null,
    )

    /** What [sync]'s afterAck hands back: Garmin's today total and dynamic goal. */
    data class Display(val todayMl: Int, val goalMl: Int)

    private val packets = Channel<ByteArray>(Channel.UNLIMITED)
    private var connected = CompletableDeferred<Boolean>()
    private var servicesFound = CompletableDeferred<Boolean>()
    private var mtuDone = CompletableDeferred<Int>()
    private var descriptorDone = CompletableDeferred<Boolean>()
    private var writeDone = CompletableDeferred<Boolean>()

    // Step-by-step log of the last session, shown in settings for diagnosis.
    private val t0 = System.currentTimeMillis()
    private val traceLines = mutableListOf<String>()
    val trace: String get() = synchronized(traceLines) { traceLines.joinToString("\n") }

    private fun log(msg: String) {
        val t = System.currentTimeMillis() - t0
        synchronized(traceLines) { if (traceLines.size < 80) traceLines += "%5.1fs %s".format(t / 1000.0, msg) }
    }

    private fun ByteArray.hex(max: Int = 48): String =
        take(max).joinToString(" ") { "%02x".format(it) } + if (size > max) " …(${size}B)" else ""

    private val callback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
            log("state $newState status $status")
            if (newState == BluetoothProfile.STATE_CONNECTED) connected.complete(true)
            else {
                connected.complete(false)
                servicesFound.complete(false)
                descriptorDone.complete(false)
                writeDone.complete(false)
                packets.close()
            }
        }

        override fun onMtuChanged(gatt: BluetoothGatt, mtu: Int, status: Int) {
            log("mtu $mtu status $status")
            mtuDone.complete(mtu)
        }

        override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
            log("services status $status: " + gatt.services.joinToString { it.uuid.toString().substring(4, 8) })
            servicesFound.complete(status == BluetoothGatt.GATT_SUCCESS)
        }

        override fun onDescriptorWrite(gatt: BluetoothGatt, d: BluetoothGattDescriptor, status: Int) {
            log("cccd written status $status")
            descriptorDone.complete(status == BluetoothGatt.GATT_SUCCESS)
        }

        override fun onCharacteristicWrite(
            gatt: BluetoothGatt, c: BluetoothGattCharacteristic, status: Int,
        ) {
            log("write done status $status")
            writeDone.complete(status == BluetoothGatt.GATT_SUCCESS)
        }

        // Android 13+ calls this one with the value...
        override fun onCharacteristicChanged(
            gatt: BluetoothGatt, c: BluetoothGattCharacteristic, value: ByteArray,
        ) {
            log("<< ${c.uuid.toString().substring(4, 8)} ${value.hex()}")
            packets.trySend(value.copyOf())
        }

        // ...older versions only this one.
        @Deprecated("Deprecated in Java")
        override fun onCharacteristicChanged(gatt: BluetoothGatt, c: BluetoothGattCharacteristic) {
            if (Build.VERSION.SDK_INT >= 33) return
            @Suppress("DEPRECATION")
            val v = c.value?.copyOf() ?: return
            log("<< (old api) ${c.uuid.toString().substring(4, 8)} ${v.hex()}")
            packets.trySend(v)
        }
    }

    fun hasPermission(): Boolean =
        Build.VERSION.SDK_INT < 31 ||
            ctx.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) ==
            PackageManager.PERMISSION_GRANTED

    @SuppressLint("MissingPermission")   // checked in hasPermission()
    suspend fun sync(
        persist: (List<BottleProtocol.Sip>, BottleProtocol.Info?) -> Unit,
        afterAck: suspend () -> Display?,
    ): Result {
        if (!hasPermission()) throw BottleException("Bluetooth permission not granted")
        val adapter = (ctx.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter
            ?: throw BottleException("no Bluetooth on this phone")
        if (!adapter.isEnabled) throw BottleException("Bluetooth is off")
        val device = try {
            adapter.getRemoteDevice(mac.uppercase())
        } catch (e: IllegalArgumentException) {
            throw BottleException("bad bottle address $mac")
        }

        val version = runCatching { ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName }.getOrNull()
        log("app $version, Android ${Build.VERSION.SDK_INT}, connecting $mac")
        val gatt = device.connectGatt(ctx, false, callback, BluetoothDevice.TRANSPORT_LE)
            ?: throw BottleException("could not start a Bluetooth connection")
        try {
            val ok = withTimeoutOrNull(CONNECT_TIMEOUT_MS) { connected.await() }
            if (ok != true) throw BottleException("bottle not reachable (out of range, or the WaterH app is connected)")

            // A bigger MTU brings the whole sip dump in one or two notifications.
            gatt.requestMtu(247)
            withTimeoutOrNull(3_000) { mtuDone.await() }

            gatt.discoverServices()
            if (withTimeoutOrNull(10_000) { servicesFound.await() } != true) {
                throw BottleException("bottle services not found")
            }
            val notify = gatt.getService(BottleProtocol.SERVICE_NOTIFY)
                ?.getCharacteristic(BottleProtocol.CHAR_NOTIFY)
            val write = gatt.getService(BottleProtocol.SERVICE_WRITE)
                ?.getCharacteristic(BottleProtocol.CHAR_WRITE)
            if (notify == null || write == null) throw BottleException("not a WaterH bottle (no ffe4/ffe9)")
            enableNotifications(gatt, notify)

            // 1. bottle info (battery, clock, today counter)
            // The bottle ignores a command sent right as notifications go on (seen
            // 2026-12-13: first GT ff unanswered, every later command answered).
            delay(500)
            var info: BottleProtocol.Info? = null
            for (attempt in 1..2) {
                send(gatt, write, BottleProtocol.cmdBottleInfo())
                info = awaitPacket(2_000) { BottleProtocol.parseInfo(it) }
                if (info != null) break
                log("no bottle-info reply (try $attempt)")
            }
            if (info != null) log("info: $info")
            val now = LocalDateTime.now()
            val drift = info?.clock?.let { BottleProtocol.drift(it, now) } ?: Duration.ZERO

            // 2. sips
            send(gatt, write, BottleProtocol.cmdRequestSips())
            val assembler = BottleProtocol.SipAssembler()
            var available: Boolean? = null
            withTimeoutOrNull(SIP_TIMEOUT_MS) {
                while (!assembler.complete) {
                    // Stop after a quiet second once the dump has started (or "no data" came).
                    val p = withTimeoutOrNull(if (assembler.started) 1_500 else 4_000) {
                        packets.receive()
                    } ?: break
                    if (available == null) available = BottleProtocol.parseSipsAvailable(p)
                    if (available == false) break
                    assembler.offer(p)
                }
            }
            val raw = assembler.sips()
            log("sips: available=$available started=${assembler.started} complete=${assembler.complete} records=${raw.size}")
            val sips = raw.map { BottleProtocol.correct(it, drift, now) }

            // 3. store, then ack exactly what was parsed
            if (raw.isNotEmpty()) {
                persist(sips, info)
                send(gatt, write, BottleProtocol.cmdAckSips(assembler.recordBytes))
                delay(300)
            }

            // 4. clock: records are corrected already; fix the bottle for next time
            val clockFixed = info?.clock == null || drift.abs() > MAX_DRIFT
            if (clockFixed) {
                send(gatt, write, BottleProtocol.cmdSetClock(LocalDateTime.now()))
                delay(300)
            }

            // 5. upload while still connected, then give the bottle Garmin's dynamic
            //    goal (base + sweat loss) and today's total, so its % matches Garmin.
            //    Goal first: the set-goal write also carries clock and reminder.
            val show = afterAck()
            val goalSet = show?.let { BottleProtocol.goalToSet(info, it.goalMl) }
            if (goalSet != null) {
                log("goal ${info?.goalMl} -> $goalSet")
                send(gatt, write, BottleProtocol.cmdSetClockGoal(LocalDateTime.now(), goalSet, info!!.reminder!!))
                awaitPacket(1_500) { p -> p.takeIf { it.size >= 2 && it[0] == 0x52.toByte() && it[1] == 0x50.toByte() } }
                    ?.let { log("set-goal reply ${it.hex()}") } ?: log("no set-goal reply")
            } else if (show != null && info?.reminder == null) {
                log("goal not set: reminder schedule unknown")
            }
            if (show != null && show.todayMl in 0..0xffff) {
                send(gatt, write, BottleProtocol.cmdDisplayToday(show.todayMl))
                delay(300)
            }
            return Result(info, raw.size, clockFixed, goalSet)
        } finally {
            gatt.disconnect()
            gatt.close()
        }
    }

    @SuppressLint("MissingPermission")
    private suspend fun enableNotifications(gatt: BluetoothGatt, c: BluetoothGattCharacteristic) {
        gatt.setCharacteristicNotification(c, true)
        val cccd = c.getDescriptor(BottleProtocol.CCCD)
            ?: throw BottleException("bottle has no notification descriptor")
        descriptorDone = CompletableDeferred()
        val value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
        if (Build.VERSION.SDK_INT >= 33) {
            log("enable notify: code ${gatt.writeDescriptor(cccd, value)}")
        } else {
            @Suppress("DEPRECATION")
            cccd.value = value
            @Suppress("DEPRECATION")
            gatt.writeDescriptor(cccd)
        }
        if (withTimeoutOrNull(3_000) { descriptorDone.await() } != true) {
            throw BottleException("could not enable bottle notifications")
        }
    }

    @SuppressLint("MissingPermission")
    private suspend fun send(gatt: BluetoothGatt, c: BluetoothGattCharacteristic, bytes: ByteArray) {
        writeDone = CompletableDeferred()
        val type = BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
        log(">> ${bytes.hex()}")
        val started = if (Build.VERSION.SDK_INT >= 33) {
            val code = gatt.writeCharacteristic(c, bytes, type)
            if (code != BluetoothGatt.GATT_SUCCESS) log("write refused, code $code")
            code == BluetoothGatt.GATT_SUCCESS
        } else {
            @Suppress("DEPRECATION")
            c.writeType = type
            @Suppress("DEPRECATION")
            c.value = bytes
            @Suppress("DEPRECATION")
            gatt.writeCharacteristic(c)
        }
        if (!started) throw BottleException("write to bottle failed")
        // Write-without-response still reports back locally; don't wait forever for it.
        withTimeoutOrNull(1_000) { writeDone.await() }
    }

    /** First packet that [parse] accepts within [timeoutMs]; others are dropped. */
    private suspend fun <T> awaitPacket(timeoutMs: Long, parse: (ByteArray) -> T?): T? =
        withTimeoutOrNull(timeoutMs) {
            var found: T? = null
            while (found == null) found = parse(packets.receive())
            found
        }

    companion object {
        private const val CONNECT_TIMEOUT_MS = 20_000L
        private const val SIP_TIMEOUT_MS = 20_000L
        /** The WaterH app leaves the clock alone; we reset it past this drift. */
        private val MAX_DRIFT: Duration = Duration.ofSeconds(60)

        /** "A4:C1:38:3A:4A:D7" style, any case. */
        fun isValidMac(s: String): Boolean =
            Regex("^[0-9A-Fa-f]{2}(:[0-9A-Fa-f]{2}){5}$").matches(s.trim())
    }
}
