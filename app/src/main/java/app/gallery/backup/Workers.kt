package app.gallery.backup

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.provider.MediaStore
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkerParameters
import app.gallery.GalleryApp
import app.gallery.MainActivity
import app.gallery.R
import app.gallery.data.db.UploadRecord
import app.gallery.data.nextcloud.HttpException
import app.gallery.data.nextcloud.NcJson
import app.gallery.data.repo.OpPayload
import java.io.FileNotFoundException
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException

private const val CHANNEL = "backup"

internal fun ensureChannel(context: Context) {
    if (Build.VERSION.SDK_INT >= 26) {
        val nm = context.getSystemService(NotificationManager::class.java)
        if (nm.getNotificationChannel(CHANNEL) == null) {
            nm.createNotificationChannel(NotificationChannel(CHANNEL, "Nextcloud backup", NotificationManager.IMPORTANCE_LOW))
        }
    }
}

private fun openAppIntent(context: Context) = PendingIntent.getActivity(
    context, 0, Intent(context, MainActivity::class.java).putExtra("open", "nextcloud"),
    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
)

/** Uploads every queued UploadRecord, one at a time, as a foreground job with progress. */
class UploadWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {
    private val app get() = (applicationContext as GalleryApp).container

    override suspend fun getForegroundInfo(): ForegroundInfo = info("Backing up to Nextcloud", 0, 0)

