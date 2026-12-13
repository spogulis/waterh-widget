package com.spogulis.waterhwidget

import com.spogulis.waterhwidget.BottleProtocol.Sip
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

/**
 * Sips read from the bottle and not yet confirmed by the server, as JSON text
 * (kept in SharedPreferences by [Config]). Once a sip is acked on the bottle,
 * this queue is its only copy until the server answers 200.
 */
object PendingSips {
    /** Always with seconds: LocalDateTime.toString() drops ":00". */
    private val TS: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss")

    fun decode(json: String?): List<Sip> {
        if (json.isNullOrBlank()) return emptyList()
        return try {
            val arr = JSONArray(json)
            List(arr.length()) { i ->
                val o = arr.getJSONObject(i)
                Sip(LocalDateTime.parse(o.getString("ts"), TS), o.getInt("ml"))
            }
        } catch (e: JSONException) {
            emptyList()
        } catch (e: java.time.format.DateTimeParseException) {
            emptyList()
        }
    }

    fun add(json: String?, sips: List<Sip>): String {
        val all = LinkedHashSet(decode(json))
        all.addAll(sips)
        return encode(all.toList())
    }

    fun remove(json: String?, uploaded: List<Sip>): String {
        val done = uploaded.toSet()
        return encode(decode(json).filterNot { it in done })
    }

    /** Body for the server's POST /bottle. */
    fun uploadBody(sips: List<Sip>, counterDate: LocalDate?, counterMl: Int?): String {
        val body = JSONObject().put("sips", sipsArray(sips))
        if (counterDate != null && counterMl != null) {
            body.put("bottle_today", JSONObject().put("date", counterDate.toString()).put("ml", counterMl))
        }
        return body.toString()
    }

    private fun encode(sips: List<Sip>): String = sipsArray(sips).toString()

    private fun sipsArray(sips: List<Sip>): JSONArray {
        val arr = JSONArray()
        for (s in sips) arr.put(JSONObject().put("ts", s.time.format(TS)).put("ml", s.ml))
        return arr
    }
}
