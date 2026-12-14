package io.github.soclear.oneuix.hook.launcher.hiddenspace

import io.github.libxposed.api.XposedModule
import io.github.soclear.oneuix.common.HiddenFolder
import java.lang.ref.WeakReference
import java.lang.reflect.Constructor
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.lang.reflect.Proxy

/**
 * Drawer folders in Hidden Space: whole folders, and single apps taken out of a folder.
 *
 * Whole folders are never modified. Their database rows (id, title, children, rank) stay exactly
 * as One UI Home stored them; Hidden Space only stops the drawer from *displaying* the folder:
 * - Paged drawer, verified: `ApplistViewModel` receives every loaded item through one static
 *   suspend function `(ApplistViewModel, Outcome, LoadType, Continuation)`. A folder arrives as
 *   `Outcome.Progress(h8.c)`; dropping that emission keeps it off the page.
 * - Vertical drawer, verified: every item enters `VerticalApplistViewModel`'s list through its only
 *   `(hh.d)` add method `v`, whether it arrives one by one (`Outcome.Progress`, the load Home Up's
 *   scroll-direction switch triggers) or in the full list (`Outcome.Success`). A hidden folder's
 *   wrapper is held back there. (Filtering only the full list let folders loaded one by one through.)
 *
 * Identity: a folder is matched by its database id. If a drawer mode shows a folder under another id
 * whose member apps are exactly those of a hidden folder (an app belongs to one folder per drawer),
 * it is the same folder: it stays hidden and is mapped to the saved id.
 * Either way, if a hook is missing the folder simply stays visible in the drawer: a folder can never
 * vanish from both places.
 *
 * Live updates (after Hide folder / Unhide folder):
 * - Paged: `resetSearchResult` (DexKit, by its log string) clears and reloads the page items, which
 *   runs them through the filter above. Experimental: rank gaps where the folder sits are left empty.
 * - Vertical: hiding removes the wrapper through the view model's list-removal helper
 *   `(List, Function1)` (the one its native hide uses), without touching the database; unhiding
 *   re-adds the wrapper the filter kept, through the view model's only `(hh.d)` add method.
 * - Anything not available falls back to restarting One UI Home at the next screen-off.
 *
 * Apps inside a folder (verified path): `FolderItem.FolderEvent.hideApps` is the folder's own
 * "hide these apps" event. Its collector (the open folder) removes the item from the folder and
 * calls `HiddenEventOperator.handleHidden`, where [DrawerSync] turns the native hide into a plain
 * removal for Hidden Space keys. The next drawer load also drops hidden components from folders.
 */
internal object DrawerFolders {
    private lateinit var folderItemClass: Class<*>
    private lateinit var getId: Method
    private lateinit var getLabel: Method
    private lateinit var getChildren: Method
    private lateinit var getFolderEvent: Method
    private var getHideApps: Method? = null
    private var hideAppsCtor: Constructor<*>? = null
    private lateinit var anchorClass: Class<*>
    private lateinit var getItemInfo: Method
    private lateinit var appItemClass: Class<*>
    private lateinit var appItemGetComponent: Method
    private var unit: Any? = null
    private var function1: Class<*>? = null
    private var pagedReload: Method? = null
    private var verticalRemove: Method? = null
    private var successCtor: Constructor<*>? = null

    /** Every drawer folder seen in a load (both drawer modes), by id. Main thread. */
    private val live = HashMap<Int, WeakReference<Any>>()
    /** Vertical-drawer wrappers held back by the filter, to re-add on unhide. */
    private val heldVertical = HashMap<Int, WeakReference<Any>>()
    /** Folder ids the drawers were last told to hide. */
    private var applied: Set<Int> = emptySet()
    private val fieldCache = HashMap<Class<*>, Field?>()
    /** Folder id in a drawer -> the saved hidden folder id it was matched to by its members. */
    private val aliases = HashMap<Int, Int>()