    private fun info(text: String, done: Int, total: Int): ForegroundInfo {
        ensureChannel(applicationContext)
        val n = NotificationCompat.Builder(applicationContext, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_upload)
            .setContentTitle("Nextcloud backup")
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setProgress(total, done, total == 0)
            .setContentIntent(openAppIntent(applicationContext))
            .build()
        return if (Build.VERSION.SDK_INT >= 29) ForegroundInfo(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        else ForegroundInfo(NOTIF_ID, n)
    }

    override suspend fun doWork(): Result {
        val c = app
        if (c.accounts.account.value == null) return Result.success()
        val dao = c.db.uploads()
        var queue = dao.pending()
        if (queue.isEmpty()) return Result.success()
        c.backup.setProgress(BackupRepository.Progress(true, "Preparing…", 0, queue.size, 0, queue.sumOf { it.size }))
        runCatching { setForeground(info("Preparing…", 0, queue.size)) }
        // Totals grow if more items are queued while this run is going (another Upload tap, auto-upload).
        var total = queue.size
        var totalBytes = queue.sumOf { it.size }
        val attempted = HashSet<Long>()
        var bytesDone = 0L
        var done = 0
        var retry = false
        while (true) {
        for (rec0 in queue) {
            if (isStopped) break
            attempted += rec0.localId
            val local = c.db.local().byId(rec0.localId)
            if (local == null) { // deleted from the phone meanwhile
                dao.upsert(rec0.copy(status = UploadRecord.FAILED, error = UploadRecord.GONE, attempts = rec0.attempts + 1))
                continue
            }
            var rec = rec0.copy(status = UploadRecord.UPLOADING, updatedAt = System.currentTimeMillis())
            dao.upsert(rec)
            c.backup.setProgress(BackupRepository.Progress(true, local.name, done, total, bytesDone, totalBytes))
            runCatching { setForeground(info("${done + 1} of ${total}: ${local.name}", done, total)) }
            try {
                // The size noted when the item was queued can be old: the camera may still have been writing the file.
                val uri = android.net.Uri.parse(local.uri)
                val size = fileSize(uri) ?: local.size
                rec = if (size == rec0.size) rec else rec.copy(size = size, chunkSession = null, nextChunk = 1)
                dao.upsert(rec)
                val id = c.uploadEngine.upload(rec, applicationContext.contentResolver.byteSource(uri), local.mime, local.modifiedSec) { sent, _ ->
                    c.backup.setProgress(BackupRepository.Progress(true, local.name, done, total, bytesDone + sent, totalBytes))
                }
                if ((fileSize(uri) ?: size) != size) throw IOException("The file changed while it was uploading")
                rec = rec.copy(status = UploadRecord.DONE, remoteFileId = id, error = null, chunkSession = null, nextChunk = 1, updatedAt = System.currentTimeMillis())
                dao.upsert(rec)
                done++
                bytesDone += size
                id?.let { runCatching { c.api.reindex(it) } } // only speeds up showing it in Memories
            } catch (e: CancellationException) {
                throw e // stopped by Android: the record keeps its place and the next run goes on from there
            } catch (e: HttpException) {
                Log.w(TAG, "upload ${local.name} failed", e)
                val now = dao.byId(rec.localId) ?: rec
                if (e.code == 507) {
                    dao.upsert(now.copy(status = UploadRecord.QUEUED, error = "Nextcloud storage is full"))
                    c.backup.setProgress(BackupRepository.Progress(false, null, done, total, bytesDone, totalBytes, "Nextcloud storage is full"))
                    notifyError("Backup stopped: your Nextcloud storage is full.")
                    return Result.failure()
                }
                val refused = e.code in 400..499 && e.code != 408 && e.code != 423 && e.code != 429
                val next = UploadRetry.afterError(rec, now, e.message, refused)
                dao.upsert(next)
                if (next.status == UploadRecord.QUEUED) retry = true
            } catch (e: FileNotFoundException) {
                dao.upsert(rec.copy(status = UploadRecord.FAILED, error = UploadRecord.GONE, attempts = rec.attempts + 1))
            } catch (e: IOException) {
                Log.w(TAG, "upload ${local.name} interrupted", e)
                dao.upsert(UploadRetry.afterError(rec, dao.byId(rec.localId) ?: rec, e.message, refused = false))
                retry = true
                break // network trouble: let WorkManager back off
            } catch (e: Exception) { // e.g. no permission for this file: must not stop the ones behind it
                Log.w(TAG, "upload ${local.name} failed", e)
                dao.upsert(rec.copy(status = UploadRecord.FAILED, error = e.message ?: e.javaClass.simpleName))
            }
        }
            if (isStopped || retry) break
            queue = dao.pending().filter { it.localId !in attempted }
            if (queue.isEmpty()) {
                // Linking takes a while on a big library. Items queued meanwhile do not start a new job
                // (this one still counts as running), so look once more before finishing.
                c.settings.setLastAutoUpload(System.currentTimeMillis())
                c.media.relink()
                queue = dao.pending().filter { it.localId !in attempted }
            }
            if (queue.isEmpty()) break
            total += queue.size
            totalBytes += queue.sumOf { it.size }
        }
        c.backup.setProgress(BackupRepository.Progress(false, null, done, total, bytesDone, totalBytes))
        if (retry) {
            c.settings.setLastAutoUpload(System.currentTimeMillis())
            c.media.relink()
        }
        return if (retry) Result.retry() else Result.success()
    }

    /** The file's size right now, or null if the provider does not say. */
    private fun fileSize(uri: android.net.Uri): Long? =
        applicationContext.contentResolver.openAssetFileDescriptor(uri, "r")?.use { it.length }?.takeIf { it >= 0 }

    private fun notifyError(text: String) {
        ensureChannel(applicationContext)
        val n = NotificationCompat.Builder(applicationContext, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_upload).setContentTitle("Nextcloud backup").setContentText(text)
            .setContentIntent(openAppIntent(applicationContext)).setAutoCancel(true).build()
        runCatching { applicationContext.getSystemService(NotificationManager::class.java).notify(NOTIF_ID + 1, n) }
    }

    companion object {
        const val NAME = "uploads"
        private const val NOTIF_ID = 4101
        private const val TAG = "UploadWorker"
    }
}

/** Daily sync: compare the phone with the server and upload what is missing. */
class SyncWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {
    override suspend fun doWork(): Result {
        val c = (applicationContext as GalleryApp).container
        val plan = c.backup.compare() ?: return Result.retry()
        if (plan.missing.isNotEmpty()) c.backup.uploadMissing(plan)
        else c.settings.setLastSync(System.currentTimeMillis(), "${plan.present.size} on server · nothing missing")
        return Result.success()
    }

    companion object { const val NAME = "daily_sync" }
}

/** What happens to an upload after an error. Pure logic, unit tested. */
object UploadRetry {
    const val MAX_ATTEMPTS = 20

