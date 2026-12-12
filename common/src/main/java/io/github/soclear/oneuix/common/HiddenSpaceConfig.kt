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
    /**
     * Whole app-drawer folders moved to Hidden Space. The folder itself (id, title, contents, rank)
     * stays in One UI Home's database untouched; the launcher only stops displaying it in the drawer
     * and shows it in Hidden Space instead. [HiddenFolder.title] and [HiddenFolder.members] are a
     * snapshot for the settings screen and for drawing the folder before the drawer has loaded.
     */
    val hiddenFolders: List<HiddenFolder> = emptyList(),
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
        /** JSON-encoded `List<HiddenFolder>`. */
        const val EXTRA_FOLDERS = "folders"

        /** Upper bound for a sane list; protects both processes from oversized broadcasts. */
        const val MAX_HIDDEN_APPS = 2000
        const val MAX_HIDDEN_FOLDERS = 200
        const val MAX_FOLDER_MEMBERS = 500
        const val MAX_FOLDER_TITLE = 200
    }
}

/**
 * An app-drawer folder hidden as a whole.
 *
 * [id] is One UI Home's folder item id (stable while the folder exists). [members] are encoded
 * [HiddenAppKey]s in the folder's rank order.
 */
@Serializable
data class HiddenFolder(
    val id: Int,
    val title: String = "",
    val members: List<String> = emptyList(),
) {
    fun sanitized(): HiddenFolder = copy(
        title = title.take(HiddenSpaceConfig.MAX_FOLDER_TITLE),
        members = members.asSequence().filter { HiddenAppKey.decode(it) != null }.distinct()
            .take(HiddenSpaceConfig.MAX_FOLDER_MEMBERS).toList(),
    )

    companion object {
        /** Drops invalid and duplicate folders and caps the list; keeps the first entry of an id. */
        fun sanitize(folders: List<HiddenFolder>): List<HiddenFolder> =
            folders.asSequence().filter { it.id > 0 }.distinctBy { it.id }
                .take(HiddenSpaceConfig.MAX_HIDDEN_FOLDERS).map { it.sanitized() }.toList()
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
