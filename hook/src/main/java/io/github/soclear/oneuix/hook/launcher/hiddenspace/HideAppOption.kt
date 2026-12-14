package io.github.soclear.oneuix.hook.launcher.hiddenspace

import android.content.res.ColorStateList
import android.view.View
import android.widget.ImageView
import android.widget.TextView
import io.github.libxposed.api.XposedModule
import io.github.soclear.oneuix.hook.R
import java.lang.reflect.Proxy
import java.util.Collections
import java.util.WeakHashMap
import java.util.stream.Stream
import io.github.soclear.oneuix.common.R as CommonR

/**
 * "Hide app" in the drawer's long-press menu.
 *
 * Verified targets:
 * - `com.honeyspace.ui.common.quickoption.GlobalOptionView.getSupportedGlobalOptions(): Stream<GlobalOption.Factory>`
 *   (private). The view filters the factories with `isSupported(...)` and builds each option with
 *   `getOption(...)`, then calls `setClose(close)`.
 * - `GlobalOption(int iconRes, int labelRes, PopupAnchorInfo, Context, HoneyPot)`, a concrete class
 *   with `setIconAndLabel(ImageView, TextView?, boolean)`, `onClick(View)` and `getClose()`.
 * - `PopupAnchorInfo.isAppListItem()` is true only for drawer items (h8.d / hh.d) and for items of
 *   a drawer folder (hb.v returns false for home-screen folders). `isFolderItem()` marks a drawer
 *   folder (h8.c / hh.c), `isItemInFolder()` an app inside an open folder.
 *
 * "Home screen only" layout ([DrawerFilter.homeFiltering]): there is no drawer, so the option is
 * offered on apps of the home screen and the dock instead (workspace `yh.y0` and hotseat `sc.m`
 * items are PopupAnchorInfo too; isAppListItem() is false for them). Home folders are not offered.
 * An app inside a home folder leaves the folder when Home next restarts (screen off).
 *
 * The same option reads "Hide folder" on a drawer folder (see [DrawerFolders]). Locked folders
 * (One UI folder lock) are never offered: Hidden Space would bypass the lock.
 *
 * Experimental: where the launcher places a 3rd-party option within its list (not verified on a
 * device; One UI Home could cap the number of global options shown).
 */
internal object HideAppOption {
    private val ours: MutableSet<Any> = Collections.newSetFromMap(WeakHashMap())

    /** Set when [DrawerFolders] installed: folder options are only offered then. */
    var foldersReady = false

