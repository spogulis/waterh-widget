package com.spogulis.waterhwidget

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketTimeoutException
import java.net.UnknownHostException

class RefreshPolicyTest {
    private val now = 10 * 60 * 60_000L
    private val fresh = now - 5 * 60_000L      // last good status 5 min ago
    private val old = now - 2 * 60 * 60_000L   // 2 h ago

    @Test fun networkBlipsAreTransient() {
        assertTrue(RefreshPolicy.transient(ConnectException("failed to connect")))
        assertTrue(RefreshPolicy.transient(NoRouteToHostException()))
        assertTrue(RefreshPolicy.transient(UnknownHostException()))
        assertTrue(RefreshPolicy.transient(SocketTimeoutException("connect timed out")))
        assertTrue(RefreshPolicy.transient(java.io.IOException("Software caused connection abort")))
        assertTrue(RefreshPolicy.transient(Api.ApiException("HTTP 502: Bad Gateway")))
    }

    @Test fun serverAnswersAreNotTransient() {
        assertFalse(RefreshPolicy.transient(Api.ApiException("HTTP 403: forbidden")))
        assertFalse(RefreshPolicy.transient(Api.ApiException("garmin login failed")))
        assertFalse(RefreshPolicy.transient(org.json.JSONException("bad json")))
    }

    @Test fun blipRetriesQuietlyWhileStatusIsFresh() {
        val d = RefreshPolicy.onFailure(transient = true, attempt = 0, lastGoodAt = fresh, now = now)
        assertEquals(RefreshPolicy.Decision(retry = true, showError = false), d)
    }

    @Test fun blipWithNoStatusYetAlsoRetriesQuietly() {
        val d = RefreshPolicy.onFailure(transient = true, attempt = 1, lastGoodAt = 0L, now = now)
        assertEquals(RefreshPolicy.Decision(retry = true, showError = false), d)
    }

    @Test fun errorShowsOnceRetriesAreUsedUp() {
        val d = RefreshPolicy.onFailure(transient = true, attempt = RefreshPolicy.MAX_RETRIES, lastGoodAt = fresh, now = now)
        assertEquals(RefreshPolicy.Decision(retry = false, showError = true), d)
    }

    @Test fun errorShowsWhenLastGoodIsOldButStillRetries() {
        val d = RefreshPolicy.onFailure(transient = true, attempt = 0, lastGoodAt = old, now = now)
        assertEquals(RefreshPolicy.Decision(retry = true, showError = true), d)
    }

    @Test fun serverErrorShowsAtOnceWithoutRetry() {
        val d = RefreshPolicy.onFailure(transient = false, attempt = 0, lastGoodAt = fresh, now = now)
        assertEquals(RefreshPolicy.Decision(retry = false, showError = true), d)
    }
}
