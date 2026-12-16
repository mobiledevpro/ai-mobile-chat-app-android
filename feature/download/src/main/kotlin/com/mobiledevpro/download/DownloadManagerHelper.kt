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
package com.mobiledevpro.download

import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.workDataOf
import com.mobiledevpro.download.domain.model.LlmModel
import com.mobiledevpro.download.worker.DownloadWorker
import com.mobiledevpro.filestore.FileStoreManager
import com.mobiledevpro.filestore.FileType
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import java.util.concurrent.TimeUnit

/**
 * Helper class to configure Worker
 *
 * Created on Jun 13, 2026.
 *
 */

object DownloadManagerHelper {

    /**
     * Model used by the chat
     */
    val activeModel = LlmModel.GEMMA_4_E2B

    const val WORKER_TAG = "LLM_DOWNLOAD_TASK"

    private const val UNIQUE_WORK_NAME_PREFIX = "llm_model_download_"
    private const val BACKOFF_DELAY_SEC = 30L

    private val constraints = Constraints.Builder()
        .setRequiredNetworkType(NetworkType.CONNECTED)
        // Force Wi-Fi connection to safeguard data plans
        // .setRequiredNetworkType(NetworkType.UNMETERED)
        .setRequiresStorageNotLow(true)
        .build()

    fun startDownloading(workManager: WorkManager, model: LlmModel = activeModel) {
        val request = OneTimeWorkRequestBuilder<DownloadWorker>()
            .setConstraints(constraints)
            .setInputData(workDataOf(DownloadWorker.KEY_MODEL to model.name))
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, BACKOFF_DELAY_SEC, TimeUnit.SECONDS)
            .addTag(WORKER_TAG)
            .build()

        workManager.enqueueUniqueWork(
            uniqueWorkName = uniqueWorkName(model),
            existingWorkPolicy = ExistingWorkPolicy.KEEP,
            request = request
        )
    }

    /**
     * Download state of the [model].
     * Observed by the unique work name, so it survives app restarts (unlike a request id).
     */
    fun observeDownload(workManager: WorkManager, model: LlmModel = activeModel): Flow<WorkInfo?> =
        workManager.getWorkInfosForUniqueWorkFlow(uniqueWorkName(model))
            .map { it.firstOrNull() }

    /**
     * True only for a complete file. An interrupted download is kept in a separate *.part file.
     */
    suspend fun isDownloaded(
        fileStoreManager: FileStoreManager,
        model: LlmModel = activeModel
    ): Boolean =
        fileStoreManager.getFile(model.localFileName, FileType.TEMP_AI_MODEL)
            ?.let { it.length() == model.sizeBytes } == true

    private fun uniqueWorkName(model: LlmModel) = UNIQUE_WORK_NAME_PREFIX + model.name
}
