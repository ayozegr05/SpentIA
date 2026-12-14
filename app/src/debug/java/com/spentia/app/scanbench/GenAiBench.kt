package com.spentia.app.scanbench

import android.graphics.Bitmap
import com.google.mlkit.genai.common.DownloadStatus
import com.google.mlkit.genai.common.FeatureStatus
import com.google.mlkit.genai.prompt.Generation
import com.google.mlkit.genai.prompt.ImagePart
import com.google.mlkit.genai.prompt.TextPart
import com.google.mlkit.genai.prompt.generateContentRequest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.last
import kotlinx.coroutines.withContext

object GenAiBench {

    suspend fun statusName(): String = withContext(Dispatchers.IO) {
        runCatching {
            when (Generation.getClient().checkStatus()) {
                FeatureStatus.AVAILABLE -> "AVAILABLE"
                FeatureStatus.DOWNLOADABLE -> "DOWNLOADABLE"
                FeatureStatus.DOWNLOADING -> "DOWNLOADING"
                else -> "UNAVAILABLE"
            }
        }.getOrElse { "ERROR: ${it.message}" }
    }

    suspend fun downloadIfNeeded(): String = withContext(Dispatchers.IO) {
        runCatching {
            val model = Generation.getClient()
            if (model.checkStatus() != FeatureStatus.DOWNLOADABLE) {
                return@runCatching "status=${statusName()}"
            }
            when (val last = model.download().last()) {
                is DownloadStatus.DownloadCompleted -> "downloaded"
                is DownloadStatus.DownloadFailed -> "failed:${last.e.message}"
                else -> "in-progress:$last"
            }
        }.getOrElse { "ERROR: ${it.message}" }
    }

    suspend fun describeImage(bitmap: Bitmap, prompt: String): String =
        withContext(Dispatchers.IO) {
            val model = Generation.getClient()
            if (model.checkStatus() != FeatureStatus.AVAILABLE) {
                return@withContext "status != AVAILABLE"
            }
            val response = model.generateContent(
                generateContentRequest(ImagePart(bitmap), TextPart(prompt)) {
                    temperature = 0.1f
                }
            )
            response.candidates.firstOrNull()?.text ?: "(empty response)"
        }
}
