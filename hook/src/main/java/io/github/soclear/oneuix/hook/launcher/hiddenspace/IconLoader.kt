package io.github.soclear.oneuix.hook.launcher.hiddenspace

import android.content.pm.LauncherApps
import android.graphics.Bitmap
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Loads icons and labels through One UI Home's own icon pipeline, so Hidden Space shows the same
 * adaptive/themed/icon-pack icons as the drawer.
 *
 * Verified: `HoneySystemSource.getIconSource()`; `IconSource.getAppIconAndLabel(ComponentKey,
 * usePackageIcon, runOnMainDispatcher, useLowResIcon, useDefaultTheme, Continuation)` (suspend)
 * returning `IconAndLabel(getIcon(): Bitmap, getLabel(): CharSequence)`;
 * `BadgeDataSource.get(ComponentKey): Int` (held by PackageEventOperator).
 *
 * The suspend call is bridged with a proxy implementing the launcher's own
 * `kotlin.coroutines.Continuation` (its class loader's copy, not ours). It runs on a worker thread,
 * never on a touch path. If the bridge fails, LauncherApps' badged icon is used instead.
 */
internal object IconLoader {
    class Entry(val key: AppKey, val label: CharSequence, val icon: Drawable)

    private val worker = Executors.newSingleThreadExecutor { r -> Thread(r, "OneUIX-HiddenSpaceIcons").apply { isDaemon = true } }

    private var continuationClass: Class<*>? = null
    private var emptyContext: Any? = null
    private var suspended: Any? = null
    private var failureClass: Class<*>? = null
    private var getIconSource: Method? = null
    private var getAppIconAndLabel: Method? = null
    private var iconAndLabelGetIcon: Method? = null
    private var iconAndLabelGetLabel: Method? = null
    private var honeySystemSourceClass: Class<*>? = null
    private var badgeSourceClass: Class<*>? = null
    private var badgeGet: Method? = null

    fun init(cl: ClassLoader) {
        runCatching {
            continuationClass = cl.loadClass("kotlin.coroutines.Continuation")
            emptyContext = cl.loadClass("kotlin.coroutines.EmptyCoroutineContext").getField("INSTANCE").get(null)
            val singletons = cl.loadClass("kotlin.coroutines.intrinsics.CoroutineSingletons")
            suspended = singletons.enumConstants!!.first { (it as Enum<*>).name == "COROUTINE_SUSPENDED" }
            failureClass = runCatching { cl.loadClass("kotlin.Result\$Failure") }.getOrNull()
            honeySystemSourceClass = cl.loadClass("com.honeyspace.sdk.HoneySystemSource")
            getIconSource = honeySystemSourceClass!!.getMethod("getIconSource")
            val iconSource = cl.loadClass("com.honeyspace.sdk.source.IconSource")
            val componentKey = cl.loadClass("com.honeyspace.sdk.source.entity.ComponentKey")
            val b = Boolean::class.javaPrimitiveType
            getAppIconAndLabel = iconSource.getMethod("getAppIconAndLabel", componentKey, b, b, b, b, continuationClass)
            val ial = cl.loadClass("com.honeyspace.sdk.source.entity.IconAndLabel")
            iconAndLabelGetIcon = ial.getMethod("getIcon")
            iconAndLabelGetLabel = ial.getMethod("getLabel")
        }.onFailure { HiddenSpace.log("Native icon pipeline unavailable; using LauncherApps icons", it) }
        runCatching {
            badgeSourceClass = cl.loadClass("com.honeyspace.sdk.source.BadgeDataSource")
            badgeGet = badgeSourceClass!!.getMethod("get", cl.loadClass("com.honeyspace.sdk.source.entity.ComponentKey"))
        }
    }

    private fun iconSource(): Any? {
        val hss = honeySystemSourceClass ?: return null
        for (vm in DrawerFilter.viewModels.toList()) {
            val sys = HsReflect.firstValueOfType(vm, hss) ?: continue
            return runCatching { getIconSource!!.invoke(sys) }.getOrNull()
        }
        return null
    }

    private fun badgeSource(): Any? {
        val bs = badgeSourceClass ?: return null
        val peo = runCatching { bs.classLoader!!.loadClass("com.honeyspace.ui.common.model.PackageEventOperator") }.getOrNull() ?: return null
        for (vm in DrawerFilter.viewModels.toList()) {
            val op = HsReflect.firstValueOfType(vm, peo) ?: continue
            HsReflect.firstValueOfType(op, bs)?.let { return it }
        }
        return null
    }

    /** Calls a suspend function synchronously on this (worker) thread. */
    private fun awaitSuspend(call: (continuation: Any) -> Any?): Any? {
        val cc = continuationClass ?: return null
        val latch = CountDownLatch(1)
        var result: Any? = null
        val continuation = Proxy.newProxyInstance(cc.classLoader, arrayOf(cc)) { proxy, m, args ->
            when (m.name) {
                "getContext" -> emptyContext
                "resumeWith" -> {
                    val r = args?.getOrNull(0)
                    result = if (r != null && failureClass?.isInstance(r) == true) null else r
                    latch.countDown(); null
                }
                "equals" -> proxy === args?.getOrNull(0)
                "hashCode" -> System.identityHashCode(proxy)
                "toString" -> "OneUIXContinuation"
                else -> null
            }
        }
        val immediate = call(continuation)
        if (immediate !== suspended) return immediate
        return if (latch.await(4, TimeUnit.SECONDS)) result else null
    }

    /** Loads entries off the main thread and delivers them on it. */
    fun load(keys: List<AppKey>, onLoaded: (List<Entry>, Map<AppKey, Int>) -> Unit) {
        val app = HiddenSpaceStore.app
        worker.execute {
            val la = app.getSystemService(LauncherApps::class.java)
            val source = iconSource()
            val badges = badgeSource()
            val componentKeys = DrawerFilter.componentKeysFor(keys).associateBy { DrawerFilter.keys.toAppKey(it) }
            val out = ArrayList<Entry>(keys.size)
            val badgeCounts = HashMap<AppKey, Int>()
            for (key in keys) {
                val info = runCatching {
                    la.resolveActivity(android.content.Intent(android.content.Intent.ACTION_MAIN)
                        .addCategory(android.content.Intent.CATEGORY_LAUNCHER).setComponent(key.component), key.user)
                }.getOrNull() ?: continue // not installed / not launchable for this profile
                var label: CharSequence = info.label
                var icon: Drawable? = null
                val ck = componentKeys[key]
                if (source != null && ck != null && getAppIconAndLabel != null) {
                    val ial = runCatching {
                        awaitSuspend { cont -> getAppIconAndLabel!!.invoke(source, ck, false, false, false, false, cont) }
                    }.getOrNull()
                    if (ial != null) {
                        (runCatching { iconAndLabelGetIcon!!.invoke(ial) }.getOrNull() as? Bitmap)?.let {
                            icon = BitmapDrawable(app.resources, it)
                        }
                        (runCatching { iconAndLabelGetLabel!!.invoke(ial) }.getOrNull() as? CharSequence)
                            ?.takeIf { it.isNotBlank() }?.let { label = it }
                    }
                }
                if (icon == null) icon = runCatching { info.getBadgedIcon(0) }.getOrNull() ?: continue
                if (badges != null && ck != null) {
                    runCatching { (badgeGet!!.invoke(badges, ck) as? Int)?.let { if (it > 0) badgeCounts[key] = it } }
                }
                out += Entry(key, label, icon!!)
            }
            val sorted = out.sortedWith(compareBy(java.text.Collator.getInstance()) { it.label.toString() })
            HiddenSpaceStore.main.post { onLoaded(sorted, badgeCounts) }
        }
    }
}
