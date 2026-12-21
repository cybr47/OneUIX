package io.github.soclear.oneuix.common

import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayInputStream

class FodConfigTest {
    @Test fun hideToggleDefaultsOffAndCanBeEnabled() {
        assertEquals(FodConfig(), FodConfig(false))
        assertEquals(FodConfig(true), FodConfig(hideIcon = true))
    }

    @Test fun preferenceReadsIgnoreLegacyCustomIconFields() {
        val oldFod = """{"hideIcon":true,"iconSlot":1,"iconDigest":"legacy","iconFormat":"PNG","sizePercent":125}"""
        val decoded = FodPreferences.read("""{"systemUI":{"fod":$oldFod}}""".byteInputStream())
        assertEquals(FodConfig(true), decoded)
    }

    @Test fun iconAndHintsAreIndependent() {
        val iconOnly = FodConfig(hideIcon = true, hideHints = false)
        assertTrue(iconOnly.hideIcon)
        assertFalse(iconOnly.hintsHidden)
        val hintsOnly = FodConfig(hideIcon = false, hideHints = true)
        assertFalse(hintsOnly.hideIcon)
        assertTrue(hintsOnly.hintsHidden)
        assertTrue(hintsOnly.active)
        assertFalse(FodConfig().active)
    }

    @Test fun settingsWithoutHintSwitchKeepHidingHintsWithTheIcon() {
        val old = FodPreferences.read("""{"systemUI":{"fod":{"hideIcon":true}}}""".byteInputStream())
        assertTrue(old.hintsHidden)
        assertFalse(FodPreferences.read("""{"systemUI":{"fod":{"hideIcon":false}}}""".byteInputStream()).hintsHidden)
        val split = FodPreferences.read("""{"systemUI":{"fod":{"hideIcon":true,"hideHints":false}}}""".byteInputStream())
        assertEquals(FodConfig(hideIcon = true, hideHints = false), split)
    }

    @Test fun boundedPreferenceReadRejectsOversizedInput() {
        val bytes = ByteArray(32) { 3 }
        assertArrayEquals(bytes, FodConfig.readBounded(ByteArrayInputStream(bytes), bytes.size))
        assertThrows(IllegalArgumentException::class.java) {
            FodConfig.readBounded(ByteArrayInputStream(bytes), bytes.size - 1)
        }
    }
}
