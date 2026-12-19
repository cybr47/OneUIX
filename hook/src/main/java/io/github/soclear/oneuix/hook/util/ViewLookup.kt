package io.github.soclear.oneuix.hook.util

import android.annotation.SuppressLint
import android.content.res.Resources
import android.util.SparseArray
import android.view.View
import java.lang.reflect.Method
import java.util.concurrent.ConcurrentHashMap

/**
 * Cached lookups used while walking SystemUI or launcher view trees.
 *
 * Resolving a resource entry name or a method by reflection costs far more than reading a view
 * field, and the same few ids and classes are seen on every walk. Results are cached per process:
 * resource ids and classes do not change while a process runs. Views themselves are never stored.
 */
@SuppressLint("DiscouragedApi")
object ViewLookup {
    private val names = SparseArray<String>()
    private val noName = Any().toString()
    private val slotMethods = ConcurrentHashMap<Class<*>, Any>()
    private val noMethod = Any()

    /** The resource entry name of [view]'s id, or null when it has none or it is generated. */
    fun entryName(view: View): String? {
        val id = view.id
        if (id == View.NO_ID) return null
        val cached = synchronized(names) { names.get(id) }
        if (cached != null) return cached.takeIf { it !== noName }
        val name = try {
            view.resources.getResourceEntryName(id)
        } catch (_: Resources.NotFoundException) {
            null
        }
        synchronized(names) { names.put(id, name ?: noName) }
        return name
    }

    /** SystemUI's status bar icon slot, from a public `getSlot()` when the view has one. */
    fun slot(view: View): String? {
        val method = slotMethods.getOrPut(view.javaClass) {
            runCatching { view.javaClass.getMethod("getSlot") }.getOrNull()
                ?.takeIf { it.parameterCount == 0 } ?: noMethod
        }
        if (method !is Method) return null
        return runCatching { method.invoke(view) as? String }.getOrNull()
    }

    /** The resource id of [name] in [packageName], resolved once per process. */
    private val ids = ConcurrentHashMap<String, Int>()

    fun id(view: View, name: String, packageName: String): Int =
        ids.getOrPut("$packageName:$name") {
            view.resources.getIdentifier(name, "id", packageName)
        }
}
