package io.github.soclear.oneuix.hook.launcher.hiddenspace

import android.content.Context
import android.util.Log
import io.github.libxposed.api.XposedModule
import io.github.soclear.oneuix.common.HiddenSpaceConfig
import io.github.soclear.oneuix.hook.util.HookConfig
import io.github.soclear.oneuix.hook.util.addAssetPath
import io.github.soclear.oneuix.hook.util.afterAttach
import io.github.soclear.oneuix.hook.util.getHookConfig
import io.github.soclear.oneuix.hook.util.longVersionCode
import kotlinx.serialization.Serializable
import org.luckypray.dexkit.DexKitBridge
import java.io.File

/**
 * OxygenOS 11-style Hidden Space for One UI Home, plus the independent drawer-scrollbar option.
 *
 * Every part is installed behind its own guard. The drawer only ever loses an app while the Hidden
 * Space surface (gesture + panel) is installed and enabled ([HiddenSpaceStore.filtering]); if any
 * surface hook fails, the drawer stays untouched. See docs/hidden-space.md.
 */
object HiddenSpace {
    private var module: XposedModule? = null

    internal fun log(message: String, t: Throwable?) {
        val m = module ?: return
        if (t != null) m.log(Log.ERROR, null, "[OneUIX] HiddenSpace: $message", t)
        else m.log(Log.INFO, null, "[OneUIX] HiddenSpace: $message")
    }

    /** Called from onPackageReady for the launcher's main process. */
    fun install(xposedModule: XposedModule, remote: HiddenSpaceConfig?) {
        module = xposedModule
        with(xposedModule) {
            // Must be in place before the launcher registers its LauncherApps callbacks.
            runCatching { DrawerSync.installEarly(xposedModule) }.onFailure { log("LauncherApps hook", it) }
            // Module strings/drawables, resolved through the Application's resources.
            addAssetPath(moduleApplicationInfo.sourceDir)
            afterAttach {
                runCatching { setUp(this, xposedModule, remote) }.onFailure { log("setup failed; Hidden Space disabled", it) }
            }
        }
    }

    private fun setUp(context: Context, module: XposedModule, remote: HiddenSpaceConfig?) {
        val cl = context.classLoader
        HiddenSpaceStore.init(context, module, remote)
        val config = HiddenSpaceStore.config

        runCatching { DrawerScrollbar.install(module, cl, config.hideAppDrawerScrollbar) }
            .onFailure { log("Drawer scrollbar hooks unavailable; option disabled", it) }

        IconLoader.init(cl)

        val surface = runCatching {
            HiddenSpacePanelHost.install(module, cl)
            true
        }.onFailure { log("Drawer surface hooks unavailable; Hidden Space disabled", it) }.getOrDefault(false)

        val filter = surface && runCatching { DrawerFilter.install(module, cl) }
            .onFailure { log("Drawer filter unavailable; Hidden Space disabled", it) }.getOrDefault(false)

        if (filter) {
            val pagedHide = runCatching { context.pagedHideMethodName() }.onFailure { log("DexKit", it) }.getOrNull()
            runCatching { DrawerSync.install(module, cl, pagedHide) }.onFailure { log("Drawer sync", it) }
            runCatching { HideAppOption.install(module, cl) }.onFailure { log("Hide app option unavailable", it) }
            HiddenSpaceStore.surfaceReady = true
        }

        HiddenSpaceStore.addListener { previouslyFiltered ->
            DrawerSync.reconcile(previouslyFiltered)
            HiddenSpacePanelHost.onConfigChanged()
        }
    }

    internal fun onSettingsApplied() {
        DrawerScrollbar.setEnabled(HiddenSpaceStore.config.hideAppDrawerScrollbar)
        HiddenSpacePanelHost.onConfigChanged()
    }

    internal fun hideFromDrawer(key: AppKey) = HiddenSpaceStore.hide(key)

    internal fun unhideFromPanel(key: AppKey) = HiddenSpaceStore.unhide(key)

    // ---- DexKit: the paged drawer's hide method ------------------------------------------------

    @Serializable
    private data class Config(override val versionCode: Long, val pagedHideMethod: String) : HookConfig

    private fun Context.pagedHideMethodName(): String? = getHookConfig<Config>(
        file = File(filesDir, "OneUIX_HiddenSpaceHookConfig.json"),
    ) {
        System.loadLibrary("dexkit")
        DexKitBridge.create(classLoader, true).use { bridge ->
            // ApplistViewModel has two (HiddenType, List) methods; only the hide one checks "hideList".
            val m = bridge.findMethod {
                matcher {
                    declaredClass("com.honeyspace.ui.honeypots.applist.viewmodel.ApplistViewModel")
                    paramTypes("com.honeyspace.sdk.database.field.HiddenType", "java.util.List")
                    returnType("void")
                    usingStrings("hideList")
                }
            }.singleOrNull() ?: return@use null
            Config(longVersionCode, m.name)
        }
    }?.pagedHideMethod
}
