package com.bigsend.app.ui.theme

import android.os.Build
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext

/**
 * Colour constants (0xAARRGGBB) used on Android 11 and older (Android 12+ uses the wallpaper colours).
 * Kept as plain Longs so a JVM unit test can check the WCAG contrast of every text/background pair.
 */
object BigSendColors {
    // Light
    const val LIGHT_BACKGROUND = 0xFFFBFCFEL
    const val LIGHT_ON_BACKGROUND = 0xFF1A1C1EL
    const val LIGHT_SURFACE = 0xFFFBFCFEL
    const val LIGHT_ON_SURFACE = 0xFF1A1C1EL
    const val LIGHT_SURFACE_VARIANT = 0xFFE1E2ECL
    const val LIGHT_ON_SURFACE_VARIANT = 0xFF44474FL
    const val LIGHT_PRIMARY = 0xFF0B57D0L
    const val LIGHT_ON_PRIMARY = 0xFFFFFFFFL
    const val LIGHT_ERROR = 0xFFB3261EL
    const val LIGHT_ON_ERROR = 0xFFFFFFFFL

    // Dark
    const val DARK_BACKGROUND = 0xFF111318L
    const val DARK_ON_BACKGROUND = 0xFFE3E2E6L
    const val DARK_SURFACE = 0xFF111318L
    const val DARK_ON_SURFACE = 0xFFE3E2E6L
    const val DARK_SURFACE_VARIANT = 0xFF33353AL
    const val DARK_ON_SURFACE_VARIANT = 0xFFC4C6D0L
    const val DARK_PRIMARY = 0xFFA8C7FAL
    const val DARK_ON_PRIMARY = 0xFF062E6FL
    const val DARK_ERROR = 0xFFF2B8B5L
    const val DARK_ON_ERROR = 0xFF601410L

    /** (foreground, background, name) pairs that carry text. Checked by AccessibilityContrastTest. */
    val textPairs: List<Triple<Long, Long, String>> = listOf(
        Triple(LIGHT_ON_BACKGROUND, LIGHT_BACKGROUND, "light body on background"),
        Triple(LIGHT_ON_SURFACE, LIGHT_SURFACE, "light body on surface"),
        Triple(LIGHT_ON_SURFACE, LIGHT_SURFACE_VARIANT, "light body on card"),
        Triple(LIGHT_ON_SURFACE_VARIANT, LIGHT_SURFACE, "light secondary on surface"),
        Triple(LIGHT_ON_SURFACE_VARIANT, LIGHT_SURFACE_VARIANT, "light secondary on card"),
        Triple(LIGHT_PRIMARY, LIGHT_SURFACE, "light link/primary text on surface"),
        Triple(LIGHT_PRIMARY, LIGHT_SURFACE_VARIANT, "light primary text on card"),
        Triple(LIGHT_ON_PRIMARY, LIGHT_PRIMARY, "light button text"),
        Triple(LIGHT_ERROR, LIGHT_SURFACE, "light error text on surface"),
        Triple(LIGHT_ERROR, LIGHT_SURFACE_VARIANT, "light error text on card"),
        Triple(DARK_ON_BACKGROUND, DARK_BACKGROUND, "dark body on background"),
        Triple(DARK_ON_SURFACE, DARK_SURFACE, "dark body on surface"),
        Triple(DARK_ON_SURFACE, DARK_SURFACE_VARIANT, "dark body on card"),
        Triple(DARK_ON_SURFACE_VARIANT, DARK_SURFACE, "dark secondary on surface"),
        Triple(DARK_ON_SURFACE_VARIANT, DARK_SURFACE_VARIANT, "dark secondary on card"),
        Triple(DARK_PRIMARY, DARK_SURFACE, "dark link/primary text on surface"),
        Triple(DARK_PRIMARY, DARK_SURFACE_VARIANT, "dark primary text on card"),
        Triple(DARK_ON_PRIMARY, DARK_PRIMARY, "dark button text"),
        Triple(DARK_ERROR, DARK_SURFACE, "dark error text on surface"),
        Triple(DARK_ERROR, DARK_SURFACE_VARIANT, "dark error text on card"),
    )
}

private fun c(v: Long) = Color(v)

private val LightScheme = lightColorScheme(
    background = c(BigSendColors.LIGHT_BACKGROUND), onBackground = c(BigSendColors.LIGHT_ON_BACKGROUND),
    surface = c(BigSendColors.LIGHT_SURFACE), onSurface = c(BigSendColors.LIGHT_ON_SURFACE),
    surfaceVariant = c(BigSendColors.LIGHT_SURFACE_VARIANT), onSurfaceVariant = c(BigSendColors.LIGHT_ON_SURFACE_VARIANT),
    surfaceContainerHighest = c(BigSendColors.LIGHT_SURFACE_VARIANT),
    primary = c(BigSendColors.LIGHT_PRIMARY), onPrimary = c(BigSendColors.LIGHT_ON_PRIMARY),
    error = c(BigSendColors.LIGHT_ERROR), onError = c(BigSendColors.LIGHT_ON_ERROR),
)

private val DarkScheme = darkColorScheme(
    background = c(BigSendColors.DARK_BACKGROUND), onBackground = c(BigSendColors.DARK_ON_BACKGROUND),
    surface = c(BigSendColors.DARK_SURFACE), onSurface = c(BigSendColors.DARK_ON_SURFACE),
    surfaceVariant = c(BigSendColors.DARK_SURFACE_VARIANT), onSurfaceVariant = c(BigSendColors.DARK_ON_SURFACE_VARIANT),
    surfaceContainerHighest = c(BigSendColors.DARK_SURFACE_VARIANT),
    primary = c(BigSendColors.DARK_PRIMARY), onPrimary = c(BigSendColors.DARK_ON_PRIMARY),
    error = c(BigSendColors.DARK_ERROR), onError = c(BigSendColors.DARK_ON_ERROR),
)

@Composable
fun BigSendTheme(content: @Composable () -> Unit) {
    val dark = isSystemInDarkTheme()
    val scheme = if (Build.VERSION.SDK_INT >= 31) {
        val ctx = LocalContext.current
        if (dark) dynamicDarkColorScheme(ctx) else dynamicLightColorScheme(ctx)
    } else if (dark) DarkScheme else LightScheme
    MaterialTheme(colorScheme = scheme, content = content)
}
