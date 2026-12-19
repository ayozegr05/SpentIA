package com.spentia.app.scanbench

import com.spentia.app.tickets.ParsedTicket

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

/**
 * Gemini Nano (AICore) route for the bench. Every outcome is explicit:
 * UNAVAILABLE / ERROR / INVALID_RESPONSE are reported and never counted
 * as extractions. Availability, provisioning and inference are separate
 * states — only `extractTicket` performs on-device inference.
 */
object GenAiBench {

    sealed interface Outcome {
        data class Parsed(val ticket: ParsedTicket, val raw: String) : Outcome
        data class Unavailable(val status: String) : Outcome
        data class Error(val message: String) : Outcome
        data class Invalid(val raw: String, val reason: String) : Outcome
    }

    val TICKET_PROMPT =
        "Read this receipt image and reply ONLY with a JSON object with " +
            "these keys: merchant (string|null), total (number, the amount " +
            "due, in the receipt currency|null), currency " +
            "(ISO code like EUR|USD|GBP|null), date (YYYY-MM-DD|null), " +
            "time (HH:MM|null), category (string|null), payMethod " +
            "(string|null), direction (INCOME|EXPENSE|null), " +
            "installment (boolean|null). Use null when the receipt does " +
            "not show the field. No markdown, no commentary."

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

    /**
     * On-device inference on the given bitmap. Returns the normalized
     * ParsedTicket or an explicit non-scored outcome. Never throws.
     */
    suspend fun extractTicket(bitmap: Bitmap): Outcome = withContext(Dispatchers.IO) {
        val model = try {
            Generation.getClient()
        } catch (e: Exception) {
            return@withContext Outcome.Error(e.message ?: "getClient failed")
        }
        val status = try {
            model.checkStatus()
        } catch (e: Exception) {
            return@withContext Outcome.Error("checkStatus: ${e.message}")
        }
        if (status != FeatureStatus.AVAILABLE) {
            return@withContext Outcome.Unavailable(
                when (status) {
                    FeatureStatus.DOWNLOADABLE -> "DOWNLOADABLE"
                    FeatureStatus.DOWNLOADING -> "DOWNLOADING"
                    else -> "UNAVAILABLE"
                }
            )
        }
        val raw = try {
            model.generateContent(
                generateContentRequest(ImagePart(bitmap), TextPart(TICKET_PROMPT)) {
                    temperature = 0.1f
                }
            ).candidates.firstOrNull()?.text ?: ""
        } catch (e: Exception) {
            return@withContext Outcome.Error(e.message ?: "generateContent failed")
        }
        when (val mapped = NanoTicketMapper.toParsedTicket(raw)) {
            is NanoTicketMapper.Result.Parsed ->
                Outcome.Parsed(mapped.ticket, mapped.raw)
            is NanoTicketMapper.Result.Invalid ->
                Outcome.Invalid(mapped.raw.take(200), mapped.reason)
        }
    }
}
