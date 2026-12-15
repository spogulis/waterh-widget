package com.spogulis.waterhwidget

import java.io.ByteArrayOutputStream
import java.time.DateTimeException
import java.time.Duration
import java.time.LocalDateTime
import java.util.UUID

/**
 * WaterH bottle BLE protocol (waterh_to_garmin: docs/BLE_PROTOCOL.md).
 * Pure Kotlin, no Android types, so it is unit-tested.
 *
 * Packet: [2 ASCII magic][u16 BE length of what follows][TLV...],
 * TLV = [len = 1 + value size][tag][value]. A GT request carries a bare tag.
 */
object BottleProtocol {
    val SERVICE_NOTIFY: UUID = UUID.fromString("0000ffe0-0000-1000-8000-00805f9b34fb")
    val CHAR_NOTIFY: UUID = UUID.fromString("0000ffe4-0000-1000-8000-00805f9b34fb")
    val SERVICE_WRITE: UUID = UUID.fromString("0000ffe5-0000-1000-8000-00805f9b34fb")
    val CHAR_WRITE: UUID = UUID.fromString("0000ffe9-0000-1000-8000-00805f9b34fb")
    val CCCD: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

    private val GT = byteArrayOf(0x47, 0x54)   // get
    private val PT = byteArrayOf(0x50, 0x54)   // put / sip log
    private val RP = byteArrayOf(0x52, 0x50)   // reply / ack

    private const val TAG_BATTERY = 0x02
    private const val TAG_CLOCK = 0x03
    private const val TAG_TODAY = 0x04
    private const val TAG_GOAL = 0x05
    private const val TAG_SIPS = 0x06
    private const val TAG_CHARGING = 0x17
    private const val TAG_REMINDER = 0x26
    private const val TAG_INFO = 0xff

    /** Garmin goals outside this are treated as bad data and not sent to the bottle. */
    private val PLAUSIBLE_GOAL = 500..10_000

    const val RECORD_SIZE = 13
    /** A bottle clock earlier than this has been reset (flat battery restarts it at 2000). */
    private val EARLIEST: LocalDateTime = LocalDateTime.of(2024, 1, 1, 0, 0)

    data class Sip(val time: LocalDateTime, val ml: Int)

    data class Info(
        val batteryPct: Int?,
        val clock: LocalDateTime?,
        val todayMl: Int?,
        val goalMl: Int?,
        val charging: Boolean,
        /** Raw 6-byte reminder schedule (tag 26), echoed back unchanged when the goal is set. */
        val reminder: ByteArray? = null,
    )

    // --- commands -------------------------------------------------------------

    fun cmdBottleInfo(): ByteArray = frame(GT, byteArrayOf(TAG_INFO.toByte()))
    fun cmdRequestSips(): ByteArray = frame(GT, byteArrayOf(TAG_SIPS.toByte()))

    /** Deletes the first [recordBytes] bytes of sip records from the bottle. */
    fun cmdAckSips(recordBytes: Int): ByteArray = frame(RP, tlv(TAG_SIPS, u16(recordBytes)))

    /** Today's total for the bottle's screen (it shows the % of its goal). */
    fun cmdDisplayToday(ml: Int): ByteArray = frame(PT, tlv(TAG_TODAY, u16(ml)))

    fun cmdSetClock(t: LocalDateTime): ByteArray = frame(PT, clockTlv(t))

    /**
     * Sets goal, clock and reminder in one write: the bottle has no goal-only
     * command. Pass the [reminder] read from bottle info so the reminder
     * settings stay as they are.
     */
    fun cmdSetClockGoal(t: LocalDateTime, goalMl: Int, reminder: ByteArray): ByteArray {
        require(reminder.size == 6) { "reminder must be 6 bytes, got ${reminder.size}" }
        return frame(PT, tlv(TAG_GOAL, u16(goalMl)) + clockTlv(t) + tlv(TAG_REMINDER, reminder))
    }

    /**
     * The goal to write so the bottle's % matches Garmin's dynamic goal, or null
     * to leave it: already equal, no usable Garmin goal, or the reminder is
     * unknown (writing without it would overwrite the reminder settings).
     */
    fun goalToSet(info: Info?, garminGoalMl: Int): Int? {
        if (info?.reminder == null) return null
        if (garminGoalMl !in PLAUSIBLE_GOAL) return null
        return garminGoalMl.takeIf { it != info.goalMl }
    }

    private fun clockTlv(t: LocalDateTime): ByteArray = tlv(TAG_CLOCK, byteArrayOf(
        (t.year - 2000).toByte(), t.monthValue.toByte(), t.dayOfMonth.toByte(),
        t.hour.toByte(), t.minute.toByte(), t.second.toByte(),
    ))

    // --- replies --------------------------------------------------------------

