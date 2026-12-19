package io.github.soclear.oneuix.hook.systemui.statusbar

import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Handler
import android.os.Looper
import android.view.ViewGroup
import io.github.libxposed.api.XposedModule
import io.github.soclear.oneuix.hook.util.afterAttachTry
import io.github.soclear.oneuix.hook.util.xlog
import java.util.WeakHashMap

internal object SmartConnectivity {
    private val cellularSlots = listOf("mobile", "mobile2", "stacked_mobile")

    context(xposedModule: XposedModule)
    fun install() = afterAttachTry {
        val connectivity = getSystemService(ConnectivityManager::class.java) ?: return@afterAttachTry
        val controllerClass = classLoader.loadClass(
            "com.android.systemui.statusbar.phone.ui.StatusBarIconControllerImpl"
        )
        val managerClass = classLoader.loadClass("com.android.systemui.statusbar.phone.ui.IconManager")
        val containerClass = classLoader.loadClass("com.android.systemui.statusbar.phone.StatusIconContainer")
        val locationField = managerClass.getDeclaredField("mLocation").apply { isAccessible = true }
        val groupField = managerClass.getDeclaredField("mGroup").apply { isAccessible = true }
        val ignoredSlotsField = containerClass.getDeclaredField("mIgnoredSlots").apply { isAccessible = true }
        val addIconGroup = controllerClass.getDeclaredMethod("addIconGroup", managerClass)
        val removeIconGroup = controllerClass.getDeclaredMethod("removeIconGroup", managerClass)
        val addIgnoredSlot = containerClass.getDeclaredMethod("addIgnoredSlot", String::class.java)
        val removeIgnoredSlot = containerClass.getDeclaredMethod("removeIgnoredSlot", String::class.java)

        val groups = WeakHashMap<ViewGroup, MutableSet<String>>()
        val wifiNetworks = mutableSetOf<Network>()

        fun statusBarGroup(manager: Any?): ViewGroup? {
            val location = (locationField.get(manager) as? Enum<*>)?.name
            // Samsung assigns the Quick Settings header its own QS icon group.
            if (location != "HOME" && location != "KEYGUARD") return null
            return (groupField.get(manager) as? ViewGroup)?.takeIf(containerClass::isInstance)
        }

        fun updateGroup(group: ViewGroup, addedSlots: MutableSet<String>, hide: Boolean) {
            runCatching {
                if (hide) {
                    val ignoredSlots = ignoredSlotsField.get(group) as Set<*>
                    // Ignoring a slot removes its width from the bar. Keep track of our additions
                    // so a disconnect restores Samsung's visibility rules for the icon.
                    for (slot in cellularSlots) {
                        if (slot !in ignoredSlots) {
                            addIgnoredSlot.invoke(group, slot)
                            addedSlots.add(slot)
                        }
                    }
                } else {
                    for (slot in addedSlots) removeIgnoredSlot.invoke(group, slot)
                    addedSlots.clear()
                }
            }.onFailure { xlog(it) }
        }

        xposedModule.hook(addIconGroup).intercept { chain ->
            val result = chain.proceed()
            runCatching {
                val group = statusBarGroup(chain.args[0]) ?: return@runCatching
                val addedSlots = groups.getOrPut(group) { mutableSetOf() }
                if (wifiNetworks.isNotEmpty()) updateGroup(group, addedSlots, hide = true)
            }.onFailure { xlog(it) }
            result
        }

        xposedModule.hook(removeIconGroup).intercept { chain ->
            val result = chain.proceed()
            runCatching {
                val group = statusBarGroup(chain.args[0]) ?: return@runCatching
                groups.remove(group)?.let { updateGroup(group, it, hide = false) }
            }.onFailure { xlog(it) }
            result
        }

        val wifiRequest = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .build()
        // SystemUI owns this callback. The OneUIX configuration app can exit after saving the toggle.
        connectivity.registerNetworkCallback(wifiRequest, object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                if (wifiNetworks.add(network) && wifiNetworks.size == 1) {
                    groups.forEach { (group, addedSlots) -> updateGroup(group, addedSlots, hide = true) }
                }
            }

            override fun onLost(network: Network) {
                if (wifiNetworks.remove(network) && wifiNetworks.isEmpty()) {
                    groups.forEach { (group, addedSlots) -> updateGroup(group, addedSlots, hide = false) }
                }
            }
        }, Handler(Looper.getMainLooper()))
    }
}
