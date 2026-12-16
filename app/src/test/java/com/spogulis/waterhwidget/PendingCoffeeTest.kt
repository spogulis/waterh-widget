package com.spogulis.waterhwidget

import com.spogulis.waterhwidget.PendingCoffee.Item
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PendingCoffeeTest {
    private val today = "2026-12-16"

    @Test fun addRemoveRoundTrip() {
        var q = PendingCoffee.add(null, Item(1, today, 200, "Black"))
        q = PendingCoffee.add(q, Item(2, today, 150, "Cappuccino"))
        assertEquals(listOf(200, 150), PendingCoffee.decode(q).map { it.ml })
        q = PendingCoffee.remove(q, 1)
        assertEquals(listOf(2L), PendingCoffee.decode(q).map { it.id })
        assertEquals("Cappuccino", PendingCoffee.decode(q)[0].label)
    }

    @Test fun earlierDaysAreDropped() {
        var q = PendingCoffee.add(null, Item(1, "2026-12-15", 200, "Black"))
        q = PendingCoffee.add(q, Item(2, today, 250, "White"))
        val (send, dropped) = PendingCoffee.forToday(q, today)
        assertEquals(listOf(2L), send.map { it.id })
        assertEquals(1, dropped)
    }

    @Test fun undoTakesTheLastWaitingCoffee() {
        var q = PendingCoffee.add(null, Item(1, today, 200, "Black"))
        q = PendingCoffee.add(q, Item(2, today, 150, "Cappuccino"))
        val (rest, gone) = PendingCoffee.dropLast(q, today)
        assertEquals(2L, gone!!.id)
        assertEquals(200, PendingCoffee.waitingMl(rest, today))
        assertNull(PendingCoffee.dropLast(PendingCoffee.encode(emptyList()), today).second)
    }

    @Test fun brokenTextIsAnEmptyQueue() {
        assertEquals(0, PendingCoffee.decode("not json").size)
        assertEquals(0, PendingCoffee.waitingMl(null, today))
    }
}
