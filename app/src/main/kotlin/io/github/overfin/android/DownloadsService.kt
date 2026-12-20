package io.github.overfin.android

import android.app.Notification
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.offline.Download
import androidx.media3.exoplayer.offline.DownloadManager
import androidx.media3.exoplayer.offline.DownloadService
import androidx.media3.exoplayer.scheduler.PlatformScheduler
import androidx.media3.exoplayer.scheduler.Scheduler

// The downloads' background service: Media3's, which keeps the app on
// while pieces come (Downloads), with a notification of their progress.
// When Wi-Fi goes, Android's job scheduler starts it again once it's back.
@OptIn(UnstableApi::class)
class DownloadsService : DownloadService(Downloads.NOTIFICATION, DEFAULT_FOREGROUND_NOTIFICATION_UPDATE_INTERVAL) {
    override fun getDownloadManager(): DownloadManager = Downloads.init(this).manager

    override fun onCreate() {
        super.onCreate()
        // Media3's service lets downloads go as it starts: they wait again while a title plays.
        if (Downloads.pausedForWatching) downloadManager.pauseDownloads()
    }

    override fun getScheduler(): Scheduler = PlatformScheduler(this, JOB_ID)

    override fun getForegroundNotification(downloads: MutableList<Download>, notMetRequirements: Int): Notification =
        Downloads.notification(this, downloads, notMetRequirements)

    private companion object {
        const val JOB_ID = 1
    }
}
