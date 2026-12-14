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

    @Test fun hiddenFoldersAreSanitized() {
        val good = HiddenFolder(7, "Games", listOf("0|a.b/a.b.Main", "bad", "0|a.b/a.b.Main", "0|c.d/.X"))
        val out = HiddenFolder.sanitize(listOf(good, HiddenFolder(7, "dup"), HiddenFolder(0, "no id"), HiddenFolder(-3)))
        assertEquals(1, out.size)
        assertEquals("Games", out[0].title)
        assertEquals(listOf("0|a.b/a.b.Main", "0|c.d/.X"), out[0].members)
    }

    @Test fun hiddenFolderLimitsApply() {
        val many = (1..HiddenSpaceConfig.MAX_HIDDEN_FOLDERS + 5).map { HiddenFolder(it, "x".repeat(1000)) }
        val out = HiddenFolder.sanitize(many)
        assertEquals(HiddenSpaceConfig.MAX_HIDDEN_FOLDERS, out.size)
        assertEquals(HiddenSpaceConfig.MAX_FOLDER_TITLE, out[0].title.length)
    }

    @Test fun configWithoutFoldersStillParses() {
        val c = IgnoreUnknownKeysJson.decodeFromString(HiddenSpaceConfig.serializer(), """{"enabled":true,"hiddenApps":["0|a.b/a.b.C"],"revision":3}""")
        assertEquals(emptyList<HiddenFolder>(), c.hiddenFolders)
        val round = IgnoreUnknownKeysJson.decodeFromString(
            HiddenSpaceConfig.serializer(),
            IgnoreUnknownKeysJson.encodeToString(HiddenSpaceConfig.serializer(), c.copy(hiddenFolders = listOf(HiddenFolder(4, "F", listOf("0|a.b/a.b.C"))))),
        )
        assertEquals(4, round.hiddenFolders.single().id)
    }
}
