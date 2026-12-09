package com.spentia.app.ui.dashboard

import android.graphics.Bitmap
import android.graphics.BitmapFactory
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


/** Decodifica la imagen, la reduce a máx. 1280px y la pasa a JPEG+Base64. */
internal fun encodeTicketImage(context: android.content.Context, uri: Uri): String? {
    val bitmap = context.contentResolver.openInputStream(uri)?.use {
        BitmapFactory.decodeStream(it)
    } ?: return null

    val maxDim = 1280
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
    scaled.compress(Bitmap.CompressFormat.JPEG, 85, out)
    return Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
}