    fun install(module: XposedModule, cl: ClassLoader, pagedReloadName: String?) {
        folderItemClass = cl.loadClass("com.honeyspace.sdk.source.entity.FolderItem")
        getId = folderItemClass.getMethod("getId")
        getLabel = folderItemClass.getMethod("getLabel")
        getChildren = folderItemClass.getMethod("getChildren")
        getFolderEvent = folderItemClass.getMethod("getFolderEvent")
        val folderEvent = cl.loadClass("com.honeyspace.sdk.source.entity.FolderItem\$FolderEvent")
        val hiddenType = cl.loadClass("com.honeyspace.sdk.database.field.HiddenType")
        runCatching {
            getHideApps = folderEvent.getMethod("getHideApps")
            hideAppsCtor = cl.loadClass("com.honeyspace.sdk.source.entity.FolderItem\$HideApps")
                .getConstructor(hiddenType, List::class.java)
        }.onFailure { HiddenSpace.log("Folder hide event unavailable; in-folder hiding applies after a Home restart", it) }
        anchorClass = cl.loadClass("com.honeyspace.common.interfaces.quickoption.PopupAnchorInfo")
        getItemInfo = anchorClass.getMethod("getItemInfo")
        appItemClass = cl.loadClass("com.honeyspace.sdk.source.entity.AppItem")
        appItemGetComponent = appItemClass.getMethod("getComponent")
        unit = cl.loadClass("kotlin.Unit").getField("INSTANCE").get(null)
        function1 = runCatching { cl.loadClass("kotlin.jvm.functions.Function1") }.getOrNull()

        val outcome = cl.loadClass("com.honeyspace.ui.common.Outcome")
        val progress = cl.loadClass("com.honeyspace.ui.common.Outcome\$Progress")
        val progressData = progress.getMethod("getData")
        val success = cl.loadClass("com.honeyspace.ui.common.Outcome\$Success")
        val successData = success.getMethod("getData")
        successCtor = runCatching { success.getConstructor(Any::class.java) }.getOrNull()

        // Paged drawer: the per-item load collector.
        val applistVm = cl.loadClass("com.honeyspace.ui.honeypots.applist.viewmodel.ApplistViewModel")
        val collect = applistVm.declaredMethods.filter {
            Modifier.isStatic(it.modifiers) && it.parameterTypes.size == 4 &&
                it.parameterTypes[0] == applistVm && it.parameterTypes[1] == outcome
        }.singleOrNull() ?: error("paged load collector not found")
        module.hook(collect).intercept { chain ->
            val o = chain.args[1]
            if (progress.isInstance(o)) {
                val folder = runCatching { folderOf(progressData.invoke(o)) }.getOrNull()
                if (folder != null) {
                    val id = idOf(folder)
                    if (id != null) {
                        val hidden = hiddenAs(id, folder, HiddenSpaceStore.activeHiddenFolders)
                        remember(hidden ?: id, folder)
                        if (hidden != null) return@intercept unit
                    }
                }
            }
            chain.proceed()
        }
        pagedReload = pagedReloadName?.let { n ->
            runCatching { applistVm.getDeclaredMethod(n).apply { isAccessible = true } }.getOrNull()
        }

        // Vertical drawer: the full-list load result.
        runCatching {
            val verticalVm = cl.loadClass("com.honeyspace.ui.honeypots.verticalapplist.viewmodel.VerticalApplistViewModel")
            val onSuccess = verticalVm.declaredMethods.single {
                !Modifier.isStatic(it.modifiers) && it.parameterTypes.contentEquals(arrayOf(success))
            }
            module.hook(onSuccess).intercept { chain ->
                val data = runCatching { successData.invoke(chain.args[0]) as? List<*> }.getOrNull()
                    ?: return@intercept chain.proceed()
                val hiddenIds = HiddenSpaceStore.activeHiddenFolders
                var dropped = false
                val kept = ArrayList<Any?>(data.size)
                for (e in data) {
                    val folder = folderOf(e)
                    val id = folder?.let(::idOf)
                    if (id != null) {
                        val hidden = hiddenAs(id, folder, hiddenIds)
                        remember(hidden ?: id, folder)
                        if (hidden != null) {
                            heldVertical[hidden] = WeakReference(e)
                            dropped = true
                            continue
                        }
                    }
                    kept += e
                }
                val ctor = successCtor
                if (!dropped || ctor == null) chain.proceed()
                else chain.proceed(arrayOf(ctor.newInstance(kept)))
            }
            // Every item enters the vertical list here (one-by-one loads included).
            val add = verticalVm.declaredMethods.single {
                !Modifier.isStatic(it.modifiers) && it.returnType == Void.TYPE && it.parameterTypes.size == 1 &&
                    Modifier.isAbstract(it.parameterTypes[0].modifiers) && anchorClass.isAssignableFrom(it.parameterTypes[0])
            }
            module.hook(add).intercept { chain ->
                val e = chain.args[0]
                val folder = folderOf(e) ?: return@intercept chain.proceed()
                val id = idOf(folder) ?: return@intercept chain.proceed()
                val hidden = hiddenAs(id, folder, HiddenSpaceStore.activeHiddenFolders)
                remember(hidden ?: id, folder)
                if (hidden == null) return@intercept chain.proceed()
                heldVertical[hidden] = WeakReference(e)
                null
            }
            verticalRemove = verticalVm.declaredMethods.filter {
                !Modifier.isStatic(it.modifiers) && it.returnType == Void.TYPE &&
                    it.parameterTypes.size == 2 && it.parameterTypes[0] == List::class.java &&
                    it.parameterTypes[1] == function1
            }.singleOrNull()?.apply { isAccessible = true }
        }.onFailure { HiddenSpace.log("Vertical drawer folder filter unavailable", it) }

        applied = HiddenSpaceStore.activeHiddenFolders
    }

