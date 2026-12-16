package com.spogulis.waterhwidget

import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.MalformedURLException
import java.net.URL
import java.net.URLEncoder

/** Talks to the waterh_to_garmin Flask service over the WireGuard tunnel. */
object Api {
    class ApiException(message: String) : Exception(message)

    fun fetchStatus(server: Config.Server): Config.Status =
        parseStatus(get("${server.baseUrl}/status?key=${enc(server.key)}"))

    /**
     * Log a manual intake (coffee button); the server replies with fresh status. Null: the add committed but no
     * fresh status came with it (and fetching it failed) — added all the same, so never sent again.
     */
    fun addIntake(server: Config.Server, ml: Int): Config.Status? {
        val body = get("${server.baseUrl}/add?key=${enc(server.key)}&ml=$ml")
        val json = JSONObject(body)
        if (json.has("error")) throw ApiException(json.getString("error"))
        // The add committed but the server couldn't read fresh status —
        // fetch it ourselves rather than reporting a false failure.
        if (!json.has("intake_ml") && json.has("added_ml")) {
            return try { fetchStatus(server) } catch (e: Exception) { null }
        }
        return parseStatus(body)
    }

    /**
     * True when [e] means the request never reached the server (no route, refused, DNS, connect timeout), so
     * sending it again can't log a coffee twice. A reply that timed out after sending may have been added.
     */
    fun neverSent(e: Throwable): Boolean = when (e) {
        is java.net.ConnectException, is java.net.NoRouteToHostException, is java.net.UnknownHostException -> true
        is java.net.SocketTimeoutException -> e.message?.contains("connect", ignoreCase = true) == true
        is ApiException -> true // the server answered with an error: nothing was added
        else -> false
    }

    /** Admin fix: overwrite today's coffee ledger on the server (no Garmin write). */
    fun setManualToday(server: Config.Server, ml: Int): Config.Status =
        parseStatus(get("${server.baseUrl}/set_manual?key=${enc(server.key)}&ml=$ml"))

    private fun parseStatus(body: String): Config.Status {
        val json = JSONObject(body)
        if (json.has("error")) throw ApiException(json.getString("error"))
        return Config.Status(
            date = json.optString("date", ""),
            intakeMl = json.optInt("intake_ml", 0),
            goalMl = json.optInt("goal_ml", 0),
            goalBaseMl = json.optInt("goal_base_ml", 0),
            sweatLossMl = json.optInt("sweat_loss_ml", 0),
            percent = json.optInt("percent", 0),
            fetchedAt = System.currentTimeMillis(),
            manualTodayMl = json.optInt("manual_today_ml", -1),
        )
    }

    /** Triggers a WaterH → Garmin sync; throws on failure. */
    fun runSync(server: Config.Server) {
        val body = get("${server.baseUrl}/sync?key=${enc(server.key)}&format=json")
        val json = JSONObject(body)
        if (!json.optBoolean("ok", false)) {
            throw ApiException(json.optJSONArray("result")?.optString(0) ?: "sync failed")
        }
    }

    data class BottleUpload(val new: Int, val syncOk: Boolean?, val counterDiffMl: Int?)

    /**
     * Sends bottle sips (PendingSips.uploadBody). Returns only on HTTP 200,
     * i.e. when the server has stored every one of them.
     */
    fun postBottle(server: Config.Server, body: String): BottleUpload {
        val json = JSONObject(request("${server.baseUrl}/bottle?key=${enc(server.key)}", body))
        if (json.has("error")) throw ApiException(json.getString("error"))
        if (!json.has("new")) throw ApiException("unexpected /bottle reply")
        val sync = json.optJSONObject("sync")
        val counter = json.optJSONObject("counter")
        return BottleUpload(
            new = json.getInt("new"),
            syncOk = sync?.optBoolean("ok"),
            counterDiffMl = counter?.optInt("diff_ml"),
        )
    }

    private fun enc(s: String): String = URLEncoder.encode(s, "UTF-8")

    private fun get(url: String): String = request(url, null)

    /** GET, or POST of a JSON [body]. Non-2xx replies throw unless they carry JSON. */
    private fun request(url: String, body: String?): String {
        val parsed = try {
            URL(url)
        } catch (e: MalformedURLException) {
            throw ApiException("Server URL must start with http:// or https://")
        }
        val conn = parsed.openConnection() as HttpURLConnection
        try {
            conn.connectTimeout = 10_000
            // /sync logs in to WaterH and writes to Garmin; give it time.
            conn.readTimeout = 60_000
            if (body == null) {
                conn.requestMethod = "GET"
            } else {
                conn.requestMethod = "POST"
                conn.doOutput = true
                conn.setRequestProperty("Content-Type", "application/json")
                conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val body = stream?.bufferedReader()?.use { it.readText() } ?: ""
            if (code !in 200..299 && !body.trimStart().startsWith("{")) {
                throw ApiException("HTTP $code: ${body.take(80)}")
            }
            return body
        } finally {
            conn.disconnect()
        }
    }
}