    /**
     * [started] is the record as this attempt began, [now] as it is stored: the engine saves the chunks
     * already sent there, and they must survive so that a large video goes on instead of starting over.
     * [refused] means the server said no (4xx), which trying again cannot change, unless it was about
     * an unfinished chunked upload that expired on the server: that one starts afresh.
     */
    fun afterError(started: UploadRecord, now: UploadRecord, message: String?, refused: Boolean): UploadRecord {
        val progressed = now.nextChunk > (if (now.chunkSession == started.chunkSession) started.nextChunk else 1)
        val attempts = if (progressed && !refused) 1 else started.attempts + 1
        val staleSession = refused && now.chunkSession != null
        val giveUp = (refused && !staleSession) || attempts >= MAX_ATTEMPTS
        return now.copy(
            status = if (giveUp) UploadRecord.FAILED else UploadRecord.QUEUED,
            error = message,
            attempts = attempts,
            chunkSession = if (staleSession) null else now.chunkSession,
            nextChunk = if (staleSession) 1 else now.nextChunk,
        )
    }
}

/**
 * Fires when MediaStore gets new photos (even if the app is closed), queues them for
 * auto-upload, then re-arms itself (content-URI triggers are one-shot).
 */
class NewMediaTriggerWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {
    override suspend fun doWork(): Result {
        val c = (applicationContext as GalleryApp).container
        var tries = 0
        do { // again if more photos arrived during the scan: the trigger is not armed at that time
            val before = generation()
            runCatching { c.backup.catchUp() }.onFailure {
                if (it is CancellationException) throw it
                Log.w("NewMediaTrigger", "failed", it)
            }
        } while (before != generation() && ++tries < 5)
        // Appended, not replaced: replacing would cancel this run.
        if (c.settings.backupNow().autoUpload) schedule(applicationContext, ExistingWorkPolicy.APPEND_OR_REPLACE)
        return Result.success()
    }

    private fun generation(): Long =
        if (Build.VERSION.SDK_INT >= 30) runCatching { MediaStore.getGeneration(applicationContext, MediaStore.VOLUME_EXTERNAL_PRIMARY) }.getOrDefault(0) else 0

    companion object {
        const val NAME = "new_media_trigger"

        fun schedule(context: Context, policy: ExistingWorkPolicy) {
            val c = Constraints.Builder()
                .addContentUriTrigger(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, true)
                .addContentUriTrigger(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, true)
                .setTriggerContentUpdateDelay(java.time.Duration.ofSeconds(5))
                .build()
            val req = OneTimeWorkRequestBuilder<NewMediaTriggerWorker>().setConstraints(c).build()
            WorkManager.getInstance(context).enqueueUniqueWork(NAME, policy, req)
        }
    }
}

/** Safety net for auto-upload: once an hour, queues anything the trigger missed and restarts waiting uploads. */
class CatchUpWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {
    override suspend fun doWork(): Result {
        (applicationContext as GalleryApp).container.backup.catchUp()
        return Result.success()
    }

    companion object {
        const val NAME = "auto_upload_catch_up"

        fun schedule(context: Context) {
            val req = PeriodicWorkRequestBuilder<CatchUpWorker>(1, TimeUnit.HOURS).build()
            WorkManager.getInstance(context).enqueueUniquePeriodicWork(NAME, ExistingPeriodicWorkPolicy.KEEP, req)
        }
    }
}

/** Replays server changes that could not be sent at the time (offline). */
class PendingOpWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {
    override suspend fun doWork(): Result {
        val c = (applicationContext as GalleryApp).container
        val dao = c.db.pendingOps()
        for (op in dao.all()) {
            try {
                c.actions.execute(op.type, NcJson.decodeFromString(OpPayload.serializer(), op.payload))
                dao.delete(op.id)
            } catch (e: HttpException) {
                if (e.code in 400..499 && e.code != 408 && e.code != 429) dao.delete(op.id) // will never succeed
                else { dao.update(op.copy(attempts = op.attempts + 1, lastError = e.message)); return Result.retry() }
            } catch (e: IOException) {
                dao.update(op.copy(attempts = op.attempts + 1, lastError = e.message))
                return Result.retry()
            } catch (e: Exception) {
                Log.w("PendingOpWorker", "dropping ${op.type}", e)
                dao.delete(op.id)
            }
        }
        return Result.success()
    }
}

/** Periodic refresh of the cached Memories timeline. */
class TimelineSyncWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {
    override suspend fun doWork(): Result {
        val c = (applicationContext as GalleryApp).container
        return if (c.media.syncRemote().isSuccess) Result.success() else Result.retry()
    }

    companion object { const val NAME = "timeline_sync" }
}
