package io.github.soclear.oneuix.hook.launcher.hiddenspace

import android.app.BroadcastOptions
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PermissionInfo
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.UserHandle
import android.os.UserManager
import io.github.libxposed.api.XposedModule
import io.github.soclear.oneuix.common.BuildConfig
import io.github.soclear.oneuix.common.HiddenAppKey
import io.github.soclear.oneuix.common.HiddenSpaceConfig
import io.github.soclear.oneuix.common.HiddenFolder
import io.github.soclear.oneuix.common.IgnoreUnknownKeysJson
import io.github.soclear.oneuix.common.Preference
import io.github.soclear.oneuix.hook.fod.FodRefreshSecurity
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.decodeFromStream
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors

/**
 * The launcher-side copy of the Hidden Space settings.
 *
 * Two writers exist: the OneUIX settings (remote preference file, read-only in this process) and
 * the launcher's own "Hide app" / "Unhide app" options. The launcher keeps its own mirror in
 * device-protected storage so the list is known before the first unlock, and the copy with the
 * higher [HiddenSpaceConfig.revision] wins in both directions.
 *
 * All mutation happens on the main thread; [hidden] and [config] are published as immutable
 * snapshots so other threads (package-source calls from coroutines) can read them lock-free.
 */
internal object HiddenSpaceStore {
    private const val MIRROR_FILE = "oneuix_hidden_space.json"

    val main = Handler(Looper.getMainLooper())
    private val io = Executors.newSingleThreadExecutor { r -> Thread(r, "OneUIX-HiddenSpace").apply { isDaemon = true } }

    lateinit var app: Context
        private set
    private lateinit var module: XposedModule

    @Volatile
    var config: HiddenSpaceConfig = HiddenSpaceConfig()
        private set

    /** Resolved [config].hiddenApps for profiles that exist right now. */
    @Volatile
    var hidden: Set<AppKey> = emptySet()
        private set

    /**
     * Set once the Hidden Space surface (gesture + panel) hooks are installed. Apps are only ever
     * removed from the drawer while this is true, so an app can never be missing from both.
     */
    @Volatile
    var surfaceReady = false

    val filtering: Boolean get() = surfaceReady && config.enabled

    /** Keys that are hidden *and* should be filtered out of the drawer now. */
    val activeHidden: Set<AppKey> get() = if (filtering) hidden else emptySet()

    /** Called on the main thread with the previously filtered set. */
    private val listeners = CopyOnWriteArrayList<(previouslyFiltered: Set<AppKey>) -> Unit>()

    fun addListener(listener: (Set<AppKey>) -> Unit) {
        listeners += listener
    }

    fun init(context: Context, xposedModule: XposedModule, remote: HiddenSpaceConfig?) {
        app = context.applicationContext ?: context
        module = xposedModule
        val local = readMirror()
        val chosen = when {
            remote == null -> local
            local == null -> remote
            local.revision > remote.revision -> local
            else -> remote
        } ?: HiddenSpaceConfig()
        config = chosen
        hidden = resolve(chosen)
        if (remote == null || chosen.revision != remote.revision || chosen != remote) {
            // The settings app is behind (or never saw a launcher-side change): tell it.
            if (local != null && chosen === local) main.postDelayed({ publishToSettings() }, 5_000)
        }
        if (local == null || local != chosen) writeMirror(chosen)
        registerSettingsReceiver()
        registerProfileReceiver()
    }

    // ---- launcher-side changes ------------------------------------------------------------

    fun hide(key: AppKey) = mutate { it + encode(key) }

    fun unhide(key: AppKey) = mutate { set -> set - encode(key) - set.filter { HiddenAppKey.decode(it)?.let(::resolveKey) == key }.toSet() }

    fun prunePackage(packageName: String, user: UserHandle) {
        val uid = AppKey.userIdOf(user)
        val gone = hidden.filter { it.packageName == packageName && it.userId == uid }
        if (gone.isEmpty()) return
        val encoded = gone.map(::encode).toSet()
        mutate { it - encoded }
    }

    private fun mutate(transform: (Set<String>) -> Set<String>) = mutateConfig { old ->
        old.copy(hiddenApps = transform(old.hiddenApps).take(HiddenSpaceConfig.MAX_HIDDEN_APPS).toSet())
    }

