/*
 * Copyright 2025 | Dmitri Chernysh | https://github.com/dmitriy-chernysh
 *
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 *
 */
package com.mobiledevpro.download.worker

import android.content.Context
import android.content.pm.ServiceInfo
import android.util.Log
import androidx.core.app.NotificationChannelCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.work.CoroutineWorker
import androidx.work.ForegroundInfo
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.mobiledevpro.download.BuildConfig
import com.mobiledevpro.download.R
import com.mobiledevpro.download.domain.model.LlmModel
import com.mobiledevpro.filestore.FileStoreManager
import com.mobiledevpro.filestore.FileType
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.util.concurrent.TimeUnit

/**
 * Background worker to download LLM to local file storage
 *
 * Model files are big (up to a few GB), so the worker:
 * - runs as a foreground service, otherwise the system stops it after ~10 min,
 * - writes to a *.part file and resumes it with an HTTP Range request after a retry,
 * - verifies the file size before renaming it to the final name.
 *
 * Created on Jun 13, 2026.
 *
 */
class DownloadWorker(
    appContext: Context,
    workerParams: WorkerParameters,
    private val fileStoreManager: FileStoreManager
) : CoroutineWorker(appContext, workerParams) {

    private val client = OkHttpClient.Builder()
        .readTimeout(READ_TIMEOUT_SEC, TimeUnit.SECONDS)
        .build()

    override suspend fun doWork(): Result {
        val modelName = inputData.getString(KEY_MODEL)
        val model = LlmModel.entries.find { it.name == modelName }
            ?: return failure("Unknown LLM model: $modelName")

        fileStoreManager.getFile(model.localFileName, FileType.TEMP_AI_MODEL)
            ?.takeIf { it.length() == model.sizeBytes }
            ?.let { return success(it) }

        // Removes a broken file left by previous app versions
        val targetFile = fileStoreManager.createFile(
            model.localFileName,
            extension = "",
            FileType.TEMP_AI_MODEL
        )
        val partFile = File(targetFile.path + PART_FILE_SUFFIX)

        return try {
            withContext(Dispatchers.IO) {
                setForegroundSafely(model, progress = 0)
                download(model, partFile)

                if (partFile.length() != model.sizeBytes) {
                    partFile.delete()
                    throw DownloadException(
                        "Downloaded file is corrupted: ${partFile.length()} of ${model.sizeBytes} bytes",
                        isRetryable = true
                    )
                }

                if (!partFile.renameTo(targetFile))
                    throw DownloadException("Unable to save ${targetFile.name}", isRetryable = false)
            }
            success(targetFile)
        } catch (e: DownloadException) {
            if (e.isRetryable) retryOrFail(e) else failure(e.message)
        } catch (e: IOException) {
            // Network failure. The *.part file is kept, so the next attempt resumes it.
            retryOrFail(e)
        }
    }

    private suspend fun download(model: LlmModel, partFile: File) {
        var downloadedBytes = if (partFile.exists()) partFile.length() else 0L

        if (downloadedBytes > model.sizeBytes) {
            partFile.delete()
            downloadedBytes = 0
        }

        if (downloadedBytes == model.sizeBytes) return

        val freeSpace = partFile.parentFile?.usableSpace ?: 0L
        if (freeSpace < model.sizeBytes - downloadedBytes)
            throw DownloadException(
                "Not enough storage space. ${model.displayName} needs ${model.sizeBytes.toMegabytes()} MB",
                isRetryable = false
            )

        val request = Request.Builder()
            .url(model.downloadUrl)
            .apply {
                // An invalid token fails even for public repos, so don't send an empty one
                if (BuildConfig.HUGGING_FACE_TOKEN.isNotBlank())
                    addHeader("Authorization", "Bearer ${BuildConfig.HUGGING_FACE_TOKEN}")

                if (downloadedBytes > 0)
                    addHeader("Range", "bytes=$downloadedBytes-")
            }
            .build()

        client.newCall(request).execute().use { response ->
            when {
                response.code == HttpURLConnection.HTTP_PARTIAL -> Unit

                // Server ignored the Range header and sends the whole file
                response.isSuccessful -> downloadedBytes = 0

                response.code == HTTP_RANGE_NOT_SATISFIABLE -> {
                    partFile.delete()
                    throw DownloadException("Unable to resume the download", isRetryable = true)
                }

                else -> throw DownloadException(
                    "Unexpected network error code: ${response.code}",
                    isRetryable = response.code == HTTP_TOO_MANY_REQUESTS || response.code >= 500
                )
            }

            Log.d(
                this@DownloadWorker.javaClass.name,
                "download: ${model.remoteFileName} from byte $downloadedBytes"
            )

            response.body.byteStream().use { inputStream ->
                FileOutputStream(partFile, downloadedBytes > 0).use { outputStream ->
                    val data = ByteArray(BUFFER_SIZE)
                    var bytesRead: Int
                    var lastProgressUpdate = -1

                    while (inputStream.read(data).also { bytesRead = it } != -1) {
                        // Check if worker was cancelled by the system
                        if (isStopped) {
                            throw DownloadException("Download stopped", isRetryable = true)
                        }

                        outputStream.write(data, 0, bytesRead)
                        downloadedBytes += bytesRead

                        val currentProgress = ((downloadedBytes * 100) / model.sizeBytes).toInt()
                        // Throttle work updates to minimize system IPC message cycles
                        if (currentProgress > lastProgressUpdate) {
                            lastProgressUpdate = currentProgress
                            setProgress(workDataOf(KEY_PROGRESS to currentProgress))
                            setForegroundSafely(model, currentProgress)
                        }
                    }
                    outputStream.flush()
                }
            }
        }
    }

    /**
     * Android 12+ doesn't allow to start a foreground service from background,
     * e.g. when a retry starts while the app isn't visible. The download still goes on,
     * and if the system stops it, the next attempt resumes the file.
     */
    private suspend fun setForegroundSafely(model: LlmModel, progress: Int) {
        try {
            setForeground(createForegroundInfo(model, progress))
        } catch (e: IllegalStateException) {
            Log.w(this.javaClass.name, "setForeground: ${e.localizedMessage}")
        }
    }

    private fun createForegroundInfo(model: LlmModel, progress: Int): ForegroundInfo {
        val notificationManager = NotificationManagerCompat.from(applicationContext)

        notificationManager.createNotificationChannel(
            NotificationChannelCompat.Builder(
                NOTIFICATION_CHANNEL_ID,
                NotificationManagerCompat.IMPORTANCE_LOW
            )
                .setName(applicationContext.getString(R.string.download_notification_channel))
                .build()
        )

        val notification = NotificationCompat.Builder(applicationContext, NOTIFICATION_CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle(
                applicationContext.getString(R.string.download_notification_title, model.displayName)
            )
            .setProgress(100, progress, false)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .build()

        return ForegroundInfo(
            NOTIFICATION_ID,
            notification,
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
        )
    }

    private fun retryOrFail(e: Exception): Result {
        Log.e(this.javaClass.name, "doWork: attempt $runAttemptCount: ${e.localizedMessage}")

        return if (runAttemptCount < MAX_ATTEMPTS)
            Result.retry()
        else
            failure(e.localizedMessage)
    }

    // Return 100% progress and the file path on success
    private fun success(file: File): Result =
        Result.success(
            workDataOf(
                KEY_PROGRESS to 100,
                KEY_FILE_PATH to file.absolutePath
            )
        )

    private fun failure(message: String?): Result =
        Result.failure(
            workDataOf(
                KEY_ERROR to (message ?: "Network IO failure"),
                KEY_PROGRESS to 0
            )
        )

    private fun Long.toMegabytes(): Long = this / (1024 * 1024)

    private class DownloadException(
        message: String,
        val isRetryable: Boolean
    ) : IOException(message)

    companion object {
        const val KEY_MODEL = "MODEL"
        const val KEY_PROGRESS = "PROGRESS"
        const val KEY_ERROR = "ERROR_MESSAGE"
        const val KEY_FILE_PATH = "FILE_PATH"
        private const val BUFFER_SIZE = 8192 // 8 KB byte buffer
        private const val READ_TIMEOUT_SEC = 60L
        private const val MAX_ATTEMPTS = 5
        private const val PART_FILE_SUFFIX = ".part"
        private const val HTTP_RANGE_NOT_SATISFIABLE = 416
        private const val HTTP_TOO_MANY_REQUESTS = 429
        private const val NOTIFICATION_CHANNEL_ID = "llm_download"
        private const val NOTIFICATION_ID = 1001
    }
}
