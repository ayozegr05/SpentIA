package com.spentia.app.ui.dashboard

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.ExifInterface
import android.net.Uri
import android.util.Base64
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.core.content.FileProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File


internal fun shareCsv(
    context: android.content.Context,
    scope: CoroutineScope,
    csv: String,
    monthLabel: String
) {
    scope.launch(Dispatchers.IO) {
        val dir = File(context.cacheDir, "exports").apply { mkdirs() }
        val fileName = "spentia_${monthLabel.lowercase().replace(" ", "_")}.csv"
        val file = File(dir, fileName).apply { writeText(csv) }
        val uri = FileProvider.getUriForFile(
            context,
            "${context.packageName}.fileprovider",
            file
        )
        withContext(Dispatchers.Main) {
            val intent = android.content.Intent(android.content.Intent.ACTION_SEND).apply {
                type = "text/csv"
                putExtra(android.content.Intent.EXTRA_STREAM, uri)
                putExtra(android.content.Intent.EXTRA_SUBJECT, "Gastos SpentIA — $monthLabel")
                addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            context.startActivity(
                android.content.Intent.createChooser(intent, "Exportar CSV")
            )
        }
    }
}


internal fun createTicketImageUri(context: android.content.Context): Uri {
    val dir = File(context.cacheDir, "tickets").apply { mkdirs() }
    val file = File(dir, "ticket_${System.currentTimeMillis()}.jpg")
    return FileProvider.getUriForFile(
        context, "${context.packageName}.fileprovider", file
    )
}


/**
 * Decodes a content:// bitmap honouring EXIF orientation. Camera photos
 * are often stored rotated; decoding without EXIF hands ML Kit a
 * sideways image where line/block ordering no longer follows the
 * printed layout (footer legends surfaced before the merchant name).
 */
internal fun decodeOrientedBitmap(context: android.content.Context, uri: Uri): Bitmap? {
    val bitmap = context.contentResolver.openInputStream(uri)?.use {
        BitmapFactory.decodeStream(it)
    } ?: return null
    val degrees = context.contentResolver.openInputStream(uri)?.use {
        runCatching { exifDegrees(ExifInterface(it)) }.getOrDefault(0)
    } ?: 0
    return rotateBitmap(bitmap, degrees)
}

internal fun exifDegrees(exif: ExifInterface): Int =
    when (
        exif.getAttributeInt(
            ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL
        )
    ) {
        ExifInterface.ORIENTATION_ROTATE_90 -> 90
        ExifInterface.ORIENTATION_ROTATE_180 -> 180
        ExifInterface.ORIENTATION_ROTATE_270 -> 270
        else -> 0
    }

internal fun rotateBitmap(bitmap: Bitmap, degrees: Int): Bitmap =
    if (degrees == 0) bitmap
    else Bitmap.createBitmap(
        bitmap, 0, 0, bitmap.width, bitmap.height,
        Matrix().apply { postRotate(degrees.toFloat()) }, true
    )


/** Decodifica la imagen, la reduce a máx. 2560px y la pasa a JPEG+Base64. */
internal fun encodeTicketImage(context: android.content.Context, uri: Uri): String? {
    val bitmap = decodeOrientedBitmap(context, uri) ?: return null

    // Small-in-frame receipts need the extra resolution: at 1280px a
    // hand-held ticket's name line dropped below OCR reliability while
    // the JPEG-85 roundtrip flipped marginal fields (masked totals).
    val maxDim = 2560
    val biggest = maxOf(bitmap.width, bitmap.height)
    val scaled = if (biggest > maxDim) {
        val ratio = maxDim.toFloat() / biggest
        Bitmap.createScaledBitmap(
            bitmap,
            (bitmap.width * ratio).toInt(),
            (bitmap.height * ratio).toInt(),
            true
        )
    } else bitmap

    val out = ByteArrayOutputStream()
    scaled.compress(Bitmap.CompressFormat.JPEG, 95, out)
    return Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
}
