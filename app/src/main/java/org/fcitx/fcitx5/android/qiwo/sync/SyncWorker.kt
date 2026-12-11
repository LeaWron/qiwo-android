/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Qiwo
 */
package org.fcitx.fcitx5.android.qiwo.sync

import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import timber.log.Timber
import java.util.concurrent.TimeUnit

/** 按用户设置的间隔执行 WebDAV 双向同步，系统可能延迟后台任务。 */
class SyncWorker(context: Context, params: WorkerParameters) :
    CoroutineWorker(context, params) {

    override suspend fun doWork(): Result {
        val config = QiwoSync.loadConfig()
        if (!config.isConfigured || !config.autoSync) return Result.success()
        val summary = QiwoSync.run(SyncMode.Sync)
        Timber.i("auto sync: up=${summary.uploaded} down=${summary.downloaded} errors=${summary.errors.size}")
        return if (summary.hasErrors) Result.retry() else Result.success()
    }

    companion object {
        internal const val WORK_NAME = "qiwo-webdav-sync"

        fun applySchedule(context: Context) {
            val wm = WorkManager.getInstance(context)
            val config = QiwoSync.loadConfig()
            if (config.isConfigured && config.autoSync) {
                val request = PeriodicWorkRequestBuilder<SyncWorker>(
                    config.autoSyncMinutes.coerceAtLeast(WebDavConfig.MIN_AUTO_SYNC_MINUTES).toLong(),
                    TimeUnit.MINUTES
                )
                    .setConstraints(
                        Constraints.Builder()
                            .setRequiredNetworkType(NetworkType.CONNECTED)
                            .build()
                    )
                    .build()
                wm.enqueueUniquePeriodicWork(WORK_NAME, ExistingPeriodicWorkPolicy.UPDATE, request)
            } else {
                wm.cancelUniqueWork(WORK_NAME)
            }
        }
    }
}
