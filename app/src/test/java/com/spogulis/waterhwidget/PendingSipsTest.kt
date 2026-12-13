package com.spogulis.waterhwidget

import com.spogulis.waterhwidget.BottleProtocol.Sip
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.LocalDateTime

class PendingSipsTest {
    private val a = Sip(LocalDateTime.of(2026, 12, 13, 9, 18, 27), 181)
    private val b = Sip(LocalDateTime.of(2026, 12, 13, 12, 22, 0), 58)   // whole minute: seconds must survive
    private val c = Sip(LocalDateTime.of(2026, 12, 13, 12, 34, 0), 30)

    @Test fun emptyOrBrokenStoreIsEmpty() {
        assertEquals(emptyList<Sip>(), PendingSips.decode(null))
        assertEquals(emptyList<Sip>(), PendingSips.decode(""))
        assertEquals(emptyList<Sip>(), PendingSips.decode("not json"))
    }

    @Test fun addKeepsOrderAndSkipsDuplicates() {
        val once = PendingSips.add(null, listOf(a, b))
        val twice = PendingSips.add(once, listOf(b, c))
        assertEquals(listOf(a, b, c), PendingSips.decode(twice))
    }

    @Test fun removeDropsOnlyWhatWasUploaded() {
        val all = PendingSips.add(null, listOf(a, b, c))
        assertEquals(listOf(c), PendingSips.decode(PendingSips.remove(all, listOf(a, b))))
    }

    @Test fun uploadBodyMatchesTheServerApi() {
        val body = JSONObject(PendingSips.uploadBody(listOf(a, b), LocalDate.of(2026, 12, 13), 753))
        val sips = body.getJSONArray("sips")
        assertEquals("2026-12-13T09:18:27", sips.getJSONObject(0).getString("ts"))
        assertEquals(181, sips.getJSONObject(0).getInt("ml"))
        assertEquals("2026-12-13T12:22:00", sips.getJSONObject(1).getString("ts"))
        val counter = body.getJSONObject("bottle_today")
        assertEquals("2026-12-13", counter.getString("date"))
        assertEquals(753, counter.getInt("ml"))
    }

    @Test fun uploadBodyWithoutCounter() {
        val body = JSONObject(PendingSips.uploadBody(listOf(a), null, null))
        assertTrue(body.has("sips"))
        assertFalse(body.has("bottle_today"))
    }
}
