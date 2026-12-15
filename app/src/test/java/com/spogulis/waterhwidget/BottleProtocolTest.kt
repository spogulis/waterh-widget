package com.spogulis.waterhwidget

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Duration
import java.time.LocalDateTime

/** Bytes are real notifications from our Boost 32 oz (docs/BLE_PROTOCOL.md in waterh_to_garmin). */
class BottleProtocolTest {

    private fun hex(s: String): ByteArray =
        s.replace(Regex("[^0-9a-fA-F]"), "").chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    // 2026-12-13, nRF Connect: six sips in one notification.
    private val sipDump = hex(
        "50 54 00 50 4f 06" +
            "1a0c0d09121b 00b5 0000 01 62 00" +
            "1a0c0d091223 002d 0000 01 62 00" +
            "1a0c0d0b021e 0084 0000 01 62 00" +
            "1a0c0d0b2513 0081 0000 01 62 00" +
            "1a0c0d0c0c1b 0071 0000 01 62 00" +
            "1a0c0d0c1810 003a 0000 01 62 00"
    )

    // Same day, reply to the bottle-info request.
    private val infoReply = hex(
        "52 50 00 27 02 02 62 07 03 1a 0c 0d 0c 1f 06 03 04 02 f1 03 05 07 9e" +
            "05 10 00 71 00 0d 02 17 00 07 26 00 09 00 0c 00 3c 02 2a 00"
    )

    @Test fun commandsMatchTheKnownBytes() {
        assertArrayEquals(hex("47 54 00 01 ff"), BottleProtocol.cmdBottleInfo())
        assertArrayEquals(hex("47 54 00 01 06"), BottleProtocol.cmdRequestSips())
        assertArrayEquals(hex("52 50 00 04 03 06 00 4e"), BottleProtocol.cmdAckSips(78))
        assertArrayEquals(hex("50 54 00 04 03 04 02 f1"), BottleProtocol.cmdDisplayToday(753))
        assertArrayEquals(
            hex("50 54 00 08 07 03 1a 0c 0d 0c 1f 06"),
            BottleProtocol.cmdSetClock(LocalDateTime.of(2026, 12, 13, 12, 31, 6)),
        )
    }

    @Test fun parsesBottleInfoByTag() {
        val info = BottleProtocol.parseInfo(infoReply)!!
        assertEquals(98, info.batteryPct)
        assertEquals(LocalDateTime.of(2026, 12, 13, 12, 31, 6), info.clock)
        assertEquals(753, info.todayMl)
        assertEquals(1950, info.goalMl)
        assertFalse(info.charging)
        assertArrayEquals(hex("00 09 00 0c 00 3c"), info.reminder)
    }

    @Test fun setClockGoalEchoesTheReminder() {
        // docs: 50 54 00 14 03 05 {goal} 07 03 {time} 07 26 {reminder}; 2500 ml = 09 c4
        assertArrayEquals(
            hex("50 54 00 14 03 05 09 c4 07 03 1a 0c 0d 0c 1f 06 07 26 00 09 00 0c 00 3c"),
            BottleProtocol.cmdSetClockGoal(
                LocalDateTime.of(2026, 12, 13, 12, 31, 6), 2500, hex("00 09 00 0c 00 3c"),
            ),
        )
    }

    @Test fun goalIsSetOnlyWhenItChangedAndRemindersAreKnown() {
        val info = BottleProtocol.parseInfo(infoReply)!!   // goal 1950
        assertEquals(2450, BottleProtocol.goalToSet(info, 2450))
        assertNull(BottleProtocol.goalToSet(info, 1950))            // already right
        assertNull(BottleProtocol.goalToSet(info, 0))               // no Garmin goal
        assertNull(BottleProtocol.goalToSet(info, 20_000))          // implausible
        assertNull(BottleProtocol.goalToSet(info.copy(reminder = null), 2450))  // would wipe reminders
        assertNull(BottleProtocol.goalToSet(null, 2450))            // bottle didn't answer
    }

