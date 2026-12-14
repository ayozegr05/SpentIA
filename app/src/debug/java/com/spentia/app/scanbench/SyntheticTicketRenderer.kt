package com.spentia.app.scanbench

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface

object SyntheticTicketRenderer {

    fun render(ocrText: String, width: Int = 900): Bitmap {
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.BLACK
            textSize = 34f
            typeface = Typeface.MONOSPACE
        }
        val lines = ocrText.lines().map { it.trimEnd() }
        val lineHeight = 52
        val top = 40
        val height = top * 2 + lines.size * lineHeight
        val bmp = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        c.drawColor(Color.WHITE)
        lines.forEachIndexed { i, line ->
            c.drawText(line, 30f, (top + (i + 1) * lineHeight).toFloat(), paint)
        }
        return bmp
    }
}
