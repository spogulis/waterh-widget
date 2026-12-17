package com.spogulis.waterhwidget

/**
 * What a failed refresh does. A phone switching between home Wi-Fi and mobile data + WireGuard has a few seconds
 * with no route to the server although Android says it is online; one try then left an error on the widget for
 * 30 minutes or more. Now a network failure is retried with backoff (WorkManager: 30 s, 1, 2, 4, 8 min) and the
 * last good numbers stay with a "reconnecting" note. The error shows only once the retries are used up, or when
 * the last good numbers are over an hour old. A real answer from the server (403, Garmin failed) shows at once.
 */
object RefreshPolicy {
    const val MAX_RETRIES = 5
    const val BACKOFF_SECONDS = 30L
    const val STALE_MS = 60 * 60_000L

    data class Decision(val retry: Boolean, val showError: Boolean)

    /** A failure the next try may not have: no route, refused, timeout, dropped connection, or a 5xx from a proxy/restart. */
    fun transient(e: Throwable): Boolean = when (e) {
        is java.io.IOException -> true
        is Api.ApiException -> e.message?.startsWith("HTTP 5") == true
        else -> false
    }

    /** [attempt] = WorkManager's runAttemptCount (0 on the first try); [lastGoodAt] 0 = never fetched. */
    fun onFailure(transient: Boolean, attempt: Int, lastGoodAt: Long, now: Long): Decision {
        if (!transient) return Decision(retry = false, showError = true)
        if (attempt >= MAX_RETRIES) return Decision(retry = false, showError = true)
        val stale = lastGoodAt > 0 && now - lastGoodAt > STALE_MS
        return Decision(retry = true, showError = stale)
    }
}
