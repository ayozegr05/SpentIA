package com.spentia.app.scanbench

import android.graphics.Bitmap
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

object OcrBench {

    suspend fun recognizeLines(bitmap: Bitmap): List<String> =
        withContext(Dispatchers.IO) {
            val recognizer = TextRecognition.getClient(
                TextRecognizerOptions.DEFAULT_OPTIONS
            )
            val result = Tasks.await(
                recognizer.process(InputImage.fromBitmap(bitmap, 0))
            )
            result.textBlocks.flatMap { it.lines }.map { it.text }
        }
}
