package com.spentia.app.tickets

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Base64
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import com.google.mlkit.vision.text.Text
import com.spentia.app.data.local.entity.CategoryEntity
import com.spentia.app.data.repository.GeminiRepository
import com.spentia.app.data.repository.GeminiRepository.TicketAnalysis
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.suspendCancellableCoroutine
import java.time.LocalDate
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Extraction seam for the ticket scanner (S1+S2). Two implementations:
 * - [LocalTicketExtractor]: on-device ML Kit OCR + the deterministic
 *   [TicketParser]. Always available, works offline, needs no API key
 *   and sends nothing off the device.
 * - [CloudTicketExtractor]: the existing Gemini route, reached only
 *   through explicit user consent.
 *
 * The view model picks the route; the review dialog only ever sees a
 * [TicketExtraction] with per-field provenance.
 */

/**
 * Local-first extractor. [ocr] is injected so the Android-bound ML Kit
 * call can be faked in unit tests; production binds it via [mlKit].
 */
class LocalTicketExtractor(
    private val ocr: suspend (Bitmap) -> List<String>,
    private val today: () -> LocalDate = { LocalDate.now() }
) {
    suspend fun extract(
        imageBase64: String,
        mimeType: String,
        categories: List<String>
    ): Result<TicketExtraction> = try {
        val bitmap = decodeBitmap(imageBase64)
            ?: throw IllegalArgumentException("No se pudo decodificar la imagen")
        val lines = ocr(bitmap)
        // Empty OCR output is an explicit result, not an exception:
        // every field stays UNKNOWN so the user fills them in review.
        val ticket = TicketDocument.parse(lines.joinToString("\n"), categories, today())
        Result.success(TicketExtraction(TicketRoute.LOCAL_OCR, ticket))
    } catch (ce: CancellationException) {
        throw ce
    } catch (t: Throwable) {
        Result.failure(t)
    }

    private fun decodeBitmap(imageBase64: String): Bitmap? = try {
        val bytes = Base64.decode(imageBase64, Base64.DEFAULT)
        if (bytes.isEmpty()) null
        else BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
    } catch (e: IllegalArgumentException) {
        null
    }

    companion object {
        /** Production binding: ML Kit on-device text recognition. */
        fun mlKit(): LocalTicketExtractor {
            val recognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
            return LocalTicketExtractor(ocr = { bitmap ->
                val text = suspendCancellableCoroutine<Text> { cont ->
                    recognizer.process(InputImage.fromBitmap(bitmap, 0))
                        .addOnSuccessListener { cont.resume(it) }
                        .addOnFailureListener { cont.resumeWithException(it) }
                }
                text.textBlocks.flatMap { it.lines }.map { it.text }
            })
        }
    }
}

/**
 * Cloud route: wraps [GeminiRepository.analyzeTicket] and maps its flat
 * result to the shared [ParsedTicket] model. Non-null fields are marked
 * directly extracted ([FieldStatus.VALUE]) — the model gives no
 * per-field confidence, so provenance honesty is carried by the route
 * badge itself. Invoked ONLY when [ticketScanConsent] is granted.
 */
class CloudTicketExtractor(private val gemini: GeminiRepository) {
    suspend fun extract(
        imageBase64: String,
        mimeType: String,
        categories: List<CategoryEntity>
    ): Result<TicketExtraction> =
        gemini.analyzeTicket(imageBase64, mimeType, categories).map { a ->
            TicketExtraction(TicketRoute.CLOUD_GEMINI, a.toParsedTicket(), a.modelUsed)
        }
}

/**
 * Flat cloud result → shared model. [TicketAnalysis.total] (decimal
 * units) becomes cents for display only — the confirm dialog still
 * re-parses the user-edited text through MoneyParser before anything
 * is persisted (MON-01).
 */
fun TicketAnalysis.toParsedTicket(): ParsedTicket = ParsedTicket(
    merchant = merchant?.let { TicketField.of(it) } ?: TicketField.unknown(),
    totalCents = total?.toExactCents()?.let { TicketField.of(it) }
        ?: TicketField.unknown(),
    currency = currency?.let { TicketField.of(it) } ?: TicketField.unknown(),
    date = date?.let { TicketField.of(it) } ?: TicketField.unknown(),
    time = time?.let { TicketField.of(it) } ?: TicketField.unknown(),
    category = category?.let { TicketField.of(it) } ?: TicketField.unknown(),
    payMethod = payMethod?.let { TicketField.of(it) } ?: TicketField.unknown(),
    direction = direction?.let { TicketField.of(it) } ?: TicketField.unknown(),
    installment = installment?.let { TicketField.of(it) } ?: TicketField.unknown()
)

/**
 * Decimal units → exact cents. Values that are not whole cents
 * (12.345), non-finite, negative or implausibly large are rejected —
 * silently rounding would corrupt a financial amount (MON-01).
 */
private fun Double.toExactCents(): Long? {
    if (!isFinite() || this < 0 || this > MAX_TICKET_TOTAL) return null
    val cents = this * 100
    val rounded = Math.round(cents)
    return if (kotlin.math.abs(cents - rounded) <= 1e-4) rounded else null
}

private const val MAX_TICKET_TOTAL = 1_000_000.0
