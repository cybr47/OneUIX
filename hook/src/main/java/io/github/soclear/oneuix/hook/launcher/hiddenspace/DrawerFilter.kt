package io.github.soclear.oneuix.hook.launcher.hiddenspace

import io.github.libxposed.api.XposedModule
import java.lang.ref.WeakReference
import java.lang.reflect.InvocationHandler
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import java.util.Collections
import java.util.WeakHashMap

/**
 * Removes Hidden Space apps from the regular drawer only.
 *
 * Verified targets (TouchWizHome 18.0.07.53):
 * - `com.honeyspace.sdk.source.HoneySpacePackageSource` (interface): getActiveItems(),
 *   getHiddenItems(), getHiddenItems(HiddenType), updateHiddenItem, updateUnHiddenItem, ...
 * - `ApplistViewModel` / `VerticalApplistViewModel` constructors take the source, a
 *   `PackageEventOperator` (private field `honeySpacePackageSource`) and a repository extending
 *   `HoneySpaceRepositoryBase` (public `setHoneySpacePackageSource`).
 *
 * The drawer's own reconciliation treats "hidden" components as existing and never re-adds them,
 * and deletes drawer rows for them (f8.n "Duplicated hidden item in applist"). We therefore hand
 * the drawer-scoped instances a proxy that reports Hidden Space apps as hidden. Workspace, search,
 * Samsung's own "Hide apps" screen and every other pot keep the untouched singleton.
 */
internal object DrawerFilter {
    lateinit var sourceInterface: Class<*>
    lateinit var keys: ComponentKeyAccess
    private var packageEventOperatorClass: Class<*>? = null
    private var repositoryBaseClass: Class<*>? = null
    private var setSourceMethod: Method? = null
    private var getSourceMethod: Method? = null

    /** The real (unwrapped) source, used to look up live ComponentKey objects. */
    @Volatile
    var realSource: WeakReference<Any>? = null
        private set

    /** Drawer view models seen so far (paged and vertical). */
    val viewModels: MutableSet<Any> = Collections.newSetFromMap(WeakHashMap())

    var applistVmClass: Class<*>? = null
    var verticalVmClass: Class<*>? = null

    /** Home screen view models of a "Home screen only" space (no drawer there). */
    val homeViewModels: MutableSet<Any> = Collections.newSetFromMap(WeakHashMap())
    var workspaceVmClass: Class<*>? = null
    var hotseatVmClass: Class<*>? = null

    /**
     * Whether the home screen built last belongs to a "Home screen only" space. Each layout is its
     * own HoneySpace (`HoneySpaceInfo` is immutable), so switching layouts builds new view models.
     */
    @Volatile
    var homeOnly = false
        private set

    private class Handler(val real: Any) : InvocationHandler {
        override fun invoke(proxy: Any, method: Method, args: Array<out Any?>?): Any? {
            val argc = args?.size ?: 0
            when (method.name) {
                "equals" -> if (argc == 1) return proxy === args!![0] || real == args[0]
                "hashCode" -> if (argc == 0) return real.hashCode()
                "toString" -> if (argc == 0) return "OneUIXHiddenSpaceSource($real)"
                "getActiveItems" -> if (argc == 0) {
                    val list = call(method, args) as? List<*> ?: return null
                    val hidden = HiddenSpaceStore.activeHidden
                    if (hidden.isEmpty()) return list
                    return list.filterTo(ArrayList(list.size)) { k -> k == null || keys.toAppKey(k) !in hidden }
                }
                "getHiddenItems" -> if (argc == 0) {
                    val list = call(method, args) as? List<*> ?: return null
                    val hidden = HiddenSpaceStore.activeHidden
                    if (hidden.isEmpty()) return list
                    val active = runCatching { HsReflect.method(real.javaClass, "getActiveItems", 0)?.invoke(real) as? List<*> }
                        .getOrNull().orEmpty()
                    val extra = active.filter { k -> k != null && keys.toAppKey(k) in hidden && k !in list }
                    if (extra.isEmpty()) return list
                    return ArrayList<Any?>(list.size + extra.size).apply { addAll(list); addAll(extra) }
                }
            }
            return call(method, args)
        }

