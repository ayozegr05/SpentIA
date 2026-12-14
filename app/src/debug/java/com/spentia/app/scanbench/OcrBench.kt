package com.spentia.app.scanbench

import android.graphics.Bitmap
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.TextRecognizer
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Reusable ML Kit OCR client for the bench. The recognizer is created once
 * and closed by the owner (ScanBenchActivity closes it in onDestroy) so the
 * first call measures init/provisioning and later calls measure steady
 * OCR-only latency.
 */
class OcrBench : AutoCloseable {

    private val recognizer: TextRecognizer =
        TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)

    suspend fun recognizeLines(bitmap: Bitmap): List<String> =
        withContext(Dispatchers.IO) {
            val result = Tasks.await(
                recognizer.process(InputImage.fromBitmap(bitmap, 0))
            )
            result.textBlocks.flatMap { it.lines }.map { it.text }
        }

    override fun close() {
        recognizer.close()
    }
}
