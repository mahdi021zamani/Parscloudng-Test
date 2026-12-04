package com.v2ray.ang.service

import android.content.Context
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters
import com.v2ray.ang.AppConfig
import com.v2ray.ang.core.LauncherManager
import com.v2ray.ang.util.LogUtil
import com.v2ray.ang.handler.SubscriptionLicenseRepository
import java.util.concurrent.TimeUnit

/**
 * Revalidates the saved PARSCLOUD key. The periodic check is a fallback; network
 * availability callbacks also enqueue an immediate check while the VPN service runs.
 */
class SubscriptionLicenseWorker(
    appContext: Context,
    workerParams: WorkerParameters,
) : Worker(appContext, workerParams) {

    override fun doWork(): Result {
        LogUtil.w(AppConfig.TAG, "Subscription monitor: worker started; runAttemptCount=$runAttemptCount")
        return when (val storedResult = SubscriptionLicenseRepository.readStoredLicense()) {
            is SubscriptionLicenseRepository.StoredLicenseReadResult.Missing -> {
                LogUtil.w(AppConfig.TAG, "Subscription monitor: no stored license; stopping any active core service")
                stopActiveServices("stored license missing")
                Result.success()
            }

            is SubscriptionLicenseRepository.StoredLicenseReadResult.Unreadable -> {
                // A storage/Keystore failure is not proof that the entitlement is absent.
                // Keep the tunnel untouched and retry instead of issuing a false STOP.
                LogUtil.e(AppConfig.TAG, "Subscription monitor: stored license unreadable; retrying without stopping VPN (${storedResult.reason})")
                Result.retry()
            }

            is SubscriptionLicenseRepository.StoredLicenseReadResult.Found -> {
                val license = storedResult.license
                LogUtil.w(AppConfig.TAG, "Subscription monitor: stored license found; validating with server")
                when (val result = SubscriptionLicenseRepository.validate(license.key)) {
                    is SubscriptionLicenseRepository.ValidationResult.Active -> {
                        LogUtil.w(AppConfig.TAG, "Subscription monitor: server validation ACTIVE")
                        if (SubscriptionLicenseRepository.saveActiveLicense(
                            license.key, result.expiresAtMillis, result.serverTimeMillis
                        )) {
                            LogUtil.w(AppConfig.TAG, "Subscription monitor: active license expiry saved")
                            Result.success()
                        } else {
                            LogUtil.w(AppConfig.TAG, "Subscription monitor: failed to save active license; retrying")
                            Result.retry()
                        }
                    }

                    is SubscriptionLicenseRepository.ValidationResult.Rejected -> {
                        LogUtil.w(AppConfig.TAG, "Subscription monitor: server rejected saved license; requesting stop through service message channel")
                        stopActiveServices("server rejected saved license")
                        Result.success()
                    }

                    SubscriptionLicenseRepository.ValidationResult.NetworkError -> {
                        val offlineAccess = SubscriptionLicenseRepository.hasOfflineAccess(license)
                        LogUtil.w(
                            AppConfig.TAG,
                            "Subscription monitor: validation ended with NETWORK_ERROR; offlineAccess=$offlineAccess"
                        )
                        // A failed request is not proof of revocation. The active-session
                        // monitor enforces the 24-hour offline grant for an existing tunnel.
                        Result.retry()
                    }
                }
            }
        }
    }

    private fun stopActiveServices(reason: String) {
        LogUtil.w(AppConfig.TAG, "Subscription monitor: stopping core services because $reason")
        LauncherManager.stopService(applicationContext)

        // LauncherManager sends a session-scoped STOP to the daemon's registered
        // service receiver. Do not add an unscoped stop broadcast here: a delayed
        // revocation signal could otherwise stop a newer session started meanwhile.
    }

    companion object {
        private const val WORK_NAME = "parscloud-subscription-license-monitor"
        private const val RECONNECT_WORK_NAME = "parscloud-subscription-license-reconnect-check"

        fun schedule(context: Context) {
            LogUtil.w(AppConfig.TAG, "Subscription monitor: scheduling periodic validation")
            val request = PeriodicWorkRequestBuilder<SubscriptionLicenseWorker>(
                12, TimeUnit.HOURS
            )
                .setConstraints(
                    Constraints.Builder()
                        .setRequiredNetworkType(NetworkType.CONNECTED)
                        .build()
                )
                .build()
            WorkManager.getInstance(context.applicationContext).enqueueUniquePeriodicWork(
                WORK_NAME,
                ExistingPeriodicWorkPolicy.UPDATE,
                request,
            )
        }

        /**
         * Queue a prompt revalidation after Android reports network availability.
         * WorkManager waits for a usable network and retries temporary failures.
         */
        fun checkAfterNetworkAvailable(context: Context) {
            LogUtil.w(AppConfig.TAG, "Subscription monitor: network callback requested one-time validation")
            val request = OneTimeWorkRequestBuilder<SubscriptionLicenseWorker>()
                .setConstraints(
                    Constraints.Builder()
                        .setRequiredNetworkType(NetworkType.CONNECTED)
                        .build()
                )
                .setBackoffCriteria(
                    androidx.work.BackoffPolicy.EXPONENTIAL,
                    10,
                    TimeUnit.SECONDS,
                )
                .build()
            WorkManager.getInstance(context.applicationContext).enqueueUniqueWork(
                RECONNECT_WORK_NAME,
                ExistingWorkPolicy.REPLACE,
                request,
            )
        }
    }
}
