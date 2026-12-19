package io.github.soclear.oneuix.common

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SearchBarColorsTest {
    @Test
    fun opaqueBlackAndWhite() {
        assertEquals(0xFF000000.toInt(), SearchBarColors(0f, 0f).fill)
        assertEquals(0xFFFFFFFF.toInt(), SearchBarColors(1f, 0f).fill)
    }

    @Test
    fun transparencySetsAlpha() {
        val colors = SearchBarColors(0.5f, 0.5f)
        assertEquals(128, colors.gray)
        assertEquals(128, colors.alpha)
        assertEquals(0x80808080.toInt(), colors.fill)
    }

    @Test
    fun outOfRangeValuesAreClamped() {
        val colors = SearchBarColors(7f, -3f)
        assertEquals(255, colors.gray)
        assertEquals(255, colors.alpha)
        assertEquals(0, SearchBarColors(-1f, 2f).alpha)
    }

    @Test
    fun invalidNumbersFallBackToDefault() {
        val colors = SearchBarColors(Float.NaN, Float.NaN)
        assertEquals(0xFF000000.toInt(), colors.fill)
        assertEquals(255, SearchBarColors(Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY).gray)
    }

    @Test
    fun outlineAndIconContrast() {
        assertTrue(SearchBarColors(0f, 1f).fullyTransparent)
        assertFalse(SearchBarColors(0f, 0.5f).fullyTransparent)
        assertTrue(SearchBarColors(0.9f, 0.1f).light)
        assertFalse(SearchBarColors(0.9f, 0.9f).light)
        assertFalse(SearchBarColors(0.2f, 0f).light)
    }
}