        private fun call(method: Method, args: Array<out Any?>?): Any? = try {
            method.invoke(real, *(args ?: emptyArray()))
        } catch (e: InvocationTargetException) {
            throw e.targetException ?: e
        }
    }

    fun isWrapped(o: Any?) = o != null && Proxy.isProxyClass(o.javaClass) && Proxy.getInvocationHandler(o) is Handler

    fun wrap(source: Any): Any {
        if (isWrapped(source)) return source
        realSource = WeakReference(source)
        return Proxy.newProxyInstance(sourceInterface.classLoader, arrayOf(sourceInterface), Handler(source))
    }

    fun unwrap(o: Any): Any = if (isWrapped(o)) (Proxy.getInvocationHandler(o) as Handler).real else o

    /** Installs the constructor hooks. Returns false if a verified target is missing. */
    fun install(module: XposedModule, cl: ClassLoader): Boolean {
        sourceInterface = cl.loadClass("com.honeyspace.sdk.source.HoneySpacePackageSource")
        keys = ComponentKeyAccess(cl.loadClass("com.honeyspace.sdk.source.entity.ComponentKey"))
        packageEventOperatorClass = runCatching { cl.loadClass("com.honeyspace.ui.common.model.PackageEventOperator") }.getOrNull()
        repositoryBaseClass = runCatching { cl.loadClass("com.honeyspace.ui.common.model.HoneySpaceRepositoryBase") }.getOrNull()
        setSourceMethod = repositoryBaseClass?.let { runCatching { it.getMethod("setHoneySpacePackageSource", sourceInterface) }.getOrNull() }
        getSourceMethod = repositoryBaseClass?.let { runCatching { it.getMethod("getHoneySpacePackageSource") }.getOrNull() }

        var hooked = 0
        for (name in listOf(
            "com.honeyspace.ui.honeypots.applist.viewmodel.ApplistViewModel",
            "com.honeyspace.ui.honeypots.verticalapplist.viewmodel.VerticalApplistViewModel",
        )) {
            val vmClass = runCatching { cl.loadClass(name) }.getOrNull() ?: continue
            if (name.endsWith(".ApplistViewModel")) applistVmClass = vmClass else verticalVmClass = vmClass
            for (ctor in vmClass.declaredConstructors) {
                if (ctor.parameterTypes.none { it == sourceInterface }) continue
                module.hook(ctor).intercept { chain ->
                    val args = chain.args.toTypedArray()
                    for (i in args.indices) {
                        val a = args[i] ?: continue
                        runCatching { args[i] = wrapArgument(a) }.onFailure { HiddenSpace.log("wrap arg", it) }
                    }
                    val result = chain.proceed(args)
                    val vm = chain.thisObject
                    if (vm != null) {
                        viewModels += vm
                        // Hilt member-injected fields are set after the constructor returns.
                        HiddenSpaceStore.main.post { runCatching { wrapMembers(vm) } }
                    }
                    result
                }
                hooked++
            }
        }
        return hooked > 0
    }

