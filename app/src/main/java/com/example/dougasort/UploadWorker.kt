package com.example.dougasort

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.ContentUris
import android.content.Context
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.net.Uri
import android.provider.MediaStore
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest

/**
 * Sends the queued videos one by one. It never deletes anything: the UI offers to move a video to the
 * trash only after the server has confirmed that its copy is identical.
 */
class UploadWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val ctx = applicationContext
        val client = NasClient(BuildConfig.NAS_URL) // fixed at build time
        var done = 0
        var failed = 0
        var lastError = ""
        while (true) {
            val item = NasStore.queue(ctx).firstOrNull() ?: break
            try {
                send(client, item)
                NasStore.markSent(ctx, item)
                NasStore.remove(ctx, item.id)
                done++
            } catch (e: FileNotFoundException) {
                NasStore.remove(ctx, item.id) // deleted or moved since it was queued
                failed++
                lastError = "${item.name}: ファイルがありません"
            } catch (e: SecurityException) {
                NasStore.remove(ctx, item.id)
                failed++
                lastError = "${item.name}: 読み取れません"
            } catch (e: NasException) {
                when (e.status) {
                    // Nothing else can succeed either: keep the queue until the user fixes the cause.
                    401, 403, 404, 405, 503, 507 -> {
                        NasStore.setMessage(ctx, "送信を止めました: ${e.message}")
                        return@withContext Result.failure()
                    }
                    400, 413, 422 -> {
                        NasStore.remove(ctx, item.id)
                        failed++
                        lastError = "${item.name}: ${e.message}"
                    }
                    else -> return@withContext retry(e)
                }
            } catch (e: IOException) {
                return@withContext retry(e)
            } catch (e: IllegalArgumentException) { // malformed server address
                NasStore.setMessage(ctx, "送信先の設定を確認してください")
                return@withContext Result.failure()
            }
        }
        if (done + failed > 0) {
            NasStore.setMessage(
                ctx,
                if (failed == 0) "${done}件を送りました" else "${done}件を送り、${failed}件は失敗しました($lastError)",
            )
        }
        Result.success()
    }

    /** The connection dropped or the server had a passing problem: WorkManager tries again later. */
    private fun retry(e: Exception): Result {
        NasStore.setMessage(applicationContext, "接続できません。自動で再試行します(${e.message})")
        return Result.retry()
    }

    private fun open(uri: Uri): InputStream {
        val ctx = applicationContext
        // Without this, Android strips the recording location from the bytes we read.
        val original =
            if (ContextCompat.checkSelfPermission(ctx, Manifest.permission.ACCESS_MEDIA_LOCATION) ==
                PackageManager.PERMISSION_GRANTED
            ) {
                MediaStore.setRequireOriginal(uri)
            } else {
                uri
            }
        return ctx.contentResolver.openInputStream(original) ?: throw FileNotFoundException(uri.toString())
    }

    private suspend fun send(client: NasClient, item: QueuedUpload) {
        val uri = ContentUris.withAppendedId(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, item.id)
        report(item, "確認中", 0, item.size)

        // Size and hash of exactly the bytes that will be sent.
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(CHUNK)
        var size = 0L
        open(uri).use { input ->
            while (true) {
                currentCoroutineContext().ensureActive()
                val read = input.read(buffer)
                if (read < 0) break
                digest.update(buffer, 0, read)
                size += read
            }
        }
        val sha256 = digest.digest().joinToString("") { "%02x".format(it) }

        val started = client.start(item, size, sha256)
        if (!started.getBoolean("done")) {
            val id = started.getString("id")
            var offset = started.getLong("offset")
            open(uri).use { input ->
                skip(input, offset, buffer)
                while (offset < size) {
                    currentCoroutineContext().ensureActive()
                    val length = fill(input, buffer)
                    if (length == 0) throw IOException("ファイルが途中で変わりました")
                    offset = client.append(id, offset, buffer, length)
                    report(item, "送信中", offset, size)
                }
            }
            val finished = client.finish(id)
            check(finished.getString("sha256") == sha256)
        } else {
            check(started.getString("sha256") == sha256)
        }
    }

    private fun fill(input: InputStream, buffer: ByteArray): Int {
        var length = 0
        while (length < buffer.size) {
            val read = input.read(buffer, length, buffer.size - length)
            if (read < 0) break
            length += read
        }
        return length
    }

    private fun skip(input: InputStream, count: Long, buffer: ByteArray) {
        var left = count
        while (left > 0) {
            val read = input.read(buffer, 0, minOf(left, buffer.size.toLong()).toInt())
            if (read < 0) throw IOException("ファイルが途中で変わりました")
            left -= read
        }
    }

    private suspend fun report(item: QueuedUpload, stage: String, sent: Long, total: Long) {
        val left = NasStore.queue(applicationContext).size
        val percent = if (total > 0) (sent * 100 / total).toInt() else 0
        val text = "$stage $percent% ${item.name}(残り${left}件)"
        setProgress(workDataOf(KEY_TEXT to text, KEY_PERCENT to percent))
        // Not allowed when a retry starts while the app is in the background; the upload still runs.
        runCatching { setForeground(foregroundInfo(text, percent)) }
    }

    private fun foregroundInfo(text: String, percent: Int): ForegroundInfo {
        val manager = applicationContext.getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL, "NASへの送信", NotificationManager.IMPORTANCE_LOW),
        )
        val notification = NotificationCompat.Builder(applicationContext, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_sys_upload)
            .setContentTitle("NASへ送信中")
            .setContentText(text)
            .setProgress(100, percent, false)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .build()
        return ForegroundInfo(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
    }

    companion object {
        const val WORK_NAME = "nas-upload"
        const val KEY_TEXT = "text"
        const val KEY_PERCENT = "percent"
        private const val CHANNEL = "nas-upload"
        private const val NOTIFICATION_ID = 41
        private const val CHUNK = 4 * 1024 * 1024 // the server accepts up to 8MB

        fun start(ctx: Context) {
            val request = OneTimeWorkRequestBuilder<UploadWorker>()
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .build()
            WorkManager.getInstance(ctx)
                .enqueueUniqueWork(WORK_NAME, ExistingWorkPolicy.APPEND_OR_REPLACE, request)
        }

        fun cancel(ctx: Context) {
            NasStore.clearQueue(ctx)
            WorkManager.getInstance(ctx).cancelUniqueWork(WORK_NAME)
        }
    }
}