    @Test fun nonInfoPacketIsNotBottleInfo() {
        assertNull(BottleProtocol.parseInfo(sipDump))
        assertNull(BottleProtocol.parseInfo(hex("52 50 00 03 02 06 00")))   // "no sips" reply
    }

    @Test fun recognisesTheSipsAvailableReply() {
        assertEquals(true, BottleProtocol.parseSipsAvailable(hex("52 50 00 03 02 06 01")))
        assertEquals(false, BottleProtocol.parseSipsAvailable(hex("52 50 00 03 02 06 00")))
        assertNull(BottleProtocol.parseSipsAvailable(infoReply))
    }

    @Test fun assemblesSipsFromOneNotification() {
        val a = BottleProtocol.SipAssembler()
        assertTrue(a.offer(sipDump))
        assertTrue(a.complete)
        val sips = a.sips()
        assertEquals(6, sips.size)
        assertEquals(LocalDateTime.of(2026, 12, 13, 9, 18, 27), sips[0].time)
        assertEquals(181, sips[0].ml)
        assertEquals(listOf(181, 45, 132, 129, 113, 58), sips.map { it.ml })
        assertEquals(78, a.recordBytes)
    }

    @Test fun assemblesSipsSplitAcrossSmallNotifications() {
        // Default 23-byte MTU: 20-byte chunks, cutting records anywhere.
        val a = BottleProtocol.SipAssembler()
        val chunks = sipDump.toList().chunked(20).map { it.toByteArray() }
        chunks.dropLast(1).forEach { a.offer(it) }
        assertFalse(a.complete)
        a.offer(chunks.last())
        assertTrue(a.complete)
        assertEquals(listOf(181, 45, 132, 129, 113, 58), a.sips().map { it.ml })
    }

    @Test fun ignoresPacketsBeforeTheSipDump() {
        val a = BottleProtocol.SipAssembler()
        assertFalse(a.offer(hex("52 50 00 03 02 06 01")))
        assertFalse(a.offer(infoReply))
        assertTrue(a.offer(sipDump))
        assertEquals(6, a.sips().size)
    }

    @Test fun incompleteDumpYieldsOnlyWholeRecords() {
        val a = BottleProtocol.SipAssembler()
        a.offer(sipDump.copyOfRange(0, 6 + 13 * 2 + 5))
        assertFalse(a.complete)
        assertEquals(2, a.sips().size)
        assertEquals(26, a.recordBytes)     // ack only what we have
    }

    @Test fun correctsSipTimesForBottleClockDrift() {
        // Bottle 12:31:06 while the phone said 12:22:00 -> bottle 9 min 6 s fast.
        val drift = BottleProtocol.drift(
            bottleClock = LocalDateTime.of(2026, 12, 13, 12, 31, 6),
            phoneNow = LocalDateTime.of(2026, 12, 13, 12, 22, 0),
        )
        assertEquals(Duration.ofSeconds(546), drift)
        val sip = BottleProtocol.Sip(LocalDateTime.of(2026, 12, 13, 12, 24, 16), 58)
        assertEquals(
            LocalDateTime.of(2026, 12, 13, 12, 15, 10),
            BottleProtocol.correct(sip, drift, LocalDateTime.of(2026, 12, 13, 12, 22, 0)).time,
        )
    }

    @Test fun sipStampedWithResetClockGetsTheSyncTime() {
        // After a flat battery the bottle clock restarts at 2000-01-01.
        val now = LocalDateTime.of(2026, 12, 13, 12, 22, 0)
        val sip = BottleProtocol.Sip(LocalDateTime.of(2000, 1, 1, 0, 3, 0), 40)
        assertEquals(now, BottleProtocol.correct(sip, Duration.ZERO, now).time)
    }

    @Test fun correctedTimeNeverLiesInTheFuture() {
        val now = LocalDateTime.of(2026, 12, 13, 12, 22, 0)
        val sip = BottleProtocol.Sip(LocalDateTime.of(2026, 12, 13, 12, 40, 0), 40)
        assertEquals(now, BottleProtocol.correct(sip, Duration.ZERO, now).time)
    }
}