    /**
     * "Home screen only" layout: the home screen takes the drawer's place, so the same filter is
     * applied to the workspace and the dock, but only in that layout.
     *
     * Verified targets: `WorkspaceViewModel` and `HotseatViewModel` constructors take a
     * `HoneySpaceInfo` (`isHomeOnlySpace()`), the source, a `PackageEventOperator` and (workspace)
     * its repository; the hotseat repository is a member. In the normal layout nothing is wrapped:
     * the workspace deletes rows of "hidden" apps on load ("Duplicated hidden item in workspace"),
     * which would delete the user's home shortcuts of Hidden Space apps there.
     */
    fun installHome(module: XposedModule, cl: ClassLoader): Boolean {
        val spaceInfoClass = cl.loadClass("com.honeyspace.common.data.HoneySpaceInfo")
        val isHomeOnlySpace = spaceInfoClass.getMethod("isHomeOnlySpace")
        val isDexSpace = runCatching { spaceInfoClass.getMethod("isDexSpace") }.getOrNull()
        var hooked = 0
        for (name in listOf(
            "com.honeyspace.ui.honeypots.workspace.viewmodel.WorkspaceViewModel",
            "com.honeyspace.ui.honeypots.hotseat.viewmodel.HotseatViewModel",
        )) {
            val vmClass = runCatching { cl.loadClass(name) }.getOrNull() ?: continue
            val workspace = name.endsWith(".WorkspaceViewModel")
            if (workspace) workspaceVmClass = vmClass else hotseatVmClass = vmClass
            for (ctor in vmClass.declaredConstructors) {
                val types = ctor.parameterTypes
                if (types.none { it == sourceInterface } || types.none { it == spaceInfoClass }) continue
                module.hook(ctor).intercept { chain ->
                    val info = chain.args.firstOrNull { spaceInfoClass.isInstance(it) }
                    val only = info != null && runCatching { isHomeOnlySpace.invoke(info) == true }.getOrDefault(false)
                    val dex = info != null && runCatching { isDexSpace?.invoke(info) == true }.getOrDefault(false)
                    if (workspace && !dex) homeOnly = only
                    if (!only) return@intercept chain.proceed()
                    val args = chain.args.toTypedArray()
                    for (i in args.indices) {
                        val a = args[i] ?: continue
                        runCatching { args[i] = wrapArgument(a) }.onFailure { HiddenSpace.log("wrap home arg", it) }
                    }
                    val result = chain.proceed(args)
                    val vm = chain.thisObject
                    if (vm != null) {
                        homeViewModels += vm
                        HiddenSpaceStore.main.post { runCatching { wrapMembers(vm) } }
                    }
                    result
                }
                hooked++
            }
        }
        return hooked > 0
    }

    /** True while the home screen is a "Home screen only" layout and Hidden Space is on. */
    val homeFiltering: Boolean get() = homeOnly && HiddenSpaceStore.filtering

    private fun wrapArgument(a: Any): Any {
        if (sourceInterface.isInstance(a)) return wrap(a)
        wrapHolder(a)
        return a
    }

    /** Replaces the source inside a PackageEventOperator or a drawer repository. */
    private fun wrapHolder(a: Any) {
        val peo = packageEventOperatorClass
        if (peo != null && peo.isInstance(a)) {
            for (f in HsReflect.instanceFieldsOfType(peo, sourceInterface)) {
                val v = f.get(a) ?: continue
                if (!isWrapped(v)) f.set(a, wrap(v))
            }
            return
        }
        val repo = repositoryBaseClass
        if (repo != null && repo.isInstance(a)) {
            val v = runCatching { getSourceMethod?.invoke(a) }.getOrNull() ?: return
            if (!isWrapped(v)) setSourceMethod?.invoke(a, wrap(v))
        }
    }

    /** Fields of the view model itself, one level deep for holders only. */
    private fun wrapMembers(vm: Any) {
        var c: Class<*>? = vm.javaClass
        while (c != null && c != Any::class.java) {
            for (f in c.declaredFields) {
                if (java.lang.reflect.Modifier.isStatic(f.modifiers) || f.type.isPrimitive) continue
                if (f.type.name.startsWith("java.") || f.type.name.startsWith("android.") || f.type.name.startsWith("kotlin")) continue
                f.isAccessible = true
                val v = runCatching { f.get(vm) }.getOrNull() ?: continue
                if (sourceInterface.isInstance(v)) {
                    if (!isWrapped(v)) runCatching { f.set(vm, wrap(v)) }
                } else {
                    runCatching { wrapHolder(v) }
                }
            }
            c = c.superclass
        }
    }

    /** Live ComponentKey objects for [wanted], taken from the real source's active list. */
    fun componentKeysFor(wanted: Collection<AppKey>): List<Any> {
        val src = realSource?.get() ?: return emptyList()
        val active = runCatching { HsReflect.method(src.javaClass, "getActiveItems", 0)?.invoke(src) as? List<*> }
            .getOrNull().orEmpty()
        val set = wanted.toHashSet()
        return active.filterNotNull().filter { keys.toAppKey(it) in set }
    }
}
