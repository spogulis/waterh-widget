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
 * [afterAck] (upload; returns the total to show on the bottle) → disconnect.
 * The ack is sent only after [persist] returned, so sips are never lost.
 */
class BottleGatt(private val ctx: Context, private val mac: String) {

    class BottleException(message: String) : Exception(message)

    data class Result(val info: BottleProtocol.Info?, val sips: Int, val clockFixed: Boolean)

    private val packets = Channel<ByteArray>(Channel.UNLIMITED)
    private var connected = CompletableDeferred<Boolean>()
    private var servicesFound = CompletableDeferred<Boolean>()
    private var mtuDone = CompletableDeferred<Int>()
    private var descriptorDone = CompletableDeferred<Boolean>()
    private var writeDone = CompletableDeferred<Boolean>()

    private val callback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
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
            mtuDone.complete(mtu)
        }

        override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
            servicesFound.complete(status == BluetoothGatt.GATT_SUCCESS)
        }

        override fun onDescriptorWrite(gatt: BluetoothGatt, d: BluetoothGattDescriptor, status: Int) {
            descriptorDone.complete(status == BluetoothGatt.GATT_SUCCESS)
        }

        override fun onCharacteristicWrite(
            gatt: BluetoothGatt, c: BluetoothGattCharacteristic, status: Int,
        ) {
            writeDone.complete(status == BluetoothGatt.GATT_SUCCESS)
        }

        // Android 13+ calls this one with the value...
        override fun onCharacteristicChanged(
            gatt: BluetoothGatt, c: BluetoothGattCharacteristic, value: ByteArray,
        ) {
            packets.trySend(value.copyOf())
        }

        // ...older versions only this one.
        @Deprecated("Deprecated in Java")
        override fun onCharacteristicChanged(gatt: BluetoothGatt, c: BluetoothGattCharacteristic) {
            @Suppress("DEPRECATION")
            if (Build.VERSION.SDK_INT < 33) packets.trySend(c.value?.copyOf() ?: return)
        }
    }

    fun hasPermission(): Boolean =
        Build.VERSION.SDK_INT < 31 ||
            ctx.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) ==
            PackageManager.PERMISSION_GRANTED

    @SuppressLint("MissingPermission")   // checked in hasPermission()
    suspend fun sync(
        persist: (List<BottleProtocol.Sip>, BottleProtocol.Info?) -> Unit,
        afterAck: suspend () -> Int?,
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
            send(gatt, write, BottleProtocol.cmdBottleInfo())
            val info = awaitPacket(3_000) { BottleProtocol.parseInfo(it) }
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

            // 5. upload while still connected, then show Garmin's total on the bottle
            val showMl = afterAck()
            if (showMl != null && showMl in 0..0xffff) {
                send(gatt, write, BottleProtocol.cmdDisplayToday(showMl))
                delay(300)
            }
            return Result(info, raw.size, clockFixed)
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
            gatt.writeDescriptor(cccd, value)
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
        val started = if (Build.VERSION.SDK_INT >= 33) {
            gatt.writeCharacteristic(c, bytes, type) == BluetoothGatt.GATT_SUCCESS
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
