package com.galaxyssi.chat

import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.work.BackoffPolicy
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

internal object HealthMotionPolicy {
    fun resumeSteps(enabled: Boolean, active: Boolean): Boolean = enabled && !active

    fun canStartSteps(userRequested: Boolean, enabled: Boolean, permitted: Boolean): Boolean =
        permitted && (userRequested || enabled)

    fun renewCycling(registered: Boolean, restart: Boolean, now: Long, registeredAt: Long, sampledAt: Long): Boolean =
        restart || !registered || now - maxOf(registeredAt, sampledAt) >= 30 * 60_000L

    fun retry(success: Boolean, attempt: Int): Boolean = !success && attempt < 2
}

internal object HealthMotionRecovery {
    private const val CHECK = "health-motion-check"
    private const val RETRY = "health-motion-retry"
    private const val TAG = "HealthMotionRecovery"

    fun onStartup(context: Context) {
        val app = context.applicationContext
        HealthCyclingTracking.worker.launch { restore(app) }
    }

    @Synchronized
    fun schedule(context: Context, retry: Boolean = false) {
        runCatching {
            val manager = WorkManager.getInstance(context)
            if (!HealthPhoneStepStore(context).enabled && !HealthCyclingStore(context).enabled) {
                manager.cancelUniqueWork(CHECK)
                manager.cancelUniqueWork(RETRY)
                return
            }
            manager.enqueueUniquePeriodicWork(CHECK, ExistingPeriodicWorkPolicy.KEEP,
                PeriodicWorkRequestBuilder<HealthMotionWorker>(15, TimeUnit.MINUTES)
                    .setInitialDelay(15, TimeUnit.MINUTES).build())
            if (retry) manager.enqueueUniqueWork(RETRY, ExistingWorkPolicy.KEEP,
                OneTimeWorkRequestBuilder<HealthMotionWorker>()
                    .setInitialDelay(1, TimeUnit.MINUTES)
                    .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 1, TimeUnit.MINUTES).build())
        }.onFailure { Log.w(TAG, "Recovery scheduling unavailable") }
    }

    suspend fun restore(context: Context, restart: Boolean = false, fromWorker: Boolean = false): Boolean {
        // Use the boot/package broadcast window directly, before waiting for Play services.
        var requested = false
        val steps = runCatching {
            if (HealthMotionPolicy.resumeSteps(HealthPhoneStepStore(context).enabled,
                    HealthPhoneStepUpdates.readings.value?.active == true) && HealthPhoneStepService.hasPermission(context)) {
                // No START action: the service rechecks consent on its own queue.
                val intent = Intent(context, HealthPhoneStepService::class.java)
                if (fromWorker) intent.action = HealthPhoneStepService.WORKER_RESUME
                checkNotNull(context.startForegroundService(intent))
                requested = true
                Log.i(TAG, "Step service resume requested")
            }
        }.onFailure { Log.w(TAG, "Step service resume deferred: ${it.javaClass.simpleName}") }
        val cycling = try {
            HealthCyclingTracking.recover(context, restart)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            false
        }
        if (!cycling) Log.w(TAG, "Cycling registration deferred")
        // A successful Context call alone does not establish a sensor listener.
        val active = !requested || !fromWorker || withTimeoutOrNull(5_000) {
            HealthPhoneStepUpdates.readings.first { it?.active == true }
        } != null
        val success = steps.isSuccess && active && cycling
        if (!fromWorker && (restart || !success)) schedule(context, retry = !success)
        return success
    }
}

class HealthMotionWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val ok = HealthMotionRecovery.restore(applicationContext, fromWorker = true)
        if (HealthMotionPolicy.retry(ok, runAttemptCount)) Result.retry() else Result.success()
    }
}
