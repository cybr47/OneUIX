package io.github.soclear.oneuix.common

/** Presentation only: never changes the battery state reported by Android. */
object StatusBarAppearance {
    fun batteryLabel(level: Int, charging: Boolean, hidePercent: Boolean, hideCharging: Boolean): String =
        buildString {
            append(level.coerceIn(0, 100))
            if (!hidePercent) append('%')
            if (charging && !hideCharging) append("\u26A1\uFE0E")
        }

    /** Lock screen status bar parts that are located by view id or class name. */
    enum class LockscreenPart { CARRIER, NOTIFICATION_ICONS, CONNECTIVITY_ICONS, BATTERY }

    /**
     * Classify a view of the lock screen status bar from its resource entry name and class.
     * Matching is by name fragment, not exact class, because Samsung wraps or replaces these views
     * (for example the Compose battery). Containers that merely hold them return null.
     */
    fun lockscreenPart(idName: String?, className: String): LockscreenPart? {
        val id = idName.orEmpty().lowercase()
        val type = className.substringAfterLast('.').lowercase()
        fun has(vararg keys: String) = keys.any { id.contains(it) || type.contains(it) }
        return when {
            has("carrier", "operator") -> LockscreenPart.CARRIER
            has("notification_icon", "notificationicon") -> LockscreenPart.NOTIFICATION_ICONS
            has("battery") -> LockscreenPart.BATTERY
            has("statusicon", "status_icon") -> LockscreenPart.CONNECTIVITY_ICONS
            else -> null
        }
    }

    private val connectivityTokens = listOf(
        "bluetooth", "wifi", "wlan", "mobile", "cellular", "signal", "airplane",
        "ethernet", "hotspot", "tethering", "vpn", "volte", "vonr", "vowifi",
        "hd_voice", "voice_over_lte", "5g", "4g", "3g", "lte", "roaming",
        "no_sim", "sim_card", "data_saver"
    )

    /**
     * Whether a status bar icon slot belongs to connectivity (radios, networks, VPN). Other
     * indicators in the same container, such as alarm or Do Not Disturb, return false.
     */
    fun isConnectivitySlot(slot: String): Boolean {
        val normalized = slot.lowercase()
        return connectivityTokens.any { normalized.contains(it) }
    }
}
