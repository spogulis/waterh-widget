package com.spogulis.waterhwidget

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.time.LocalDate
import java.time.LocalTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.TimeUnit

/**
 * Reads the bottle over BLE, keeps the sips on the phone, acks them on the
 * bottle, uploads them to the server's POST /bottle, and repaints the widget.
 * Replaces the WaterH app: run only one of the two, or they race for the sips.
 */
class BottleWorker(appContext: Context, params: WorkerParameters) :
    CoroutineWorker(appContext, params) {

    // One bottle session at a time: the periodic and the "now" run share the
    // pending-sips queue and the bottle allows a single connection.
    override suspend fun doWork(): Result = LOCK.withLock { work() }

    private suspend fun work(): Result = withContext(Dispatchers.IO) {
        val ctx = applicationContext
        val mac = Config.bottleMac(ctx)
        if (!Config.bottleEnabled(ctx) || mac.isEmpty()) return@withContext Result.success()
        val server = Config.loadServer(ctx)
        val time = LocalTime.now().format(HHMM)

        var counter: Pair<LocalDate, Int>? = null
        var uploadNote = ""
        val session = BottleGatt(ctx, mac)
        val line = try {
            val res = session.sync(
                persist = { sips, info ->
                    // Junk records (0 ml, impossible amounts) would make the server
                    // reject the whole batch forever; they still get acked away.
                    val keep = sips.filter { it.ml in 1..MAX_SIP_ML }
                    Config.savePendingSips(ctx, PendingSips.add(Config.pendingSips(ctx), keep))
                    info?.todayMl?.let { counter = LocalDate.now() to it }
                },
                afterAck = {
                    uploadNote = upload(ctx, server, counter)
                    // Show Garmin's total (bottle + coffee) on the bottle's screen.
                    if (server != null) runCatching { Api.fetchStatus(server) }.getOrNull()
                        ?.also { Config.saveStatus(ctx, it) }?.intakeMl
                    else null
                },
            )
            buildString {
                append("$time · ${res.sips} new sip${if (res.sips == 1) "" else "s"}")
                if (res.info == null) append(" · ⚠ bottle didn't answer")
                res.info?.batteryPct?.let { append(" · battery $it%") }
                if (res.clockFixed) append(" · clock set")
                append(uploadNote)
            }
        } catch (e: BottleGatt.BottleException) {
            // Not reachable is normal (bottle elsewhere); still try to upload leftovers.
            "$time · ${e.message}" + upload(ctx, server, null)
        } catch (e: Exception) {
            "$time · ${e.javaClass.simpleName}: ${e.message}"
        }
        Config.saveBottleTrace(ctx, session.trace)
        Config.saveBottleResult(ctx, line)
        WaterWidgetProvider.renderAll(ctx)
        Result.success()
    }

    /** Uploads every pending sip; returns a short note for the result line. */
    private fun upload(ctx: Context, server: Config.Server?, counter: Pair<LocalDate, Int>?): String {
        val pending = PendingSips.decode(Config.pendingSips(ctx))
        if (pending.isEmpty() && counter == null) return ""
        if (server == null) return " · ${pending.size} waiting (no server set)"
        return try {
            val r = Api.postBottle(server, PendingSips.uploadBody(pending, counter?.first, counter?.second))
            Config.savePendingSips(ctx, PendingSips.remove(Config.pendingSips(ctx), pending))
            buildString {
                append(" · uploaded")
                if (r.syncOk == false) append(", Garmin sync failed")
                if (r.counterDiffMl != null && r.counterDiffMl != 0) append(" · bottle counter differs by ${r.counterDiffMl} ml")
            }
        } catch (e: Exception) {
            " · ${pending.size} waiting (${e.message ?: e.javaClass.simpleName})"
        }
    }

    companion object {
        private val LOCK = Mutex()
        private const val PERIODIC = "bottle-read"
        private const val NOW = "bottle-read-now"
        private const val MAX_SIP_ML = 2000
        private val HHMM: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm")

        /** Every 15 min (WorkManager's minimum); Doze may stretch it. Sips wait safely on the bottle. */
        fun schedule(ctx: Context) {
            val wm = WorkManager.getInstance(ctx)
            if (!Config.bottleEnabled(ctx)) {
                wm.cancelUniqueWork(PERIODIC)
                return
            }
            val req = PeriodicWorkRequestBuilder<BottleWorker>(15, TimeUnit.MINUTES).build()
            wm.enqueueUniquePeriodicWork(PERIODIC, ExistingPeriodicWorkPolicy.UPDATE, req)
        }

        fun runNow(ctx: Context) {
            val req = OneTimeWorkRequestBuilder<BottleWorker>().build()
            WorkManager.getInstance(ctx).enqueueUniqueWork(NOW, ExistingWorkPolicy.KEEP, req)
        }
    }
}