    // ---- folder access --------------------------------------------------------------------

    /** The FolderItem behind a drawer item (h8.c / hh.c), or null for anything else. */
    fun folderOf(item: Any?): Any? {
        item ?: return null
        if (folderItemClass.isInstance(item)) return item
        if (anchorClass.isInstance(item)) {
            val info = runCatching { getItemInfo.invoke(item) }.getOrNull()
            if (folderItemClass.isInstance(info)) return info
        }
        val f = synchronized(fieldCache) {
            fieldCache.getOrPut(item.javaClass) {
                HsReflect.instanceFieldsOfType(item.javaClass, folderItemClass).firstOrNull()
            }
        } ?: return null
        return runCatching { f.get(item) }.getOrNull()?.takeIf(folderItemClass::isInstance)
    }

    fun idOf(folder: Any): Int? = runCatching { getId.invoke(folder) as Int }.getOrNull()

    private fun titleOf(folder: Any): String = runCatching {
        val liveData = getLabel.invoke(folder) ?: return ""
        (HsReflect.method(liveData.javaClass, "getValue", 0)?.invoke(liveData) as? CharSequence)?.toString()
    }.getOrNull().orEmpty()

    /** Member apps in folder rank order. */
    private fun membersOf(folder: Any): List<Pair<AppKey, Any>> {
        val children = runCatching { getChildren.invoke(folder) as? Map<*, *> }.getOrNull() ?: return emptyList()
        val snapshot = runCatching { children.entries.toList() }.getOrNull() ?: return emptyList()
        return snapshot.sortedBy { (it.value as? Int) ?: Int.MAX_VALUE }.mapNotNull { (item, _) ->
            if (!appItemClass.isInstance(item)) return@mapNotNull null
            val ck = runCatching { appItemGetComponent.invoke(item) }.getOrNull() ?: return@mapNotNull null
            DrawerFilter.keys.toAppKey(ck)?.let { it to ck }
        }
    }

    /**
     * The saved hidden folder [folder] (drawer id [id]) is, or null when it is not hidden: the same
     * id, or (another drawer mode's copy) exactly the same member apps.
     */
    private fun hiddenAs(id: Int, folder: Any, hiddenIds: Set<Int>): Int? {
        if (hiddenIds.isEmpty()) return null
        if (id in hiddenIds) return id
        aliases[id]?.let { return it.takeIf(hiddenIds::contains) }
        val members = membersOf(folder).mapTo(HashSet()) { HiddenSpaceStore.encode(it.first) }
        if (members.isEmpty()) return null
        val match = HiddenSpaceStore.config.hiddenFolders.firstOrNull {
            it.id in hiddenIds && it.members.isNotEmpty() && it.members.toSet() == members
        } ?: return null
        aliases[id] = match.id
        HiddenSpace.log("Folder $id matched hidden folder ${match.id} by its members", null)
        return match.id
    }

    /** Folder ids (as saved) of [item], resolving a member-matched alias. */
    private fun savedId(item: Any?): Int? = folderOf(item)?.let(::idOf)?.let { aliases[it] ?: it }

    private fun remember(id: Int, folder: Any) {
        live[id] = WeakReference(folder)
        // Keep the saved snapshot (title, members) of a hidden folder current.
        val saved = HiddenSpaceStore.config.hiddenFolders.firstOrNull { it.id == id } ?: return
        run {
            val snap = snapshot(folder, id) ?: return
            // A folder can arrive before its children are attached: never wipe a good snapshot.
            if (snap.members.isEmpty() && saved.members.isNotEmpty()) return
            HiddenSpaceStore.main.post { HiddenSpaceStore.refreshFolder(snap) }
        }
    }

    private fun snapshot(folder: Any, savedId: Int? = null): HiddenFolder? {
        val id = savedId ?: idOf(folder) ?: return null
        return HiddenFolder(id, titleOf(folder), membersOf(folder).map { HiddenSpaceStore.encode(it.first) })
    }

    fun liveTitle(id: Int): String? = live[id]?.get()?.let(::titleOf)?.takeIf { it.isNotEmpty() }

    fun liveMembers(id: Int): List<AppKey>? =
        live[id]?.get()?.let { f -> membersOf(f).map { it.first } }?.takeIf { it.isNotEmpty() }

    // ---- actions --------------------------------------------------------------------------

    /** "Hide folder" from the drawer's long-press menu. */
    fun hideFolder(folder: Any): Boolean {
        val snap = snapshot(folder) ?: return false
        live[snap.id] = WeakReference(folder)
        HiddenSpaceStore.hideFolder(snap)
        return true
    }