    private fun mutateConfig(transform: (HiddenSpaceConfig) -> HiddenSpaceConfig) {
        val old = config
        val changed = transform(old)
        val sanitized = changed.copy(hiddenFolders = HiddenFolder.sanitize(changed.hiddenFolders))
        if (sanitized.copy(revision = old.revision) == old) return
        apply(sanitized.copy(revision = nextRevision(old.revision)))
        publishToSettings()
    }

    // ---- folders --------------------------------------------------------------------------

    /** Ids of drawer folders that are hidden and should be filtered out of the drawer now. */
    val activeHiddenFolders: Set<Int>
        get() = if (filtering) config.hiddenFolders.mapTo(HashSet()) { it.id } else emptySet()

    fun hideFolder(folder: HiddenFolder) = mutateConfig { c ->
        c.copy(hiddenFolders = c.hiddenFolders.filter { it.id != folder.id } + folder)
    }

    fun unhideFolder(id: Int) = mutateConfig { c -> c.copy(hiddenFolders = c.hiddenFolders.filter { it.id != id }) }

    /**
     * Keeps the snapshot (title, members) of a hidden folder in step with the launcher's live
     * folder. Order of the list (the order folders were hidden) is preserved.
     */
    fun refreshFolder(folder: HiddenFolder) {
        val current = config.hiddenFolders.firstOrNull { it.id == folder.id } ?: return
        val next = folder.sanitized()
        if (current == next) return
        mutateConfig { c -> c.copy(hiddenFolders = c.hiddenFolders.map { if (it.id == next.id) next else it }) }
    }

    private fun nextRevision(old: Long) = maxOf(old + 1, System.currentTimeMillis())

    /** Applies a configuration on the main thread and notifies listeners. */
    private fun apply(next: HiddenSpaceConfig) {
        val previouslyFiltered = activeHidden
        config = next
        hidden = resolve(next)
        writeMirror(next)
        listeners.forEach { l -> runCatching { l(previouslyFiltered) }.onFailure { HiddenSpace.log("listener", it) } }
    }

    fun refreshProfiles() {
        val previouslyFiltered = activeHidden
        hidden = resolve(config)
        if (previouslyFiltered != activeHidden) {
            listeners.forEach { l -> runCatching { l(previouslyFiltered) } }
        }
    }

    // ---- keys -----------------------------------------------------------------------------

    private val userManager by lazy { app.getSystemService(UserManager::class.java) }

    fun encode(key: AppKey): String {
        val serial = runCatching { userManager.getSerialNumberForUser(key.user) }.getOrDefault(-1L)
        return HiddenAppKey(serial, key.component.packageName, key.component.className).encode()
    }

    fun decode(value: String): AppKey? = HiddenAppKey.decode(value)?.let(::resolveKey)

    private fun resolveKey(k: HiddenAppKey): AppKey? {
        val user = runCatching { userManager.getUserForSerialNumber(k.userSerial) }.getOrNull() ?: return null
        return AppKey(android.content.ComponentName(k.packageName, k.className), AppKey.userIdOf(user))
    }

    private fun resolve(c: HiddenSpaceConfig): Set<AppKey> =
        c.hiddenApps.mapNotNullTo(HashSet()) { s -> HiddenAppKey.decode(s)?.let(::resolveKey) }

    // ---- persistence ----------------------------------------------------------------------

    private fun mirrorFile(): File = File(app.createDeviceProtectedStorageContext().filesDir, MIRROR_FILE)

    @OptIn(ExperimentalSerializationApi::class)
    private fun readMirror(): HiddenSpaceConfig? = runCatching {
        val f = mirrorFile()
        if (!f.isFile || f.length() == 0L) return null
        f.inputStream().use { IgnoreUnknownKeysJson.decodeFromStream<HiddenSpaceConfig>(it) }
    }.getOrNull()

    private fun writeMirror(c: HiddenSpaceConfig) {
        io.execute {
            runCatching {
                val f = mirrorFile()
                f.parentFile?.mkdirs()
                val tmp = File(f.parentFile, "$MIRROR_FILE.tmp")
                tmp.writeText(IgnoreUnknownKeysJson.encodeToString(HiddenSpaceConfig.serializer(), c))
                if (!tmp.renameTo(f)) {
                    f.writeText(tmp.readText()); tmp.delete()
                }
            }.onFailure { HiddenSpace.log("Cannot save the Hidden Space mirror", it) }
        }
    }

