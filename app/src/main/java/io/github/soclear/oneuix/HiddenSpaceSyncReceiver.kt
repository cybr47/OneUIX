package io.github.soclear.oneuix

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import io.github.soclear.oneuix.common.HiddenAppKey
import io.github.soclear.oneuix.common.HiddenFolder
import io.github.soclear.oneuix.common.HiddenSpaceConfig
import io.github.soclear.oneuix.common.IgnoreUnknownKeysJson
import kotlinx.serialization.builtins.ListSerializer
import io.github.soclear.oneuix.common.Package
import io.github.soclear.oneuix.ui.dataStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Receives "Hide app" / "Unhide app" changes made inside One UI Home and stores them in the
 * settings, so the picker and the count stay accurate and the list survives a launcher data wipe.
 *
 * Only One UI Home can be the sender: Android supplies its identity (shareIdentity), which is
 * checked against the installed launcher's UID. Extras are validated and only applied when newer.
 */
class HiddenSpaceSyncReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != HiddenSpaceConfig.launcherChangedAction) return
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) return
        val launcherUid = runCatching {
            context.packageManager.getPackageUid(Package.LAUNCHER, PackageManager.PackageInfoFlags.of(0))
        }.getOrDefault(-1)
        if (launcherUid < 0 || sentFromUid != launcherUid || sentFromPackage != Package.LAUNCHER) return

        val apps = intent.getStringArrayListExtra(HiddenSpaceConfig.EXTRA_APPS) ?: return
        val revision = intent.getLongExtra(HiddenSpaceConfig.EXTRA_REVISION, -1L)
        if (revision < 0 || apps.size > HiddenSpaceConfig.MAX_HIDDEN_APPS) return
        val valid = apps.filter { HiddenAppKey.decode(it) != null }.toSet()
        // Folders are optional (absent from older module builds running in Home: keep ours then).
        val folders: List<HiddenFolder>? = intent.getStringExtra(HiddenSpaceConfig.EXTRA_FOLDERS)
            ?.takeIf { it.length <= 1_000_000 }
            ?.let { json ->
                runCatching { IgnoreUnknownKeysJson.decodeFromString(ListSerializer(HiddenFolder.serializer()), json) }.getOrNull()
            }
            ?.let(HiddenFolder::sanitize)

        val pending = goAsync()
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            try {
                // Writing goes through the Xposed service; give it a moment to bind.
                withTimeoutOrNull(8_000) { XposedServiceManager.awaitXposedService() } ?: return@launch
                context.applicationContext.dataStore.updateData { current ->
                    val hs = current.other.hiddenSpace
                    if (revision <= hs.revision) current
                    else current.copy(other = current.other.copy(hiddenSpace = hs.copy(hiddenApps = valid, hiddenFolders = folders ?: hs.hiddenFolders, revision = revision)))
                }
            } catch (e: Exception) {
                Log.w("OneUIX", "Cannot store Hidden Space change from Home", e)
            } finally {
                pending.finish()
            }
        }
    }
}
