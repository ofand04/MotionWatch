package com.ofand04.motionwatch.upload

import android.content.Context
import androidx.work.Constraints
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.workDataOf

object UploadScheduler {
    fun enqueue(context: Context, recordingId: String) {
        val request = OneTimeWorkRequestBuilder<TelegramUploadWorker>()
            .setInputData(workDataOf(TelegramUploadWorker.KEY_RECORDING_ID to recordingId))
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .addTag("motionwatch-upload")
            .build()
        WorkManager.getInstance(context).enqueueUniqueWork(
            "motionwatch-upload-$recordingId",
            ExistingWorkPolicy.KEEP,
            request
        )
    }
}