    fun install(module: XposedModule, cl: ClassLoader) {
        val optionView = cl.loadClass("com.honeyspace.ui.common.quickoption.GlobalOptionView")
        val option = cl.loadClass("com.honeyspace.ui.common.quickoption.GlobalOption")
        val factory = cl.loadClass("com.honeyspace.ui.common.quickoption.GlobalOption\$Factory")
        val anchorInfo = cl.loadClass("com.honeyspace.common.interfaces.quickoption.PopupAnchorInfo")
        val honeyPot = cl.loadClass("com.honeyspace.common.entity.HoneyPot")
        val appItem = cl.loadClass("com.honeyspace.sdk.source.entity.AppItem")
        val getComponent = appItem.getMethod("getComponent")
        val isAppListItem = anchorInfo.getMethod("isAppListItem")
        val isItemInFolder = anchorInfo.getMethod("isItemInFolder")
        val isFolderItem = anchorInfo.getMethod("isFolderItem")
        val isLocked = runCatching { anchorInfo.getMethod("isLocked") }.getOrNull()
        val getItemInfo = anchorInfo.getMethod("getItemInfo")
        val ctor = option.getConstructor(
            Int::class.javaPrimitiveType, Int::class.javaPrimitiveType, anchorInfo,
            android.content.Context::class.java, honeyPot,
        )
        val getClose = option.getMethod("getClose")
        val getItemInfoOfOption = option.getMethod("getItemInfo")
        val supported = optionView.getDeclaredMethod("getSupportedGlobalOptions")
        val setIconAndLabel = option.getMethod(
            "setIconAndLabel", ImageView::class.java, TextView::class.java, Boolean::class.javaPrimitiveType,
        )
        val onClick = option.getMethod("onClick", View::class.java)

        // Native resources used as the option's fallback icon/label ids (resolved once).
        val res = HiddenSpaceStore.app.resources
        val pkg = HiddenSpaceStore.app.packageName
        val fallbackIcon = res.getIdentifier("quick_option_ic_disable", "drawable", pkg)
        val fallbackLabel = res.getIdentifier("quick_option_disable", "string", pkg)
        val fgColor = res.getIdentifier("quick_option_global_option_fg_color", "color", pkg)
        if (fallbackIcon == 0 || fallbackLabel == 0) error("quick option resources missing")

        fun folderOf(info: Any?): Any? {
            info ?: return null
            if (!foldersReady || isFolderItem.invoke(info) != true) return null
            if (isLocked != null && isLocked.invoke(info) == true) return null
            return DrawerFolders.folderOf(info)
        }

        fun appKeyOf(info: Any?): AppKey? {
            val item = info?.let { runCatching { getItemInfo.invoke(it) }.getOrNull() } ?: return null
            if (!appItem.isInstance(item)) return null
            return DrawerFilter.keys.toAppKey(getComponent.invoke(item) ?: return null)
        }

        val hideFactory = Proxy.newProxyInstance(cl, arrayOf(factory)) { proxy, method, args ->
            when (method.name) {
                "isSupported" -> {
                    val info = args?.getOrNull(1)
                    HiddenSpaceStore.filtering && info != null && runCatching {
                        if (isAppListItem.invoke(info) == true) when {
                            isFolderItem.invoke(info) == true -> folderOf(info) != null
                            isItemInFolder.invoke(info) == true -> foldersReady && appKeyOf(info) != null
                            else -> appKeyOf(info) != null
                        } else {
                            DrawerFilter.homeFiltering && isFolderItem.invoke(info) != true && appKeyOf(info) != null
                        }
                    }.getOrDefault(false)
                }
                "getOption" -> {
                    val o = ctor.newInstance(fallbackIcon, fallbackLabel, args!![2], args[0], args[3])
                    synchronized(ours) { ours += o }
                    o
                }
                "equals" -> proxy === args?.getOrNull(0)
                "hashCode" -> System.identityHashCode(proxy)
                "toString" -> "OneUIXHideApp"
                else -> null
            }
        }

        module.hook(supported).intercept { chain ->
            @Suppress("UNCHECKED_CAST")
            val stream = chain.proceed() as Stream<Any>
            if (!HiddenSpaceStore.filtering) stream else Stream.concat(stream, Stream.of(hideFactory))
        }

        module.hook(setIconAndLabel).intercept { chain ->
            val o = chain.thisObject
            if (o == null || synchronized(ours) { o !in ours }) return@intercept chain.proceed()
            val icon = chain.args[0] as ImageView
            val label = chain.args[1] as? TextView
            val iconFilter = chain.args[2] as Boolean
            icon.setImageDrawable(HiddenSpaceStore.app.getDrawable(R.drawable.ic_hidden_space_hide))
            if (iconFilter && fgColor != 0) {
                icon.imageTintList = ColorStateList.valueOf(icon.resources.getColor(fgColor, icon.context.theme))
            }
            val info = runCatching { getItemInfoOfOption.invoke(o) }.getOrNull()
            val forFolder = runCatching { folderOf(info) != null }.getOrDefault(false)
            val text = HiddenSpaceStore.app.getString(
                if (forFolder) CommonR.string.hiddenSpace_hideFolder else CommonR.string.hiddenSpace_hideApp,
            )
            label?.text = text
            icon.contentDescription = text
            null
        }

        module.hook(onClick).intercept { chain ->
            val o = chain.thisObject
            if (o == null || synchronized(ours) { o !in ours }) return@intercept chain.proceed()
            runCatching {
                val info = getItemInfoOfOption.invoke(o)
                val homeItem = isAppListItem.invoke(info) != true
                val folder = if (homeItem) null else folderOf(info)
                val inFolder = folder == null && isItemInFolder.invoke(info) == true
                val key = if (folder == null) appKeyOf(info) else null
                // kotlin.jvm.functions.Function0 of the launcher's class loader, not ours.
                getClose.invoke(o)?.let { close -> HsReflect.method(close.javaClass, "invoke", 0)?.invoke(close) }
                when {
                    folder != null -> DrawerFolders.hideFolder(folder)
                    key != null && homeItem -> {
                        HiddenSpace.hideFromDrawer(key)
                        if (inFolder) DrawerSync.requestRestartOnScreenOff()
                    }
                    key != null && inFolder -> {
                        HiddenSpace.hideFromDrawer(key)
                        if (!DrawerFolders.hideInFolder(key)) DrawerSync.requestRestartOnScreenOff()
                    }
                    key != null -> HiddenSpace.hideFromDrawer(key)
                }
            }.onFailure { HiddenSpace.log("Hide app", it) }
            null
        }
    }
}
