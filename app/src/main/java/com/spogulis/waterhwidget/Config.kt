package com.spogulis.waterhwidget

import android.content.Context

/** Server settings + last-fetched status, stored in plain SharedPreferences. */
object Config {
    private const val PREFS = "waterh_widget"

    data class Server(val baseUrl: String, val key: String)

    data class Status(
        val date: String,
        val intakeMl: Int,
        val goalMl: Int,
        val goalBaseMl: Int,
        val sweatLossMl: Int,
        val percent: Int,
        val fetchedAt: Long,
        // Server-side per-day manual-intake ledger; -1 = server didn't report
        // it (pre-ledger server version).
        val manualTodayMl: Int = -1,
    )

    private fun prefs(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** Trim, drop trailing slashes, and default to http:// when no scheme given. */
    fun normalizeUrl(raw: String): String {
        val u = raw.trim().trimEnd('/')
        return if (u.isEmpty() || u.contains("://")) u else "http://$u"
    }

    fun loadServer(ctx: Context): Server? {
        val p = prefs(ctx)
        val url = normalizeUrl(p.getString("baseUrl", "")!!)
        val key = p.getString("key", "")!!.trim()
        return if (url.isEmpty() || key.isEmpty()) null else Server(url, key)
    }

    fun saveServer(ctx: Context, baseUrl: String, key: String) {
        prefs(ctx).edit()
            .putString("baseUrl", normalizeUrl(baseUrl))
            .putString("key", key.trim())
            .apply()
    }

    // --- "open WaterH app when syncing" option -------------------------------

    const val DEFAULT_WATERH_PACKAGE = "com.waterh"
    const val DEFAULT_SYNC_DELAY_SEC = 40

    fun openWaterhEnabled(ctx: Context) = prefs(ctx).getBoolean("openWaterh", false)

    fun waterhPackage(ctx: Context): String =
        prefs(ctx).getString("waterhPackage", "")!!.trim().ifEmpty { DEFAULT_WATERH_PACKAGE }

    fun syncDelaySec(ctx: Context): Int = prefs(ctx).getInt("syncDelaySec", DEFAULT_SYNC_DELAY_SEC)

    fun saveOpenWaterh(ctx: Context, enabled: Boolean, pkg: String, delaySec: Int) {
        prefs(ctx).edit()
            .putBoolean("openWaterh", enabled)
            .putString("waterhPackage", pkg.trim())
            .putInt("syncDelaySec", delaySec.coerceIn(5, 600))
            .apply()
    }

    // --- bottle read directly over Bluetooth ----------------------------------

    fun bottleEnabled(ctx: Context) = prefs(ctx).getBoolean("bottleOn", false)
    fun bottleMac(ctx: Context): String = prefs(ctx).getString("bottleMac", "")!!.trim()

    fun saveBottle(ctx: Context, enabled: Boolean, mac: String) {
        prefs(ctx).edit()
            .putBoolean("bottleOn", enabled)
            .putString("bottleMac", mac.trim().uppercase())
            .apply()
    }

    /** Sips taken off the bottle but not yet stored by the server (JSON, see PendingSips). */
    fun pendingSips(ctx: Context): String? = prefs(ctx).getString("pendingSips", null)

    /** commit(), not apply(): the bottle deletes the sips right after this returns. */
    fun savePendingSips(ctx: Context, json: String) {
        check(prefs(ctx).edit().putString("pendingSips", json).commit()) { "could not save sips" }
    }

    fun saveBottleResult(ctx: Context, line: String) {
        prefs(ctx).edit().putString("bottleResult", line.take(160)).apply()
    }

    fun bottleResult(ctx: Context): String? = prefs(ctx).getString("bottleResult", null)

    /** Step-by-step log of the last bottle session (BottleGatt.trace), for diagnosis. */
    fun saveBottleTrace(ctx: Context, trace: String) {
        prefs(ctx).edit().putString("bottleTrace", trace.take(6000)).apply()
    }

    fun bottleTrace(ctx: Context): String? = prefs(ctx).getString("bottleTrace", null)

    // --- coffee quick-add buttons --------------------------------------------

    enum class Coffee(val key: String, val defaultMl: Int, val labelRes: Int) {
        BLACK("black", 200, R.string.coffee_black),
        WHITE("white", 250, R.string.coffee_white),
        CAPPUCCINO("capp", 150, R.string.coffee_capp),
    }

    fun coffeeEnabled(ctx: Context, c: Coffee): Boolean =
        prefs(ctx).getBoolean("coffee_${c.key}_on", true)

    fun coffeeMl(ctx: Context, c: Coffee): Int =
        prefs(ctx).getInt("coffee_${c.key}_ml", c.defaultMl)

    fun saveCoffee(ctx: Context, c: Coffee, enabled: Boolean, ml: Int) {
        prefs(ctx).edit()
            .putBoolean("coffee_${c.key}_on", enabled)
            .putInt("coffee_${c.key}_ml", ml.coerceIn(1, 2000))
            .apply()
    }

    // --- coffee taps waiting for a connection (JSON, see PendingCoffee) -------

    private val coffeeLock = Any()

    fun pendingCoffee(ctx: Context): String? = prefs(ctx).getString("pendingCoffee", null)

    /** Read-modify-write of the queue under one lock: the widget adds while the worker removes. */
    fun <T> editPendingCoffee(ctx: Context, f: (String?) -> Pair<String, T>): T = synchronized(coffeeLock) {
        val (next, out) = f(pendingCoffee(ctx))
        prefs(ctx).edit().putString("pendingCoffee", next).commit()
        out
    }

    // --- undo + today's coffee tally (all local-date keyed) ------------------

    data class LastAdd(val ml: Int, val label: String, val date: String)

    fun saveLastAdd(ctx: Context, ml: Int, label: String, date: String) {
        prefs(ctx).edit()
            .putInt("last_add_ml", ml)
            .putString("last_add_label", label)
            .putString("last_add_date", date)
            .apply()
    }

    fun loadLastAdd(ctx: Context): LastAdd? {
        val p = prefs(ctx)
        val ml = p.getInt("last_add_ml", 0)
        val date = p.getString("last_add_date", null)
        return if (ml <= 0 || date == null) null
        else LastAdd(ml, p.getString("last_add_label", "")!!, date)
    }

    fun clearLastAdd(ctx: Context) {
        prefs(ctx).edit().remove("last_add_ml").remove("last_add_date").apply()
    }

    /** Running total of coffee logged via the widget for [date]; resets daily. */
    fun coffeeToday(ctx: Context, date: String): Int {
        val p = prefs(ctx)
        return if (p.getString("ct_date", "") == date) p.getInt("ct_ml", 0) else 0
    }

    fun bumpCoffeeToday(ctx: Context, date: String, deltaMl: Int) {
        val next = (coffeeToday(ctx, date) + deltaMl).coerceAtLeast(0)
        prefs(ctx).edit().putString("ct_date", date).putInt("ct_ml", next).apply()
    }

    fun saveStatus(ctx: Context, s: Status) {
        val e = prefs(ctx).edit()
            .putString("st_date", s.date)
            .putInt("st_intake", s.intakeMl)
            .putInt("st_goal", s.goalMl)
            .putInt("st_goal_base", s.goalBaseMl)
            .putInt("st_sweat", s.sweatLossMl)
            .putInt("st_percent", s.percent)
            .putLong("st_fetched", s.fetchedAt)
            .remove("st_error")
            .remove("st_reconnecting")
        // The server's manual ledger is the source of truth; the local tally
        // just mirrors it whenever the server reports one.
        if (s.manualTodayMl >= 0) {
            e.putString("ct_date", s.date).putInt("ct_ml", s.manualTodayMl)
        }
        e.apply()
    }

    fun loadStatus(ctx: Context): Status? {
        val p = prefs(ctx)
        val date = p.getString("st_date", null) ?: return null
        return Status(
            date = date,
            intakeMl = p.getInt("st_intake", 0),
            goalMl = p.getInt("st_goal", 0),
            goalBaseMl = p.getInt("st_goal_base", 0),
            sweatLossMl = p.getInt("st_sweat", 0),
            percent = p.getInt("st_percent", 0),
            fetchedAt = p.getLong("st_fetched", 0L),
        )
    }

    fun saveError(ctx: Context, message: String) {
        prefs(ctx).edit().putString("st_error", message.take(120)).remove("st_reconnecting").apply()
    }

    /** A refresh failed on the network and is being retried: keep the last numbers, say "reconnecting". */
    fun saveReconnecting(ctx: Context) {
        prefs(ctx).edit().putBoolean("st_reconnecting", true).apply()
    }

    fun reconnecting(ctx: Context): Boolean = prefs(ctx).getBoolean("st_reconnecting", false)

    fun lastError(ctx: Context): String? = prefs(ctx).getString("st_error", null)
}
