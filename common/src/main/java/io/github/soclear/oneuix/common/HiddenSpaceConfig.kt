package io.github.soclear.oneuix.common

import kotlinx.serialization.Serializable

/**
 * One UI Home "Hidden Space" settings.
 *
 * Hidden apps are a launcher-only organisation: nothing here touches the package manager or
 * One UI Home's own hidden-apps list. Each entry identifies one launcher activity of one profile
 * (see [HiddenAppKey]), so a work-profile copy of an app is independent of the personal one.
 *
 * [revision] orders the two writers of this list: the OneUIX settings and the launcher's own
 * long-press menu. Whichever change is newer wins when the two copies are reconciled.
 * Turning [enabled] off keeps [hiddenApps], so turning it back on restores the same Hidden Space.
 */
@Serializable
data class HiddenSpaceConfig(
    val enabled: Boolean = false,
    val hiddenApps: Set<String> = emptySet(),
    val hideAppDrawerScrollbar: Boolean = false,
    val revision: Long = 0L,
) {
    val hiddenKeys: Set<HiddenAppKey>
        get() = hiddenApps.mapNotNullTo(LinkedHashSet()) { HiddenAppKey.decode(it) }

    companion object {
        /** Settings -> launcher: package-targeted, signature-protected; the launcher re-reads the remote file. */
        val changedAction = BuildConfig.MODULE_APPLICATION_ID + ".HIDDEN_SPACE_CHANGED"
        val changePermission = BuildConfig.MODULE_APPLICATION_ID + ".permission.HIDDEN_SPACE_REFRESH"

        /** Launcher -> settings: sent with the launcher's shared identity, verified by the receiver. */
        val launcherChangedAction = BuildConfig.MODULE_APPLICATION_ID + ".HIDDEN_SPACE_LAUNCHER_CHANGED"
        const val EXTRA_APPS = "apps"
        const val EXTRA_REVISION = "revision"
        const val EXTRA_ENABLED = "enabled"

        /** Upper bound for a sane list; protects both processes from oversized broadcasts. */
        const val MAX_HIDDEN_APPS = 2000
    }
}

/**
 * A launcher activity of a profile: `<user serial>|<package>/<class>`.
 *
 * The user serial number (UserManager.getSerialNumberForUser) is used rather than the user id
 * because it is stable for the lifetime of a profile and never reused by a later profile.
 */
data class HiddenAppKey(val userSerial: Long, val packageName: String, val className: String) {
    fun encode(): String = "$userSerial|$packageName/$className"

    companion object {
        fun decode(value: String): HiddenAppKey? {
            val bar = value.indexOf('|')
            if (bar <= 0) return null
            val serial = value.substring(0, bar).toLongOrNull() ?: return null
            val component = value.substring(bar + 1)
            val slash = component.indexOf('/')
            if (slash <= 0 || slash == component.length - 1) return null
            val pkg = component.substring(0, slash)
            var cls = component.substring(slash + 1)
            // Accept the short ComponentName form ("pkg/.Activity").
            if (cls.startsWith(".")) cls = pkg + cls
            return HiddenAppKey(serial, pkg, cls)
        }
    }
}
