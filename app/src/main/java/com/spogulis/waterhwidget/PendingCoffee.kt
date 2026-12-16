package com.spogulis.waterhwidget

import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/**
 * Coffee taps not yet confirmed by the server, as JSON text (kept in SharedPreferences by [Config]).
 * Offline (WireGuard reconnecting, no signal), a tap waits here and is sent once the phone has a network.
 * Garmin adds to "today", so a coffee left from an earlier day is dropped instead of landing on the wrong day.
 */
object PendingCoffee {
    data class Item(val id: Long, val date: String, val ml: Int, val label: String)

    fun decode(json: String?): List<Item> {
        if (json.isNullOrBlank()) return emptyList()
        return try {
            val arr = JSONArray(json)
            List(arr.length()) { i ->
                val o = arr.getJSONObject(i)
                Item(o.getLong("id"), o.getString("date"), o.getInt("ml"), o.optString("label"))
            }
        } catch (e: JSONException) {
            emptyList()
        }
    }

    fun encode(items: List<Item>): String {
        val arr = JSONArray()
        for (it in items) arr.put(JSONObject().put("id", it.id).put("date", it.date).put("ml", it.ml).put("label", it.label))
        return arr.toString()
    }

    fun add(json: String?, item: Item): String = encode(decode(json) + item)

    fun remove(json: String?, id: Long): String = encode(decode(json).filterNot { it.id == id })

    /** Today's items to send, and how many from earlier days were dropped. */
    fun forToday(json: String?, today: String): Pair<List<Item>, Int> {
        val all = decode(json)
        val keep = all.filter { it.date == today }
        return keep to (all.size - keep.size)
    }

    /** Undo of a coffee still waiting: the last one of today goes without asking the server. */
    fun dropLast(json: String?, today: String): Pair<String, Item?> {
        val all = decode(json)
        val last = all.lastOrNull { it.date == today && it.ml > 0 } ?: return encode(all) to null
        return encode(all.filterNot { it.id == last.id }) to last
    }

    /** Net ml still waiting today (coffees minus undos). */
    fun waitingMl(json: String?, today: String): Int = decode(json).filter { it.date == today }.sumOf { it.ml }
}
