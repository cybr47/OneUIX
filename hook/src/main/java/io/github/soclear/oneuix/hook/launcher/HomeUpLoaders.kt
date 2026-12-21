package io.github.soclear.oneuix.hook.launcher

import android.content.Context
import io.github.libxposed.api.XposedModule
import io.github.libxposed.api.XposedModuleInterface
import io.github.soclear.oneuix.hook.util.xlog
import java.util.Collections
import java.util.WeakHashMap

/**
 * HomeUp's class loader inside One UI Home.
 *
 * HomeUp's DIY Home screen and its other HoneySpace surfaces run in the launcher process, but from
 * HomeUp's own APK: the launcher loads them with a separate PathClassLoader that shares only a few
 * SDK packages with the launcher. HomeUp ships its own copies of `com.honeyspace.ui.common.*` (search
 * bar, page indicator, cell layout info, ...), so a hook on the launcher's class of the same name
 * does not reach them. Features that must also act on DIY Home register here and are applied once
 * to that loader as soon as the launcher creates it. See docs/launcher-layout.md.
 *
 * The loader is taken from the constructor of the launcher's
 * `com.honeyspace.common.plugin.PluginContextWrapper(base, homeAppContext, classLoader)`, and only
 * when `base` belongs to HomeUp. Nothing is scanned and nothing runs until HomeUp is loaded.
 */
internal object HomeUpLoaders {
    private const val HOMEUP = "com.samsung.android.app.homestar"
    private const val CONTEXT_WRAPPER = "com.honeyspace.common.plugin.PluginContextWrapper"

    private val lock = Any()
    private val consumers = mutableListOf<(ClassLoader) -> Unit>()
    private val loaders = Collections.newSetFromMap(WeakHashMap<ClassLoader, Boolean>())
    private var installed = false

    /**
     * Runs [consumer] for HomeUp's loader, now for one seen already and later for any new one (a
     * HomeUp update makes the launcher load it again). Each loader is handed over once.
     */
    context(xposedModule: XposedModule, param: XposedModuleInterface.PackageReadyParam)
    fun onLoader(consumer: (ClassLoader) -> Unit) {
        val known = synchronized(lock) {
            consumers += consumer
            loaders.toList()
        }
        known.forEach { deliver(consumer, it) }
        install()
    }

    context(xposedModule: XposedModule, param: XposedModuleInterface.PackageReadyParam)
    private fun install() {
        synchronized(lock) {
            if (installed) return
            installed = true
        }
        try {
            val wrapper = param.classLoader.loadClass(CONTEXT_WRAPPER)
            val constructor = wrapper.declaredConstructors.single { it.parameterCount == 3 }
            xposedModule.hook(constructor).intercept { chain ->
                val result = chain.proceed()
                val base = chain.args[0] as? Context
                val loader = chain.args[2] as? ClassLoader
                if (base != null && loader != null && base.packageName == HOMEUP) {
                    val pending = synchronized(lock) {
                        if (loaders.add(loader)) consumers.toList() else emptyList()
                    }
                    pending.forEach { deliver(it, loader) }
                }
                result
            }
        } catch (t: Throwable) {
            xlog(t)
        }
    }

    context(xposedModule: XposedModule)
    private fun deliver(consumer: (ClassLoader) -> Unit, loader: ClassLoader) {
        try {
            consumer(loader)
        } catch (t: Throwable) {
            xlog(t)
        }
    }
}