    /**
     * "Hide app" on an app inside a drawer folder. [key] is already in the hidden set; this asks
     * the folder itself to let go of the app now. Returns false when only a restart can apply it.
     */
    fun hideInFolder(key: AppKey): Boolean {
        val ctor = hideAppsCtor ?: return false
        val getter = getHideApps ?: return false
        for (ref in live.values.toList()) {
            val folder = ref.get() ?: continue
            val ck = membersOf(folder).firstOrNull { it.first == key }?.second ?: continue
            val flow = runCatching { getter.invoke(getFolderEvent.invoke(folder)) }.getOrNull() ?: return false
            // Only an open folder listens; without a collector the event would be dropped.
            val subscribers = runCatching {
                val count = HsReflect.method(flow.javaClass, "getSubscriptionCount", 0)?.invoke(flow) ?: return@runCatching 0
                HsReflect.method(count.javaClass, "getValue", 0)?.invoke(count) as? Int ?: 0
            }.getOrDefault(0)
            if (subscribers <= 0) return false
            DrawerSync.markPending(setOf(key))
            val event = ctor.newInstance(DrawerSync.userHiddenType, listOf(ck))
            return runCatching { HsReflect.method(flow.javaClass, "tryEmit", 1)?.invoke(flow, event) == true }
                .onFailure { HiddenSpace.log("folder hide event", it) }.getOrDefault(false)
        }
        return false
    }

    /** Main thread, after any configuration change. Brings the drawers in line with the list. */
    fun onConfigChanged() {
        val now = HiddenSpaceStore.activeHiddenFolders
        val hide = now - applied
        val show = applied - now
        applied = now
        if (hide.isEmpty() && show.isEmpty()) return
        var restart = false
        for (vm in DrawerFilter.viewModels.toList()) {
            when {
                DrawerFilter.applistVmClass?.isInstance(vm) == true -> {
                    val m = pagedReload
                    if (m == null) restart = true
                    else runCatching { HsReflect.invoke(m, vm) }.onFailure { HiddenSpace.log("drawer reload", it); restart = true }
                }
                DrawerFilter.verticalVmClass?.isInstance(vm) == true -> {
                    if (hide.isNotEmpty() && !removeFromVertical(vm, hide)) restart = true
                    if (show.isNotEmpty() && !addToVertical(vm, show)) restart = true
                }
            }
        }
        if (restart) DrawerSync.requestRestartOnScreenOff()
    }

    private fun removeFromVertical(vm: Any, ids: Set<Int>): Boolean {
        val m = verticalRemove ?: return false
        val fn = function1 ?: return false
        val wrappers = itemsIn(vm).filter { e -> savedId(e)?.let { it in ids } == true }.distinct()
        if (wrappers.isEmpty()) return true // not shown in this drawer right now
        wrappers.forEach { e -> savedId(e)?.let { heldVertical[it] = WeakReference(e) } }
        val noop = Proxy.newProxyInstance(fn.classLoader, arrayOf(fn)) { proxy, method, args ->
            when (method.name) {
                "invoke" -> unit
                "equals" -> proxy === args?.getOrNull(0)
                "hashCode" -> System.identityHashCode(proxy)
                else -> "OneUIXNoop"
            }
        }
        return runCatching { HsReflect.invoke(m, vm, wrappers, noop); true }
            .onFailure { HiddenSpace.log("vertical folder remove", it) }.getOrDefault(false)
    }

    private fun addToVertical(vm: Any, ids: Set<Int>): Boolean {
        var ok = true
        val present = itemsIn(vm).mapNotNullTo(HashSet()) { savedId(it) }
        for (id in ids) {
            if (id in present) continue
            val wrapper = heldVertical.remove(id)?.get()
            if (wrapper == null) { ok = false; continue }
            val add = vm.javaClass.declaredMethods.filter {
                !Modifier.isStatic(it.modifiers) && it.returnType == Void.TYPE &&
                    it.parameterTypes.size == 1 && it.parameterTypes[0] == wrapper.javaClass.superclass
            }.singleOrNull()
            if (add == null) { ok = false; continue }
            add.isAccessible = true
            runCatching { HsReflect.invoke(add, vm, wrapper) }.onFailure { HiddenSpace.log("vertical folder add", it); ok = false }
        }
        return ok
    }

    /** Drawer items held in a view model's list fields (top level only). */
    private fun itemsIn(vm: Any): List<Any> {
        val out = ArrayList<Any>()
        var c: Class<*>? = vm.javaClass
        while (c != null && c != Any::class.java) {
            for (f in c.declaredFields) {
                if (Modifier.isStatic(f.modifiers) || !List::class.java.isAssignableFrom(f.type)) continue
                f.isAccessible = true
                val list = runCatching { (f.get(vm) as? List<*>)?.toList() }.getOrNull() ?: continue
                list.forEach { if (it != null && anchorClass.isInstance(it)) out += it }
            }
            c = c.superclass
        }
        return out
    }
}
