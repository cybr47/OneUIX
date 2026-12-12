package io.github.soclear.oneuix.hook.launcher.hiddenspace

import android.content.ComponentName
import android.os.UserHandle
import java.lang.reflect.Field
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.lang.reflect.Modifier

/**
 * Small reflection helpers for Hidden Space. Everything here is resolved once, when a hook is
 * installed or an object is first seen, and cached; none of it runs per touch event.
 */
internal object HsReflect {
    /** Instance fields declared by [clazz] or a superclass, assignable to [type]. */
    fun instanceFieldsOfType(clazz: Class<*>, type: Class<*>): List<Field> {
        val out = ArrayList<Field>()
        var c: Class<*>? = clazz
        while (c != null && c != Any::class.java) {
            for (f in c.declaredFields) {
                if (Modifier.isStatic(f.modifiers)) continue
                if (type.isAssignableFrom(f.type)) {
                    f.isAccessible = true
                    out += f
                }
            }
            c = c.superclass
        }
        return out
    }

    /** First instance field whose current value is an instance of [type], including Object-typed fields. */
    fun firstValueOfType(target: Any, type: Class<*>): Any? {
        var c: Class<*>? = target.javaClass
        while (c != null && c != Any::class.java) {
            for (f in c.declaredFields) {
                if (Modifier.isStatic(f.modifiers) || f.type.isPrimitive) continue
                if (!f.type.isAssignableFrom(type) && !type.isAssignableFrom(f.type)) continue
                f.isAccessible = true
                val v = runCatching { f.get(target) }.getOrNull() ?: continue
                if (type.isInstance(v)) return v
            }
            c = c.superclass
        }
        return null
    }

    /** A method by name and parameter count, searched in the class hierarchy (any visibility). */
    fun method(clazz: Class<*>, name: String, paramCount: Int): Method? {
        var c: Class<*>? = clazz
        while (c != null) {
            c.declaredMethods.firstOrNull { it.name == name && it.parameterTypes.size == paramCount }?.let {
                it.isAccessible = true
                return it
            }
            c = c.superclass
        }
        // Interfaces (default methods).
        return clazz.methods.firstOrNull { it.name == name && it.parameterTypes.size == paramCount }
    }

    fun invoke(method: Method, target: Any?, vararg args: Any?): Any? = try {
        method.invoke(target, *args)
    } catch (e: InvocationTargetException) {
        throw e.targetException ?: e
    }
}

/** A launcher activity of one user, as Hidden Space tracks it inside the launcher process. */
internal data class AppKey(val component: ComponentName, val userId: Int) {
    val packageName: String get() = component.packageName
    val user: UserHandle get() = UserHandle.getUserHandleForUid(userId * PER_USER_RANGE)

    companion object {
        private const val PER_USER_RANGE = 100000

        /** UserHandle.hashCode() is its user id on every Android release this module supports. */
        fun userIdOf(user: UserHandle): Int = user.hashCode()
    }
}

/**
 * Reads One UI Home's `com.honeyspace.sdk.source.entity.ComponentKey` (a verified, unobfuscated
 * SDK class): getComponentName(), getUserId().
 */
internal class ComponentKeyAccess(val clazz: Class<*>) {
    private val getComponentName: Method = clazz.getMethod("getComponentName")
    private val getUserId: Method = clazz.getMethod("getUserId")

    fun isInstance(o: Any?) = o != null && clazz.isInstance(o)

    fun toAppKey(componentKey: Any): AppKey? = runCatching {
        val cn = getComponentName.invoke(componentKey) as? ComponentName ?: return null
        AppKey(cn, getUserId.invoke(componentKey) as Int)
    }.getOrNull()
}
