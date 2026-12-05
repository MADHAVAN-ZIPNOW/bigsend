package com.bigsend.app.ui

import com.bigsend.app.ui.theme.BigSendColors
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.pow

/** WCAG 2.x contrast ratio on the real colour constants in Theme.kt (text needs at least 4.5:1). */
class AccessibilityContrastTest {
    private fun channel(v: Int): Double {
        val c = v / 255.0
        return if (c <= 0.03928) c / 12.92 else ((c + 0.055) / 1.055).pow(2.4)
    }

    private fun luminance(argb: Long): Double {
        val r = ((argb shr 16) and 0xFF).toInt(); val g = ((argb shr 8) and 0xFF).toInt(); val b = (argb and 0xFF).toInt()
        return 0.2126 * channel(r) + 0.7152 * channel(g) + 0.0722 * channel(b)
    }

    private fun ratio(fg: Long, bg: Long): Double {
        val a = luminance(fg); val b = luminance(bg)
        return (maxOf(a, b) + 0.05) / (minOf(a, b) + 0.05)
    }

    @Test fun formulaSanity() {
        assertEquals(21.0, ratio(0xFF000000L, 0xFFFFFFFFL), 0.01)
        assertEquals(1.0, ratio(0xFF777777L, 0xFF777777L), 0.001)
    }

    @Test fun everyTextColourPairHasAtLeast4_5to1() {
        val failures = BigSendColors.textPairs.filter { (fg, bg, _) -> ratio(fg, bg) < 4.5 }
            .map { (fg, bg, name) -> "$name: %.2f".format(ratio(fg, bg)) }
        assertTrue("Low contrast pairs: $failures", failures.isEmpty())
        assertTrue(BigSendColors.textPairs.size >= 20)
    }
}
