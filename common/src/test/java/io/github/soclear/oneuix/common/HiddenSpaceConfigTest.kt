package io.github.soclear.oneuix.common

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

class HiddenSpaceConfigTest {
    @Test fun keyRoundTripsWithProfileSerial() {
        val key = HiddenAppKey(10L, "com.example", "com.example.MainActivity")
        assertEquals("10|com.example/com.example.MainActivity", key.encode())
        assertEquals(key, HiddenAppKey.decode(key.encode()))
    }

    @Test fun sameActivityInAnotherProfileIsADifferentKey() {
        val personal = HiddenAppKey(0L, "com.example", "com.example.Main")
        val work = HiddenAppKey(10L, "com.example", "com.example.Main")
        assertFalse(personal == work)
    }

    @Test fun shortClassNamesExpand() {
        assertEquals(HiddenAppKey(0L, "com.example", "com.example.Main"), HiddenAppKey.decode("0|com.example/.Main"))
    }

    @Test fun malformedKeysAreRejected() {
        listOf("", "com.example/.Main", "x|com.example/.Main", "0|com.example", "0|/cls", "0|pkg/").forEach {
            assertNull(it, HiddenAppKey.decode(it))
        }
    }

    @Test fun oldPreferenceFilesGetDefaults() {
        val decoded = IgnoreUnknownKeysJson.decodeFromString(Preference.serializer(), """{"other":{}}""")
        assertEquals(HiddenSpaceConfig(), decoded.other.hiddenSpace)
        assertFalse(decoded.other.hiddenSpace.enabled)
    }

    @Test fun disablingKeepsTheSelection() {
        val c = HiddenSpaceConfig(enabled = true, hiddenApps = setOf("0|a/a.B"))
        assertEquals(setOf("0|a/a.B"), c.copy(enabled = false).hiddenApps)
    }
}
