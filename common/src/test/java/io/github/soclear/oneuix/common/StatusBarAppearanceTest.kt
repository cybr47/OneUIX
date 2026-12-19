package io.github.soclear.oneuix.common

import io.github.soclear.oneuix.common.StatusBarAppearance.LockscreenPart
import org.junit.Assert.*
import org.junit.Test

class StatusBarAppearanceTest {
    @Test fun batteryOptionsPersistIndependently() {
        for (mask in 0 until 16) {
            fun enabled(bit: Int) = mask and (1 shl bit) != 0
            val status = Preference.SystemUI.StatusBar(
                hideBatteryIcon = enabled(0), addBatteryLevelText = enabled(1),
                hideBatteryLevelTextPercentageSign = enabled(2),
                hideBatteryLevelTextChargingIcon = enabled(3)
            )
            val value = Preference(systemUI = Preference.SystemUI(statusBar = status))
            val json = IgnoreUnknownKeysJson.encodeToString(Preference.serializer(), value)
            assertEquals(status, IgnoreUnknownKeysJson.decodeFromString<Preference>(json).systemUI.statusBar)
        }
    }

    @Test fun batteryTextChargingAndPercentageCombinationMatrix() {
        val cases = listOf(
            Triple(false, false, false) to "96%",
            Triple(false, false, true) to "96%",
            Triple(false, true, false) to "96",
            Triple(false, true, true) to "96",
            Triple(true, false, false) to "96%\u26A1\uFE0E",
            Triple(true, false, true) to "96%",
            Triple(true, true, false) to "96\u26A1\uFE0E",
            Triple(true, true, true) to "96",
        )
        cases.forEach { (flags, text) ->
            assertEquals(text, StatusBarAppearance.batteryLabel(96, flags.first, flags.second, flags.third))
        }
    }

    @Test fun invalidBatteryLevelsCannotCreateOversizedLabels() {
        assertEquals("0%", StatusBarAppearance.batteryLabel(Int.MIN_VALUE, false, false, false))
        assertEquals("100%", StatusBarAppearance.batteryLabel(Int.MAX_VALUE, false, false, false))
    }

    @Test fun lockscreenNotificationAndBatteryViewsAreRecognisedByIdOrClass() {
        val part = StatusBarAppearance::lockscreenPart
        assertEquals(LockscreenPart.NOTIFICATION_ICONS, part("notification_icon_area", "android.widget.FrameLayout"))
        assertEquals(LockscreenPart.NOTIFICATION_ICONS, part(null, "com.android.systemui.statusbar.phone.NotificationIconContainer"))
        assertEquals(LockscreenPart.BATTERY, part("battery", "androidx.compose.ui.platform.ComposeView"))
        assertEquals(LockscreenPart.BATTERY, part(null, "com.android.systemui.battery.view.SamsungBatteryComposeView"))
        assertEquals(LockscreenPart.BATTERY, part(null, "com.android.systemui.battery.BatteryMeterView"))
        // Containers that hold several parts are searched, never hidden as a whole.
        assertNull(part("system_icons", "android.widget.LinearLayout"))
        assertNull(part("left_clock_container", "android.widget.LinearLayout"))
        assertNull(part(null, "android.view.View"))
        // Carrier / operator name and the connectivity icon container.
        assertEquals(LockscreenPart.CARRIER, part("operator_name", "android.widget.TextView"))
        assertEquals(LockscreenPart.CARRIER, part(null, "com.android.keyguard.CarrierText"))
        assertEquals(LockscreenPart.CONNECTIVITY_ICONS, part("statusIcons", "com.android.systemui.statusbar.phone.StatusIconContainer"))
    }

    @Test
    fun connectivitySlotsAreSeparatedFromOtherIndicators() {
        listOf("wifi", "mobile", "mobile2", "stacked_mobile", "bluetooth", "airplane", "vpn", "VoLTE", "data_saver")
            .forEach { assertTrue(it, StatusBarAppearance.isConnectivitySlot(it)) }
        listOf("alarm_clock", "zen", "volume", "location", "nfc_on", "headset", "rotate")
            .forEach { assertFalse(it, StatusBarAppearance.isConnectivitySlot(it)) }
    }
}
