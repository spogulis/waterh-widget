package com.spogulis.waterhwidget

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.CoroutineWorker
import androidx.work.Constraints
import androidx.work.Data
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.time.LocalDate
import java.util.concurrent.TimeUnit

/** Fetches /status (optionally running /sync first) and repaints the widget. */
class WidgetUpdateWorker(appContext: Context, params: WorkerParameters) :
    CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val ctx = applicationContext
        val server = Config.loadServer(ctx)
        if (server == null) {
            Config.saveError(ctx, ctx.getString(R.string.error_not_configured))
            WaterWidgetProvider.renderAll(ctx)
            return@withContext Result.success()
        }
        // Coffee taps first (they wait in PendingCoffee until the server has them).
        if (inputData.getBoolean(KEY_COFFEE, false) || PendingCoffee.decode(Config.pendingCoffee(ctx)).isNotEmpty()) {
            val left = sendCoffee(ctx, server)
            WaterWidgetProvider.renderAll(ctx)
            if (left) return@withContext if (inputData.getBoolean(KEY_COFFEE, false)) Result.retry() else Result.success()
            if (inputData.getBoolean(KEY_COFFEE, false)) return@withContext Result.success()
        }
        val result = try {
            if (inputData.getBoolean(KEY_SYNC, false)) Api.runSync(server)
            Config.saveStatus(ctx, Api.fetchStatus(server))
            Result.success()
        } catch (e: Exception) {
            // A network blip (Wi-Fi <-> mobile + WireGuard) is retried quietly; see RefreshPolicy.
            val d = RefreshPolicy.onFailure(
                RefreshPolicy.transient(e), runAttemptCount,
                Config.loadStatus(ctx)?.fetchedAt ?: 0L, System.currentTimeMillis(),
            )
            if (d.showError) Config.saveError(ctx, e.message ?: e.javaClass.simpleName)
            else Config.saveReconnecting(ctx)
            if (d.retry) Result.retry() else Result.success()
        }
        WaterWidgetProvider.renderAll(ctx)
        result
    }

    companion object {
        private const val KEY_SYNC = "sync"
        private const val KEY_COFFEE = "coffee"
        private const val PERIODIC_WORK = "waterh-refresh"
        private const val REFRESH_WORK = "waterh-refresh-now"
        // Separate names so a refresh tap can't cancel a pending delayed sync,
        // and coffee adds queue up instead of clobbering either.
        private const val SYNC_WORK = "waterh-sync-now"
        private const val ADD_WORK = "waterh-add"

        fun enqueueOnce(ctx: Context, sync: Boolean, delaySec: Long = 0) {
            val req = OneTimeWorkRequestBuilder<WidgetUpdateWorker>()
                .setInputData(Data.Builder().putBoolean(KEY_SYNC, sync).build())
                .setInitialDelay(delaySec, TimeUnit.SECONDS)
                .setConstraints(
                    Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()
                )
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, RefreshPolicy.BACKOFF_SECONDS, TimeUnit.SECONDS)
                .build()
            WorkManager.getInstance(ctx).enqueueUniqueWork(
                if (sync) SYNC_WORK else REFRESH_WORK, ExistingWorkPolicy.REPLACE, req
            )
        }

        /**
         * Keep a coffee (or an undo, negative ml) and send it once there is a network. It waits in PendingCoffee
         * through WireGuard reconnects and dead spots, retried with backoff, but only for the day it was tapped:
         * Garmin adds to today, so yesterday's coffee is dropped (the widget says so) rather than logged today.
         */
        fun enqueueAdd(ctx: Context, ml: Int, label: String) {
            val item = PendingCoffee.Item(System.currentTimeMillis(), LocalDate.now().toString(), ml, label)
            Config.editPendingCoffee(ctx) { PendingCoffee.add(it, item) to Unit }
            sendSoon(ctx)
        }

        /** Send whatever coffee waits; chained after a running send so none is missed. */
        fun sendSoon(ctx: Context) {
            val req = OneTimeWorkRequestBuilder<WidgetUpdateWorker>()
                .setInputData(Data.Builder().putBoolean(KEY_COFFEE, true).build())
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
                .build()
            WorkManager.getInstance(ctx).enqueueUniqueWork(
                ADD_WORK, ExistingWorkPolicy.APPEND_OR_REPLACE, req
            )
        }

        /**
         * Send today's waiting coffee, oldest first. True if some is still waiting (no connection yet).
         * A reply lost after sending may already be added: that one is not sent again (the widget says to check).
         */
        // One sender at a time: a refresh and a coffee send must not both send the same tap.
        private val sendLock = Any()

        fun sendCoffee(ctx: Context, server: Config.Server): Boolean = synchronized(sendLock) {
            val today = LocalDate.now().toString()
            val (items, dropped) = Config.editPendingCoffee(ctx) { json ->
                val (keep, n) = PendingCoffee.forToday(json, today)
                PendingCoffee.encode(keep) to (keep to n)
            }
            var note: String? = if (dropped > 0) ctx.getString(R.string.coffee_dropped_old, dropped) else null
            for (item in items) {
                try {
                    val st = Api.addIntake(server, item.ml)
                    Config.editPendingCoffee(ctx) { PendingCoffee.remove(it, item.id) to Unit }
                    if (st != null) Config.saveStatus(ctx, st)
                    // saveStatus mirrors the server ledger; bump locally only when
                    // talking to a pre-ledger server that didn't report it.
                    if (st == null || st.manualTodayMl < 0) Config.bumpCoffeeToday(ctx, today, item.ml)
                    if (item.ml > 0) Config.saveLastAdd(ctx, item.ml, item.label, today)
                    else Config.clearLastAdd(ctx)   // an undo consumed the last add
                } catch (e: Exception) {
                    if (Api.neverSent(e)) {
                        val n = PendingCoffee.decode(Config.pendingCoffee(ctx)).size
                        Config.saveError(ctx, ctx.getString(R.string.coffee_waiting, n))
                        return@synchronized true
                    }
                    Config.editPendingCoffee(ctx) { PendingCoffee.remove(it, item.id) to Unit }
                    note = ctx.getString(R.string.coffee_unsure, item.ml, item.label)
                }
            }
            if (note != null) Config.saveError(ctx, note)
            false
        }

        fun schedulePeriodic(ctx: Context) {
            val req = PeriodicWorkRequestBuilder<WidgetUpdateWorker>(30, TimeUnit.MINUTES)
                .setConstraints(
                    Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()
                )
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, RefreshPolicy.BACKOFF_SECONDS, TimeUnit.SECONDS)
                .build()
            WorkManager.getInstance(ctx)
                .enqueueUniquePeriodicWork(PERIODIC_WORK, ExistingPeriodicWorkPolicy.UPDATE, req)
        }

        fun cancelPeriodic(ctx: Context) {
            WorkManager.getInstance(ctx).cancelUniqueWork(PERIODIC_WORK)
        }
    }
}