    /** Reply to [cmdBottleInfo], or null for any other packet. */
    fun parseInfo(packet: ByteArray): Info? {
        if (!packet.startsWith(RP)) return null
        val tags = tlvs(packet, 4, packet.size).toMap()
        val clock = tags[TAG_CLOCK] ?: return null
        val battery = tags[TAG_BATTERY] ?: return null
        return Info(
            batteryPct = battery.firstOrNull()?.toUByte()?.toInt(),
            clock = dateTime(clock, 0),
            todayMl = tags[TAG_TODAY]?.let { readU16(it, 0) },
            goalMl = tags[TAG_GOAL]?.let { readU16(it, 0) },
            charging = (tags[TAG_CHARGING]?.firstOrNull()?.toInt() ?: 0) != 0,
            reminder = tags[TAG_REMINDER]?.takeIf { it.size == 6 },
        )
    }

    /** Reply to [cmdRequestSips]: true = a dump follows, false = nothing stored, null = other packet. */
    fun parseSipsAvailable(packet: ByteArray): Boolean? {
        if (!packet.startsWith(RP)) return null
        val (tag, value) = tlvs(packet, 4, packet.size).firstOrNull() ?: return null
        if (tag != TAG_SIPS || value.size != 1) return null
        return value[0].toInt() == 1
    }

    /** How far the bottle clock is ahead of the phone (negative = behind). */
    fun drift(bottleClock: LocalDateTime, phoneNow: LocalDateTime): Duration =
        Duration.between(phoneNow, bottleClock)

    /**
     * Phone-clock time of a sip. A reset bottle clock gives no usable time, so
     * such sips, and any that would land in the future, are put at [phoneNow].
     */
    fun correct(sip: Sip, drift: Duration, phoneNow: LocalDateTime): Sip {
        if (sip.time.isBefore(EARLIEST)) return sip.copy(time = phoneNow)
        val t = sip.time.minus(drift)
        return sip.copy(time = if (t.isAfter(phoneNow)) phoneNow else t)
    }

    /**
     * Collects the sip dump (a PT packet, possibly continued over several
     * notifications) until the declared length has arrived.
     */
    class SipAssembler {
        private var expected = -1
        private val buffer = ByteArrayOutputStream()

        val started: Boolean get() = expected >= 0
        val complete: Boolean get() = started && buffer.size() >= expected

        /** Bytes of whole records parsed so far: what may be acked. */
        val recordBytes: Int get() = sips().size * RECORD_SIZE

        /** Returns true if the packet belonged to the dump. */
        fun offer(packet: ByteArray): Boolean {
            if (!started) {
                if (packet.size < 6 || !packet.startsWith(PT) ||
                    packet[5].toInt() != TAG_SIPS) return false
                expected = readU16(packet, 2)
                buffer.write(packet, 4, packet.size - 4)
                return true
            }
            if (complete) return false
            buffer.write(packet, 0, packet.size)
            return true
        }

        fun sips(): List<Sip> {
            val bytes = buffer.toByteArray()
            val out = mutableListOf<Sip>()
            for ((tag, value) in tlvs(bytes, 0, minOf(bytes.size, expected.coerceAtLeast(0)))) {
                if (tag != TAG_SIPS) continue
                for (i in 0..value.size - RECORD_SIZE step RECORD_SIZE) {
                    out += Sip(dateTime(value, i) ?: RESET_CLOCK, readU16(value, i + 6))
                }
            }
            return out
        }
    }

    // --- helpers ----------------------------------------------------------------

    private val RESET_CLOCK: LocalDateTime = LocalDateTime.of(2000, 1, 1, 0, 0)

    private fun frame(magic: ByteArray, payload: ByteArray): ByteArray =
        magic + u16(payload.size) + payload

    private fun tlv(tag: Int, value: ByteArray): ByteArray =
        byteArrayOf((value.size + 1).toByte(), tag.toByte()) + value

    private fun u16(v: Int): ByteArray {
        require(v in 0..0xffff) { "value $v does not fit in 16 bits" }
        return byteArrayOf((v shr 8).toByte(), v.toByte())
    }

    private fun readU16(b: ByteArray, at: Int): Int =
        ((b[at].toInt() and 0xff) shl 8) or (b[at + 1].toInt() and 0xff)

    private fun ByteArray.startsWith(prefix: ByteArray): Boolean =
        size >= prefix.size && prefix.indices.all { this[it] == prefix[it] }

    /** TLVs in b[from, until). A TLV cut short by [until] yields the bytes it has. */
    private fun tlvs(b: ByteArray, from: Int, until: Int): List<Pair<Int, ByteArray>> {
        val out = mutableListOf<Pair<Int, ByteArray>>()
        var i = from
        while (i + 1 < until) {
            val len = b[i].toInt() and 0xff
            if (len == 0) break
            val tag = b[i + 1].toInt() and 0xff
            val end = minOf(i + 1 + len, until)
            out += tag to b.copyOfRange(i + 2, end)
            i += 1 + len
        }
        return out
    }

    private fun dateTime(b: ByteArray, at: Int): LocalDateTime? {
        if (b.size < at + 6) return null
        val v = IntArray(6) { b[at + it].toInt() and 0xff }
        return try {
            LocalDateTime.of(2000 + v[0], v[1], v[2], v[3], v[4], v[5])
        } catch (e: DateTimeException) {
            null
        }
    }
}
