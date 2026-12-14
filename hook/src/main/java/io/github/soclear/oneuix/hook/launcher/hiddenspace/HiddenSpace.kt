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

        // "Home screen only" layout: the same panel replaces the media page and the same filter
        // keeps Hidden Space apps off the home screen. Only installed with a working surface.
        val homeFilter = filter && runCatching {
            HiddenSpacePanelHost.installHome(module, cl)
            DrawerFilter.installHome(module, cl)
        }.onFailure { log("Home screen only hooks unavailable; Hidden Space stays drawer-only", it) }.getOrDefault(false)
        if (!homeFilter) HiddenSpacePanelHost.disableHome()

        if (filter) {
            val dex = runCatching { context.drawerMethods() }.onFailure { log("DexKit", it) }.getOrNull()
            runCatching {
                DrawerSync.install(module, cl, dex?.pagedHideMethod, dex?.workspaceHideMethod, dex?.hotseatHideMethod)
            }.onFailure { log("Drawer sync", it) }
            HiddenSpaceStore.surfaceReady = true
            HideAppOption.foldersReady = runCatching {
                DrawerFolders.install(module, cl, dex?.pagedReloadMethod?.ifEmpty { null })
                true
            }.onFailure { log("Folder hooks unavailable; folders stay in the drawer", it) }.getOrDefault(false)
            runCatching { HideAppOption.install(module, cl) }.onFailure { log("Hide app option unavailable", it) }
        }

        HiddenSpaceStore.addListener { previouslyFiltered ->
            DrawerSync.reconcile(previouslyFiltered)
            if (HideAppOption.foldersReady) runCatching { DrawerFolders.onConfigChanged() }.onFailure { log("folders", it) }
            HiddenSpacePanelHost.onConfigChanged()
        }
    }

    internal fun onSettingsApplied() {
        DrawerScrollbar.setEnabled(HiddenSpaceStore.config.hideAppDrawerScrollbar)
        HiddenSpacePanelHost.onConfigChanged()
    }

    internal fun hideFromDrawer(key: AppKey) = HiddenSpaceStore.hide(key)

    internal fun unhideFromPanel(key: AppKey) = HiddenSpaceStore.unhide(key)

    internal fun unhideFolderFromPanel(id: Int) = HiddenSpaceStore.unhideFolder(id)

    // ---- DexKit: paged drawer methods ----------------------------------------------------------

    @Serializable
    private data class Config(
        override val versionCode: Long,
        val pagedHideMethod: String? = null,
        /** `resetSearchResult`: clears the page items and loads them again. */
        val pagedReloadMethod: String? = null,
        /** "Home screen only": WorkspaceViewModel / HotseatViewModel hide methods. */
        val workspaceHideMethod: String? = null,
        val hotseatHideMethod: String? = null,
    ) : HookConfig

    private fun Context.drawerMethods(): Config? = getHookConfig<Config>(
        file = File(filesDir, "OneUIX_HiddenSpaceHookConfig_v3.json"),
    ) {
        System.loadLibrary("dexkit")
        DexKitBridge.create(classLoader, true).use { bridge ->
            val vm = "com.honeyspace.ui.honeypots.applist.viewmodel.ApplistViewModel"
            // ApplistViewModel has two (HiddenType, List) methods; only the hide one checks "hideList".
            val hide = bridge.findMethod {
                matcher {
                    declaredClass(vm)
                    paramTypes("com.honeyspace.sdk.database.field.HiddenType", "java.util.List")
                    returnType("void")
                    usingStrings("hideList")
                }
            }.singleOrNull()
            val reload = bridge.findMethod {
                matcher {
                    declaredClass(vm)
                    paramCount(0)
                    returnType("void")
                    usingStrings("resetSearchResult, clear items")
                }
            }.singleOrNull()
            // WorkspaceViewModel and HotseatViewModel: of their (HiddenType, List) methods only
            // the hide one checks "hideList" (the show one checks "showItems").
            fun homeHide(cls: String) = runCatching {
                bridge.findMethod {
                    matcher {
                        declaredClass(cls)
                        paramTypes("com.honeyspace.sdk.database.field.HiddenType", "java.util.List")
                        returnType("void")
                        usingStrings("hideList")
                    }
                }.singleOrNull()?.name
            }.getOrNull()
            Config(
                longVersionCode, hide?.name, reload?.name,
                homeHide("com.honeyspace.ui.honeypots.workspace.viewmodel.WorkspaceViewModel"),
                homeHide("com.honeyspace.ui.honeypots.hotseat.viewmodel.HotseatViewModel"),
            )
        }
    }
}