    // ---- sync with the settings app -------------------------------------------------------

    /** Launcher -> settings. The receiver verifies this package's identity (shared by Android). */
    private fun publishToSettings() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) return
        runCatching {
            val c = config
            val intent = Intent(HiddenSpaceConfig.launcherChangedAction)
                .setPackage(BuildConfig.MODULE_APPLICATION_ID)
                .addFlags(Intent.FLAG_INCLUDE_STOPPED_PACKAGES or Intent.FLAG_RECEIVER_FOREGROUND)
                .putExtra(HiddenSpaceConfig.EXTRA_APPS, ArrayList(c.hiddenApps))
                .putExtra(HiddenSpaceConfig.EXTRA_REVISION, c.revision)
                .putExtra(HiddenSpaceConfig.EXTRA_ENABLED, c.enabled)
                .putExtra(
                    HiddenSpaceConfig.EXTRA_FOLDERS,
                    IgnoreUnknownKeysJson.encodeToString(ListSerializer(HiddenFolder.serializer()), c.hiddenFolders),
                )
            val options = BroadcastOptions.makeBasic().setShareIdentityEnabled(true).toBundle()
            app.sendBroadcast(intent, null, options)
        }.onFailure { HiddenSpace.log("Cannot notify OneUIX settings", it) }
    }

    /** Settings -> launcher: signature permission + framework-supplied sender identity. */
    private fun registerSettingsReceiver() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) return
        val moduleInfo = module.moduleApplicationInfo
        if (moduleInfo.packageName != BuildConfig.MODULE_APPLICATION_ID) return
        val moduleUid = moduleInfo.uid
        runCatching {
            app.registerReceiver(object : BroadcastReceiver() {
                private var permissionVerified = false
                override fun onReceive(context: Context, intent: Intent) {
                    if (intent.action != HiddenSpaceConfig.changedAction) return
                    if (!FodRefreshSecurity.acceptsSender(moduleUid, sentFromUid, sentFromPackage)) return
                    if (!permissionVerified) {
                        val ok = runCatching {
                            val p = context.packageManager.getPermissionInfo(HiddenSpaceConfig.changePermission, 0)
                            p.packageName == BuildConfig.MODULE_APPLICATION_ID &&
                                p.protection == PermissionInfo.PROTECTION_SIGNATURE
                        }.getOrDefault(false)
                        if (!ok) return
                        permissionVerified = true
                    }
                    reloadFromSettings()
                }
            }, IntentFilter(HiddenSpaceConfig.changedAction), HiddenSpaceConfig.changePermission, main, Context.RECEIVER_EXPORTED)
        }.onFailure { HiddenSpace.log("Cannot register the Hidden Space refresh receiver; restart Home to apply settings", it) }
    }

    @OptIn(ExperimentalSerializationApi::class)
    private fun reloadFromSettings() {
        io.execute {
            val remote = runCatching {
                ParcelFileDescriptor.AutoCloseInputStream(module.openRemoteFile(Preference.FILE_NAME)).use {
                    IgnoreUnknownKeysJson.decodeFromStream<Preference>(it).other.hiddenSpace
                }
            }.getOrNull() ?: return@execute
            main.post {
                if (remote.revision > config.revision ||
                    (remote.revision == config.revision && remote != config)
                ) {
                    apply(remote)
                    HiddenSpace.onSettingsApplied()
                }
            }
        }
    }

    private fun registerProfileReceiver() {
        runCatching {
            val filter = IntentFilter().apply {
                addAction(Intent.ACTION_MANAGED_PROFILE_ADDED)
                addAction(Intent.ACTION_MANAGED_PROFILE_REMOVED)
                addAction(Intent.ACTION_MANAGED_PROFILE_AVAILABLE)
                addAction(Intent.ACTION_MANAGED_PROFILE_UNAVAILABLE)
                addAction(Intent.ACTION_PROFILE_ADDED)
                addAction(Intent.ACTION_PROFILE_REMOVED)
            }
            app.registerReceiver(object : BroadcastReceiver() {
                override fun onReceive(context: Context, intent: Intent) = refreshProfiles()
            }, filter, null, main, Context.RECEIVER_NOT_EXPORTED)
        }
    }
}
