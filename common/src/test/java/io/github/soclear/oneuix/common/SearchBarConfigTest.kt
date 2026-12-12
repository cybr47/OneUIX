package io.github.soclear.oneuix.common

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SearchBarConfigTest {
    @Test
    fun parsesHex() {
        assertEquals(0x112233, SearchBarColor.parseHex("#112233"))
        assertEquals(0xAABBCC, SearchBarColor.parseHex("aabbcc"))
        assertEquals(0xFF0000, SearchBarColor.parseHex("#f00"))
        assertEquals(0xFFFFFF, SearchBarColor.parseHex("  #FFFFFF "))
    }

    @Test
    fun rejectsInvalidHex() {
        for (bad in listOf("", "#", "#12", "#1234", "#12345", "#1234567", "#GG0000", "12 34 56", "#-12345")) {
            assertNull(bad, SearchBarColor.parseHex(bad))
        }
    }

    @Test
    fun foregroundFollowsLuminance() {
        assertTrue(SearchBarColor.prefersDarkForeground(0xFFFFFF))
        assertTrue(SearchBarColor.prefersDarkForeground(0xFFEB3B)) // yellow
        assertFalse(SearchBarColor.prefersDarkForeground(0x000000))
        assertFalse(SearchBarColor.prefersDarkForeground(0x1A237E)) // indigo
    }

    @Test
    fun alphaCompositesOverWhatIsBehind() {
        assertEquals(0xFFFFFF, SearchBarColor.over(0xFFFFFF, 1f, 0x000000))
        assertEquals(0x000000, SearchBarColor.over(0xFFFFFF, 0f, 0x000000))
        assertEquals(0x808080, SearchBarColor.over(0xFFFFFF, 0.5f, 0x000000))
        assertEquals(0xFF000000.toInt() or 0x123456, SearchBarColor(0x123456, 1f).argb)
        assertEquals(0x123456, SearchBarColor(0x123456, 0f).argb)
    }

    @Test
    fun migratesLegacyGreyAndTransparency() {
        val c = SearchBarConfig.fromLegacy(colorLevel = 1f, transparency = 0.25f)
        assertEquals(0xFFFFFF, c.google.rgb)
        assertEquals(0.75f, c.google.alpha, 1e-6f)
        assertEquals(c.google, c.finder)
        assertTrue(c.blurEnabled)
    }

    @Test
    fun sanitizesOutOfRangeValues() {
        val c = SearchBarConfig(
            google = SearchBarColor(rgb = 0x7F123456, alpha = 3f),
            finder = SearchBarColor(alpha = Float.NaN),
            blurRadiusDp = -4f,
        ).sanitized()
        assertEquals(0x123456, c.google.rgb)
        assertEquals(1f, c.google.alpha, 0f)
        assertEquals(0.6f, c.finder.alpha, 0f)
        assertEquals(0f, c.blurRadiusDp, 0f)
        assertEquals(SearchBarConfig.DEFAULT_BLUR_DP, SearchBarConfig(blurRadiusDp = Float.POSITIVE_INFINITY).sanitized().blurRadiusDp, 0f)
    }

    @Test
    fun preferenceUsesSavedStyleOrMigratesLegacy() {
        val legacy = Preference.Other(searchBarColorLevel = 0f, searchBarBackgroundTransparency = 1f)
        assertEquals(0x000000, legacy.searchBarStyle.google.rgb)
        assertEquals(0f, legacy.searchBarStyle.google.alpha, 0f)
        val saved = legacy.copy(searchBar = SearchBarConfig(blurEnabled = false))
        assertFalse(saved.searchBarStyle.blurEnabled)
    }

    @Test
    fun newOptionsDefaultToTheCurrentLook() {
        val c = SearchBarConfig()
        assertFalse(c.googleRim)
        assertTrue(c.finderRim)
        assertEquals(1f, c.googleContentScale)
        assertFalse(c.belowHotseat)
    }

    @Test
    fun contentScaleIsClampedToWholePercents() {
        assertEquals(1f, SearchBarConfig(googleContentScale = 0.5f).sanitized().googleContentScale)
        assertEquals(1.5f, SearchBarConfig(googleContentScale = 9f).sanitized().googleContentScale)
        assertEquals(1.23f, SearchBarConfig(googleContentScale = 1.2345f).sanitized().googleContentScale)
        assertEquals(1f, SearchBarConfig(googleContentScale = Float.NaN).sanitized().googleContentScale)
    }
}
