package com.tlisonbee.mediasync.sync

import android.Manifest
import android.app.Notification
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.MediaScannerConnection
import android.os.Environment
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.core.net.toUri
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.tlisonbee.mediasync.MediaSyncApp
import com.tlisonbee.mediasync.R
import com.tlisonbee.mediasync.app
import com.tlisonbee.mediasync.ui.MainActivity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.IOException
import java.nio.file.Path
import java.util.concurrent.TimeUnit

/** Where a running sync is, for the status screen. */
data class Progress(val stage: SyncStage, val done: Int, val total: Int, val bytes: Long) {
    fun describe(): String = when (stage) {
        SyncStage.SCANNING -> "Reading files: ${fmt(done)} of ${fmt(total)}"
        SyncStage.PULLING -> "Checking the server"
        SyncStage.DOWNLOADING -> "Downloading: ${bytes(bytes)}"
        SyncStage.UPLOADING -> if (total > 0) "Uploading: ${fmt(done)} of ${fmt(total)} files, ${bytes(bytes)}" else "Uploading: ${bytes(bytes)}"
    }

    private fun fmt(n: Int) = "%,d".format(n)
}

/**
 * What the worker is doing, or has been asked to do and hasn't started yet ([started] false: it
 * waits its turn, or for a network). Known from the moment a button queues the work, before the
 * sync reports any progress.
 */
data class SyncActivity(val kind: Kind, val started: Boolean) {
    enum class Kind(val label: String) {
        CHECK("Checking for changes"),
        APPLY("Applying your choices"),
        SYNC("Syncing"),
    }

    companion object {
        fun kindOf(mode: String?): Kind? = when (mode) {
            SyncWorker.MODE_CHECK -> Kind.CHECK
            SyncWorker.MODE_APPLY -> Kind.APPLY
            SyncWorker.MODE_SYNC -> Kind.SYNC
            else -> null
        }
    }
}

object SyncState {
    private val _progress = MutableStateFlow<Progress?>(null)
    val progress: StateFlow<Progress?> = _progress.asStateFlow()

    internal fun set(progress: Progress?) {
        _progress.value = progress
    }
}

/**
 * One sync, run by WorkManager as a foreground job with a progress notification, so the first
 * sync (the whole library) can take as long as it needs.
 */
class SyncWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val app = applicationContext.app
        val settings = app.settings
        val config = settings.config
        val token = settings.token
        if (config == null || token == null || !settings.approved) return Result.success()
        if (!Environment.isExternalStorageManager()) {
            settings.recordError("MediaSync needs All files access to read and write Music/. Open the app to grant it.")
            return Result.failure()
        }
        // The periodic job checks or syncs, as the review setting says at the time it runs.
        val mode = inputData.getString(MODE) ?: if (ReviewSettings(app.index).enabled) MODE_CHECK else MODE_SYNC
        // For the status screen, which learns of the periodic job's mode only this way.
        setProgress(workDataOf(MODE to mode))
        // A check only reads; a sync or apply may move the whole library and gets a progress notification.
        // Not allowed when started from the background on recent Android; then it runs as a plain job.
        if (mode != MODE_CHECK) {
            runCatching { setForeground(foregroundInfo(null)) }
                .onFailure { Log.i(TAG, "Syncing without a foreground notification: ${it.message}") }
        }

        return lock.withLock {
            withContext(Dispatchers.IO) {
                try {
                    // Folders the server renamed (photos/ to images/photos/ in server 0.5.0) are followed first.
                    val config = followRenames(config, ApiClient(config.serverUrl, token), app.index)?.also(settings::updateConfig) ?: config
                    val engine = engine(config, token)
                    when (mode) {
                        MODE_CHECK -> {
                            var review = engine.check()
                            // Videos picked on this phone come (or go) without asking again.
                            val picked = ReviewQueue.takePicked(applicationContext, review.incoming.flatMap { g -> g.items.map { it.id } }.toSet())
                            if (picked.isNotEmpty()) {
                                val report = engine.apply(Decisions(acceptIncoming = picked))
                                log.finished("apply: ${picked.size} picked videos", report)
                                settings.recordSuccess(report.summary(), report.warnings)
                                review = engine.review()
                            }
                            log.checked(review)
                            settings.recordCheck()
                            notifyReview(review)
                        }
                        MODE_APPLY -> {
                            val decisions = ReviewQueue.take(applicationContext)
                            if (decisions != null) {
                                val report = engine.apply(decisions)
                                log.finished("apply: ${describe(decisions)}", report)
                                settings.recordSuccess(report.summary(), report.warnings)
                                afterSync(report, ApiClient(config.serverUrl, token), config)
                                notifyFailed(report)
                            } else {
                                log.note("apply: nothing was queued to apply (the decision was lost or already applied)")
                            }
                            notifyReview(engine.review())
                        }
                        else -> {
                            val report = engine.sync(allowDeletes = inputData.getBoolean(ALLOW_DELETES, false))
                            log.finished("sync", report)
                            settings.recordSuccess(report.summary(), report.warnings)
                            afterSync(report, ApiClient(config.serverUrl, token), config)
                            notifyFailed(report)
                        }
                    }
                    Result.success()
                } catch (e: ApiException) {
                    log.failed(mode, e)
                    settings.recordError(e.message ?: "The server refused the sync")
                    if (e.status == 401) Result.failure() else Result.retry()
                } catch (e: IOException) {
                    log.failed(mode, e)
                    settings.recordError("Couldn't reach the server: ${SyncEngine.reason(e)}")
                    Result.retry()
                } catch (e: Exception) {
                    // Anything else is a bug: said on screen and kept in the log with where it happened,
                    // instead of the job ending with nothing to show for it.
                    Log.e(TAG, "$mode failed", e)
                    log.failed(mode, e)
                    settings.recordError("The $mode stopped on an error: ${SyncEngine.reason(e)}. The sync log has the details.")
                    Result.failure()
                } finally {
                    SyncState.set(null)
                }
            }
        }
    }

    private fun engine(config: ClientConfig, token: String): SyncEngine {
        var lastShown = 0L
        val listener = object : SyncListener {
            override fun progress(stage: SyncStage, done: Int, total: Int, bytes: Long, totalBytes: Long) {
                val previous = SyncState.progress.value
                val progress = Progress(
                    stage,
                    if (done >= 0) done else previous?.done ?: 0,
                    if (total >= 0) total else previous?.total ?: 0,
                    bytes,
                )
                SyncState.set(progress)
                val now = System.currentTimeMillis()
                if (now - lastShown > 1_000) {
                    lastShown = now
                    runCatching { setForegroundAsync(foregroundInfo(progress)) }
                }
            }

            /**
             * Music players learn about tag edits, renames and deletions through MediaStore; the
             * Segue hears straight away, through a broadcast only it can receive.
             */
            override fun filesChanged(paths: List<Path>) {
                paths.chunked(500).forEach { chunk ->
                    MediaScannerConnection.scanFile(applicationContext, chunk.map { it.toString() }.toTypedArray(), null, null)
                    applicationContext.sendBroadcast(
                        android.content.Intent(PLAYER_FILES_CHANGED).setPackage(PLAYER_PACKAGE)
                            .putStringArrayListExtra(PLAYER_EXTRA_PATHS, ArrayList(chunk.map { it.toString() })),
                        PLAYER_PERMISSION,
                    )
                }
            }
        }
        val pictures = applicationContext.cacheDir.toPath().resolve("pictures")
        return SyncEngine(config, ApiClient(config.serverUrl, token), applicationContext.app.index, pictures, log = { Log.i(TAG, it) }, listener = listener,
            // Shared storage ignores case: "IRON MAIDEN/x" lands in an existing "Iron Maiden" folder.
            ignoresCase = true,
        )
    }

    /**
     * Says what waits for approval, once per distinct list; cleared when nothing does. Its Accept
     * all applies the list as notified, not anything that turned up since.
     */
    private val log get() = applicationContext.app.syncLog

    private fun describe(decisions: Decisions) = listOfNotNull(
        decisions.acceptIncoming.size.takeIf { it > 0 }?.let { "accept $it from the server" },
        decisions.acceptOutgoing.size.takeIf { it > 0 }?.let { "accept $it from this phone" },
        decisions.undo.size.takeIf { it > 0 }?.let { "undo $it" },
        decisions.revert.takeIf { it.isNotEmpty() }?.let { "revert " + it.joinToString { r -> "r$r" } },
    ).joinToString(", ").ifEmpty { "nothing" }

    /** Says when changes that were accepted (or a sync tried) didn't go through, with the first reason. */
    private fun notifyFailed(report: SyncReport) {
        val context = applicationContext
        val manager = NotificationManagerCompat.from(context)
        if (report.failures.isEmpty()) {
            manager.cancel(ID_FAILED)
            return
        }
        val n = report.failures.size
        val (first, reason) = report.failures.entries.first()
        val shown = report.warnings.firstOrNull { it.endsWith(reason) }?.removeSuffix(": $reason") ?: first
        val notification = NotificationCompat.Builder(context, MediaSyncApp.CHANNEL_ATTENTION)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle("$n ${if (n == 1) "change" else "changes"} didn't go through")
            .setContentText("$shown: $reason")
            .setStyle(NotificationCompat.BigTextStyle().bigText("$shown: $reason" + if (n > 1) "\n…and ${n - 1} more; the Sync tab has each reason" else ""))
            .setContentIntent(PendingIntent.getActivity(context, ID_FAILED, MainActivity.intent(context), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
            .setAutoCancel(true)
            .build()
        val allowed = ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        if (allowed) manager.notify(ID_FAILED, notification)
    }

    private fun notifyReview(review: Review) {
        val context = applicationContext
        val index = context.app.index
        if (review.isEmpty) {
            index.setState(NOTIFIED_REVIEW, null)
            NotificationManagerCompat.from(context).cancel(ID_REVIEW)
            return
        }
        if (index.state(NOTIFIED_REVIEW) == review.version) return
        index.setState(NOTIFIED_REVIEW, review.version)
        ReviewQueue.rememberNotified(context, review.acceptAll())
        val text = review.groups.take(4).joinToString("\n") { "${it.title} (${it.items.size})" } +
            if (review.groups.size > 4) "\n…and ${review.groups.size - 4} more" else ""
        val acceptAll = PendingIntent.getBroadcast(
            context, ID_REVIEW, Intent(context, AcceptAllReceiver::class.java), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val notification = NotificationCompat.Builder(context, MediaSyncApp.CHANNEL_ATTENTION)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(review.summary("this phone").replaceFirstChar { it.uppercase() })
            .setContentText(text.lineSequence().first())
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setContentIntent(PendingIntent.getActivity(context, ID_REVIEW, MainActivity.intent(context), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
            .addAction(0, "Accept all", acceptAll)
            .setAutoCancel(true)
            .build()
        val allowed = ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        if (allowed) NotificationManagerCompat.from(context).notify(ID_REVIEW, notification)
    }

    /** Notifications for what needs a person: held-back deletions and new resolve-queue entries. */
    private fun afterSync(report: SyncReport, api: ApiClient, config: ClientConfig) {
        val settings = applicationContext.app.settings
        report.warnings.filter { "--allow-deletes" in it }.forEach {
            notify(ID_DELETES, "MediaSync held back deletions", "Open MediaSync to review them.", MainActivity.intent(applicationContext))
        }
        val open = runCatching { api.openIssues() }.getOrNull() ?: return
        val fresh = open.filter { it.id !in settings.notifiedIssues }
        if (fresh.isNotEmpty()) {
            val n = open.size
            val web = Intent(Intent.ACTION_VIEW, (config.serverUrl + "/resolve").toUri())
            notify(ID_ISSUES, "$n ${if (n == 1) "file needs" else "files need"} a decision", fresh.take(3).joinToString("\n") { it.path }, web)
        }
        settings.notifiedIssues = open.map { it.id }.toSet()
    }

    private fun notify(id: Int, title: String, text: String, intent: Intent) {
        val notification = NotificationCompat.Builder(applicationContext, MediaSyncApp.CHANNEL_ATTENTION)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(title)
            .setContentText(text.lineSequence().first())
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setContentIntent(PendingIntent.getActivity(applicationContext, id, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
            .setAutoCancel(true)
            .build()
        val allowed = ContextCompat.checkSelfPermission(applicationContext, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        if (allowed) NotificationManagerCompat.from(applicationContext).notify(id, notification)
    }

    override suspend fun getForegroundInfo(): ForegroundInfo = foregroundInfo(null)

    private fun foregroundInfo(progress: Progress?): ForegroundInfo {
        val builder = NotificationCompat.Builder(applicationContext, MediaSyncApp.CHANNEL_PROGRESS)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle("Syncing music")
            .setContentText(progress?.describe() ?: "Starting")
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(PendingIntent.getActivity(applicationContext, 0, MainActivity.intent(applicationContext), PendingIntent.FLAG_IMMUTABLE))
        if (progress != null && progress.total > 0 && progress.stage != SyncStage.PULLING) {
            builder.setProgress(progress.total, progress.done.coerceAtMost(progress.total), false)
        } else {
            builder.setProgress(0, 0, true)
        }
        val notification: Notification = builder.build()
        return ForegroundInfo(ID_PROGRESS, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
    }

    companion object {
        private const val TAG = "MediaSync"
        const val ALLOW_DELETES = "allowDeletes"
        const val MODE = "mode"
        const val MODE_SYNC = "sync"
        const val MODE_CHECK = "check"
        const val MODE_APPLY = "apply"
        private const val ID_PROGRESS = 1
        private const val ID_ISSUES = 2
        private const val ID_DELETES = 3
        const val ID_REVIEW = 4
        private const val ID_FAILED = 5
        private const val NOTIFIED_REVIEW = "notifiedReview"

        /** Periodic and on-demand syncs never run the engine at the same time. */
        private val lock = Mutex()
    }
}

/**
 * When to run the worker. Asking before syncing (the default): a check as often as the setting
 * says, on any network, and applying what was approved right away. Otherwise a sync every 15
 * minutes on Wi-Fi (Android's minimum).
 */
object SyncScheduler {
    private const val PERIODIC = "sync-periodic"
    private const val NOW = "sync-now"
    private const val CHECK = "check-now"
    private const val APPLY = "apply"

    /** Also called after the review settings change: the new interval replaces the old one. */
    fun schedulePeriodic(context: Context) {
        val review = ReviewSettings(context.app.index)
        val minutes = if (review.enabled) review.checkMinutes.toLong() else 15L
        val network = if (review.enabled) NetworkType.CONNECTED else NetworkType.UNMETERED
        val request = PeriodicWorkRequestBuilder<SyncWorker>(minutes, TimeUnit.MINUTES)
            .setConstraints(Constraints.Builder().setRequiredNetworkType(network).build())
            .build()
        WorkManager.getInstance(context).enqueueUniquePeriodicWork(PERIODIC, ExistingPeriodicWorkPolicy.UPDATE, request)
    }

    fun checkNow(context: Context, replace: Boolean = false) =
        oneTime(context, CHECK, if (replace) ExistingWorkPolicy.APPEND_OR_REPLACE else ExistingWorkPolicy.KEEP, SyncWorker.MODE_CHECK)

    /** What the worker is doing, or has been asked to do next; null when it's idle. */
    fun activity(context: Context): Flow<SyncActivity?> {
        val work = WorkManager.getInstance(context)
        // In priority order for work that's waiting: what was asked for most explicitly first.
        val named = listOf(APPLY to SyncActivity.Kind.APPLY, NOW to SyncActivity.Kind.SYNC, CHECK to SyncActivity.Kind.CHECK, PERIODIC to null)
            .map { (name, kind) -> work.getWorkInfosForUniqueWorkFlow(name).map { infos -> Triple(name, kind, infos) } }
        return combine(named) { all ->
            val running = all.firstNotNullOfOrNull { (_, kind, infos) ->
                infos.firstOrNull { it.state == WorkInfo.State.RUNNING }?.let { SyncActivity.kindOf(it.progress.getString(SyncWorker.MODE)) ?: kind ?: SyncActivity.Kind.CHECK }
            }
            // The periodic job is always enqueued between runs, so only the requested ones count as waiting.
            val waiting = all.firstOrNull { (name, _, infos) -> name != PERIODIC && infos.any { it.state == WorkInfo.State.ENQUEUED || it.state == WorkInfo.State.BLOCKED } }?.second
            when {
                running != null -> SyncActivity(running, started = true)
                waiting != null -> SyncActivity(waiting, started = false)
                else -> null
            }
        }.distinctUntilChanged()
    }

    /** Applies the decisions in [ReviewQueue]; each run takes all of them, so later taps queue behind. */
    fun apply(context: Context) = oneTime(context, APPLY, ExistingWorkPolicy.APPEND_OR_REPLACE, SyncWorker.MODE_APPLY)

    private fun oneTime(context: Context, name: String, policy: ExistingWorkPolicy, mode: String) {
        val request = OneTimeWorkRequestBuilder<SyncWorker>()
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .setInputData(workDataOf(SyncWorker.MODE to mode))
            .build()
        WorkManager.getInstance(context).enqueueUniqueWork(name, policy, request)
    }

    fun syncNow(context: Context, allowDeletes: Boolean = false) {
        val request = OneTimeWorkRequestBuilder<SyncWorker>()
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .setInputData(workDataOf(SyncWorker.MODE to SyncWorker.MODE_SYNC, SyncWorker.ALLOW_DELETES to allowDeletes))
            .build()
        // A sync already running finishes first; asking again during it doesn't restart it.
        val policy = if (allowDeletes) ExistingWorkPolicy.APPEND_OR_REPLACE else ExistingWorkPolicy.KEEP
        WorkManager.getInstance(context).enqueueUniqueWork(NOW, policy, request)
    }

    fun cancelAll(context: Context) {
        WorkManager.getInstance(context).apply {
            cancelUniqueWork(PERIODIC)
            cancelUniqueWork(NOW)
            cancelUniqueWork(CHECK)
            cancelUniqueWork(APPLY)
        }
    }
}

// Segue (the player/ module), told of each sync's changes.
/** Segue (github.com/tblisonb/Segue); before its 1.0.0 it was com.tlisonbee.mediasync.player. */
private const val PLAYER_PACKAGE = "com.tlisonbee.segue"
private const val PLAYER_PERMISSION = "com.tlisonbee.mediasync.permission.PLAYER"
private const val PLAYER_FILES_CHANGED = "com.tlisonbee.mediasync.action.FILES_CHANGED"
private const val PLAYER_EXTRA_PATHS = "paths"
