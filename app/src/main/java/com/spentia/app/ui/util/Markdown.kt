package com.spentia.app.ui.util

import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle

/**
 * Renders the only markup the assistant actually emits: `**bold**` and
 * `*italic*`. Double markers are matched first so single-asterisk
 * parsing never eats a bold pair. Unpaired markers are left literally
 * in the text rather than silently dropped.
 */
fun chatMarkdown(text: String): AnnotatedString = buildAnnotatedString {
    val pattern = Regex("\\*\\*(.+?)\\*\\*|\\*([^*]+?)\\*")
    var last = 0
    for (match in pattern.findAll(text)) {
        append(text.substring(last, match.range.first))
        val bold = match.groupValues[1]
        if (bold.isNotEmpty()) {
            withStyle(SpanStyle(fontWeight = FontWeight.Bold)) {
                append(bold)
            }
        } else {
            withStyle(SpanStyle(fontStyle = FontStyle.Italic)) {
                append(match.groupValues[2])
            }
        }
        last = match.range.last + 1
    }
    append(text.substring(last))
}
