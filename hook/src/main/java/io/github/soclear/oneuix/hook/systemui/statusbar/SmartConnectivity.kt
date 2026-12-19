package io.github.soclear.oneuix.hook.systemui.statusbar

import android.annotation.SuppressLint
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Handler
import android.os.Looper
import android.view.ViewGroup
import io.github.libxposed.api.XposedModule
import io.github.soclear.oneuix.common.SmartConnectivityState
import io.github.soclear.oneuix.hook.util.afterAttachTry
import io.github.soclear.oneuix.hook.util.xlog
import java.util.WeakHashMap

/**
 * Hides the cellular signal icons in the status bar (Home and lock screen icon groups) while a
 * validated Wi-Fi network is available. Quick Settings keeps its own icon group untouched.
 *
 * The state comes from a ConnectivityManager callback registered by SystemUI itself, so it needs
 * no helper app, no polling and no timer: it is rebuilt from the system's own callbacks whenever
 * SystemUI starts (boot, soft reboot, SystemUI restart). All state is confined to the main thread.
 */
// Runs inside SystemUI, which holds ACCESS_NETWORK_STATE. The module requests no permission.
@SuppressLint("MissingPermission", "PrivateApi")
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

        val main = Handler(Looper.getMainLooper())
        // Main thread only. Keys are weak: a group SystemUI drops is not kept alive here.
        val groups = WeakHashMap<ViewGroup, MutableSet<String>>()
        val state = SmartConnectivityState<Network>()
        var reportedFailure = false

        fun report(t: Throwable) {
            if (!reportedFailure) {
                reportedFailure = true
                xlog(t)
            }
        }

        fun onMain(action: () -> Unit) {
            if (Looper.myLooper() == main.looper) action() else main.post(action)
        }

        fun statusBarGroup(manager: Any?): ViewGroup? {
            val location = (locationField.get(manager) as? Enum<*>)?.name
            // Samsung assigns the Quick Settings header its own QS icon group.
            if (location != "HOME" && location != "KEYGUARD") return null
            return (groupField.get(manager) as? ViewGroup)?.takeIf(containerClass::isInstance)
        }

        fun updateGroup(group: ViewGroup, addedSlots: MutableSet<String>, hide: Boolean) {
            try {
                if (hide) {
                    val ignoredSlots = ignoredSlotsField.get(group) as? Set<*> ?: return
                    // Ignoring a slot removes its width from the bar. Keep track of our additions
                    // so a disconnect restores Samsung's visibility rules for the icon, and never
                    // remove a slot Samsung ignores for its own reasons.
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
            } catch (t: Throwable) {
                report(t)
            }
        }

        fun applyAll(hide: Boolean) {
            groups.entries.toList().forEach { (group, addedSlots) -> updateGroup(group, addedSlots, hide) }
        }

        xposedModule.hook(addIconGroup).intercept { chain ->
            val result = chain.proceed()
            val manager = chain.args[0]
            onMain {
                try {
                    val group = statusBarGroup(manager) ?: return@onMain
                    val addedSlots = groups.getOrPut(group) { mutableSetOf() }
                    if (state.hideCellular) updateGroup(group, addedSlots, hide = true)
                } catch (t: Throwable) {
                    report(t)
                }
            }
            result
        }

        xposedModule.hook(removeIconGroup).intercept { chain ->
            val result = chain.proceed()
            val manager = chain.args[0]
            onMain {
                try {
                    val group = statusBarGroup(manager) ?: return@onMain
                    groups.remove(group)?.let { updateGroup(group, it, hide = false) }
                } catch (t: Throwable) {
                    report(t)
                }
            }
            result
        }

        // Every Wi-Fi network with internet, not only the default network: while the phone moves
        // from one access point to another the new one is usually available before the old one is
        // lost, so the cellular icons do not flash in between.
        val wifiRequest = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .build()
        val callback = object : ConnectivityManager.NetworkCallback() {
            // A Wi-Fi network that is connected but not validated (captive portal, no internet)
            // leaves mobile data as the default network, so the cellular icons stay visible.
            override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
                val validated = capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
                state.update(network, validated)?.let(::applyAll)
            }

            override fun onLost(network: Network) {
                state.remove(network)?.let(::applyAll)
            }
        }
        try {
            // SystemUI owns this callback, so it lives exactly as long as SystemUI. The OneUIX
            // app can exit after saving the toggle.
            connectivity.registerNetworkCallback(wifiRequest, callback, main)
        } catch (t: Throwable) {
            // Without the callback the icons are never hidden: SystemUI's own state is kept.
            report(t)
        }
    }
}
