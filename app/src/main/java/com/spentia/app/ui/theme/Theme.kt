package com.spentia.app.ui.theme

import android.os.Build
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext

private val LightColors = lightColorScheme(
    primary = Color(0xFF005AC1),
    secondary = Color(0xFF535E78),
    tertiary = Color(0xFF006874)
)

private val DarkColors = darkColorScheme(
    primary = Color(0xFFAAC7FF),
    secondary = Color(0xFFBBC6DB),
    tertiary = Color(0xFF4FD8EB)
)

/** Colores semánticos: verde = entra dinero, rojo = sale dinero. */
val IncomeGreen = Color(0xFF66BB6A)
val ExpenseRed = Color(0xFFEF5350)
val InsightYellow = Color(0xFFFFD54F)

@Composable
fun SpentIATheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    // Material You: colores del wallpaper en Android 12+
    dynamicColor: Boolean = true,
    content: @Composable () -> Unit
) {
    val colorScheme = when {
        dynamicColor && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S -> {
            val context = LocalContext.current
            if (darkTheme) dynamicDarkColorScheme(context)
            else dynamicLightColorScheme(context)
        }
        darkTheme -> DarkColors
        else -> LightColors
    }
    MaterialTheme(
        colorScheme = colorScheme,
        content = content
    )
}
