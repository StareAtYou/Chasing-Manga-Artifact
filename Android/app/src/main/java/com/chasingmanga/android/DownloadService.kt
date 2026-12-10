package com.chasingmanga.android

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.IBinder
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.collect

/** Foreground lifetime belongs to the queue, never to an Activity or reader screen. */
class DownloadService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var observing = false
    private var latestStartId = 0

    override fun onCreate() {
        super.onCreate()
        createChannels(this)
        startForeground(ACTIVE_ID, notification(this, "准备离线下载", "正在恢复本地下载队列", ACTIVE_CHANNEL, true))
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        latestStartId = startId
        startForeground(
            ACTIVE_ID,
            notification(this, "漫画离线下载中", "正在处理本地下载队列", ACTIVE_CHANNEL, true),
        )
        if (!observing) {
            observing = true
            scope.launch {
                val repository = MangaRepository.get(this@DownloadService)
                try {
                    repository.awaitReady()
                    repository.downloads.collect { entries ->
                        val active =
                            entries.filter { it.state == "running" || it.state == "queued" }
                        if (active.isEmpty()) {
                            if (stopSelfResult(latestStartId))
                                stopForeground(STOP_FOREGROUND_REMOVE)
                        } else {
                            val completed = active.sumOf { it.completed }
                            val total = active.sumOf { it.total }
                            val detail = "${active.size} 个章节 · $completed / $total 页"
                            getSystemService(NotificationManager::class.java)
                                .notify(
                                    ACTIVE_ID,
                                    notification(
                                        this@DownloadService,
                                        "漫画离线下载中",
                                        detail,
                                        ACTIVE_CHANNEL,
                                        true,
                                    ),
                                )
                        }
                    }
                } catch (_: CancellationException) {} catch (_: Exception) {
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf()
                }
            }
        }
        return START_STICKY
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        // Android 15 limits dataSync foreground lifetimes. Preserve resumable pages and yield
        // immediately.
        MangaRepository.get(this).requestPauseActiveDownloads("系统已暂停长时间后台下载，请返回应用继续")
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        private const val ACTIVE_CHANNEL = "offline-downloads"
        private const val ERROR_CHANNEL = "offline-errors"
        private const val ACTIVE_ID = 201

        private fun createChannels(context: Context) {
            val manager = context.getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(
                NotificationChannel(ACTIVE_CHANNEL, "离线下载", NotificationManager.IMPORTANCE_LOW)
                    .apply { description = "后台离线下载进度" }
            )
            manager.createNotificationChannel(
                NotificationChannel(ERROR_CHANNEL, "下载错误", NotificationManager.IMPORTANCE_DEFAULT)
            )
        }

        private fun notification(
            context: Context,
            title: String,
            text: String,
            channel: String,
            ongoing: Boolean,
        ): Notification {
            val builder =
                Notification.Builder(context, channel)
                    .setSmallIcon(android.R.drawable.stat_sys_download)
                    .setContentTitle(title)
                    .setContentText(text)
                    .setOnlyAlertOnce(ongoing)
                    .setOngoing(ongoing)
                    .setCategory(
                        if (ongoing) Notification.CATEGORY_PROGRESS else Notification.CATEGORY_ERROR
                    )
            context.packageManager.getLaunchIntentForPackage(context.packageName)?.let { launch ->
                builder.setContentIntent(
                    PendingIntent.getActivity(
                        context,
                        0,
                        launch,
                        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                    )
                )
            }
            return builder.build()
        }

        fun notifyUpdates(context: Context, title: String, chapters: List<MangaChapter>) {
            if (
                Build.VERSION.SDK_INT >= 33 &&
                    context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) !=
                        PackageManager.PERMISSION_GRANTED
            )
                return
            val manager = context.getSystemService(NotificationManager::class.java)
            val channel = "chapter-updates"
            manager.createNotificationChannel(
                NotificationChannel(channel, "新章节通知", NotificationManager.IMPORTANCE_DEFAULT)
            )
            manager.notify(
                (title.hashCode() and 0x7fffffff).coerceAtLeast(1000),
                notification(
                    context,
                    "$title · ${chapters.size} 个新章节",
                    chapters.joinToString("、") { it.title },
                    channel,
                    false,
                ),
            )
        }

        fun notifyError(context: Context, title: String, message: String) {
            if (
                Build.VERSION.SDK_INT >= 33 &&
                    context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) !=
                        PackageManager.PERMISSION_GRANTED
            )
                return
            createChannels(context)
            context
                .getSystemService(NotificationManager::class.java)
                .notify(
                    (title.hashCode() and 0x7fffffff).coerceAtLeast(1000),
                    notification(context, "$title 下载失败", message, ERROR_CHANNEL, false),
                )
        }
    }
}
