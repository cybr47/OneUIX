package io.github.soclear.oneuix.hook.fod

import android.annotation.SuppressLint
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.view.View
import io.github.libxposed.api.XposedModule
import io.github.soclear.oneuix.common.FodConfig
import io.github.soclear.oneuix.common.ONE_UI_VERSION
import io.github.soclear.oneuix.hook.systemui.KeyguardStartup
import io.github.soclear.oneuix.hook.util.afterAttachTry
import io.github.soclear.oneuix.hook.util.reflect
import java.util.Collections
import java.util.WeakHashMap
import java.util.concurrent.atomic.AtomicBoolean

@SuppressLint("PrivateApi")
object FodSystemUi {
    context(module: XposedModule)
    fun install(initial: FodConfig) = afterAttachTry(ONE_UI_VERSION >= 90000) {
        KeyguardStartup.enqueue(classLoader) {
            val runtime = FodRuntime(module, this, initial)
            Bridge(module, this, classLoader, runtime).install()
            runtime.start()
        }
    }

    private class Bridge(
        private val module: XposedModule,
        private val context: Context,
        private val loader: ClassLoader,
        private val runtime: FodRuntime,
    ) {
        private val lastFingerprintIndications = WeakHashMap<Any, Boolean>()
        private val popups = Collections.newSetFromMap(WeakHashMap<Any, Boolean>())
        private val toastTypes = WeakHashMap<View, String>()
        private val hiddenToasts = WeakHashMap<View, Float>()

        fun install() {
            // Resolve each presentation path independently so a firmware mismatch affects only that path.
            runtime.safely("Native fingerprint icon visibility hook is unsupported") { installIconVisibility() }
            runtime.safely("Fingerprint indication hooks are unsupported") { installIndications() }
            runtime.safely("Fingerprint popup hook is unsupported") { installPopup() }
            runtime.safely("Fingerprint toast hook is unsupported") { installToast() }
        }

        private fun installIconVisibility() {
            val fingerprintManager = loader.loadClass("android.hardware.fingerprint.FingerprintManager")
            val hide = fingerprintManager.getMethod("semHideUdfpsIcon")
            val show = fingerprintManager.getMethod("semShowUdfpsIcon")
            require(hide.parameterCount == 0 && hide.returnType == Void.TYPE)
            require(show.parameterCount == 0 && show.returnType == Void.TYPE)
            val main = Handler(Looper.getMainLooper())
            val hideQueued = AtomicBoolean()

            fun scheduleHide() {
                if (!runtime.state.config.hideIcon || !hideQueued.compareAndSet(false, true)) return
                main.post {
                    hideQueued.set(false)
                    if (runtime.state.config.hideIcon) runtime.safely("Cannot request native FOD icon hide") {
                        context.getSystemService(fingerprintManager)?.let { hide.invoke(it) }
                    }
                }
            }

            // Let Samsung complete the original request. Reapply the cosmetic hide outside
            // Samsung's fingerprint callback and coalesce requests from the same session.
            module.hook(show).intercept { chain ->
                val result = chain.proceed()
                scheduleHide()
                result
            }
            runtime.onChanged(::scheduleHide)
            scheduleHide()
            runtime.safely("Fingerprint listening visibility hook is unsupported") {
                installListeningVisibility(::scheduleHide)
            }
        }

        private fun installListeningVisibility(scheduleHide: () -> Unit) {
            val monitor = loader.loadClass("com.android.keyguard.KeyguardSecUpdateMonitorImpl")
            val startListening = monitor.getDeclaredMethod(
                "startListeningForFingerprint",
                Boolean::class.javaPrimitiveType,
            )
            val isRunning = generateSequence(monitor) { it.superclass }
                .firstNotNullOfOrNull { clazz ->
                    runCatching {
                        clazz.getDeclaredMethod("isFingerprintDetectionRunning").apply { isAccessible = true }
                    }.getOrNull()
                } ?: monitor.getMethod("isFingerprintDetectionRunning")
            require(startListening.returnType == Void.TYPE)
            require(isRunning.parameterCount == 0 && isRunning.returnType == Boolean::class.javaPrimitiveType)

            // A new listening session can reset the native icon after a show request.
            module.hook(startListening).intercept { chain ->
                val result = chain.proceed()
                if (runtime.state.config.hideIcon) runtime.safely("Cannot refresh the fingerprint icon") {
                    val owner = chain.thisObject ?: return@safely
                    if (isRunning.invoke(owner) == true) scheduleHide()
                }
                result
            }
        }

        fun installIndications() {
            val prefix = "com.android.systemui.statusbar."
            val types = listOf("KeyguardSecIndicationController\$SecKeyguardCallback",
                "KeyguardIndicationController\$BaseKeyguardCallback")
            var count = 0
            types.forEach { name ->
                val type = runCatching { loader.loadClass(prefix + name) }.getOrNull() ?: return@forEach
                val outerField = runCatching {
                    type.getDeclaredField("this\$0").apply { isAccessible = true }
                }.getOrNull()
                type.declaredMethods.filter { method ->
                    method.name in setOf("onBiometricHelp", "onBiometricError", "onBiometricAuthFailed") &&
                        method.parameterTypes.any { it.name == "android.hardware.biometrics.BiometricSourceType" }
                }.forEach { method ->
                    module.hook(method).intercept { chain ->
                        val fingerprint = chain.args.any { (it as? Enum<*>)?.name == "FINGERPRINT" }
                        runtime.safely("Track fingerprint indication") {
                            val owner = chain.thisObject?.let { obj ->
                                outerField?.get(obj) ?: obj.reflect["this\$0"]
                            }
                            if (owner != null) {
                                lastFingerprintIndications[owner] = fingerprint
                            }
                        }
                        // These callbacks belong to text controllers, never the authentication monitor.
                        if (runtime.state.config.hintsHidden && fingerprint) null else chain.proceed()
                    }
                    count++
                }
            }
            val controller = loader.loadClass(prefix + "KeyguardIndicationController")
            controller.declaredMethods.filter { method ->
                method.name in setOf("showBiometricMessage", "showErrorMessageNowOrLater") &&
                    method.parameterTypes.any { it.name == "android.hardware.biometrics.BiometricSourceType" }
            }.forEach { method ->
                module.hook(method).intercept { chain ->
                    val fingerprint = chain.args.any { (it as? Enum<*>)?.name == "FINGERPRINT" }
                    chain.thisObject?.let { lastFingerprintIndications[it] = fingerprint }
                    if (runtime.state.config.hintsHidden && fingerprint) null else chain.proceed()
                }
                count++
            }
            check(count > 0)
            runtime.onChanged {
                if (runtime.state.config.hintsHidden) lastFingerprintIndications.toMap().forEach { (owner, isFingerprint) ->
                    if (isFingerprint) runtime.safely("Clear existing fingerprint hint") {
                        if (owner.javaClass.name == prefix + "KeyguardSecIndicationController") {
                            val event = loader.loadClass(prefix + "IndicationEventType").enumConstants
                                .first { (it as Enum<*>).name == "BIOMETRICS_HELP" }
                            owner.reflect.call("removeIndication", event)
                        } else owner.reflect.call("hideBiometricMessage")
                    }
                }
            }
        }

        fun installPopup() {
            val name = "com.android.keyguard.biometrics.KeyguardFingerprintGuidePopup"
            val popup = loader.loadClass(name)
            val clear = popup.getDeclaredMethod("clearGuidePopup").apply { isAccessible = true }
            val callback = loader.loadClass(name + "\$keyguardUpdateMonitorCallback\$1")
            val outerField = runCatching {
                callback.getDeclaredField("this\$0").apply { isAccessible = true }
            }.getOrNull()
            val help = callback.declaredMethods.single { it.name == "onBiometricHelp" }
            module.hook(help).intercept { chain ->
                runtime.safely("Track fingerprint guide popup") {
                    val owner = chain.thisObject?.let { obj ->
                        outerField?.get(obj) ?: obj.reflect["this\$0"]
                    }
                    if (owner != null) popups.add(owner)
                }
                if (runtime.state.config.hintsHidden && chain.args.any { (it as? Enum<*>)?.name == "FINGERPRINT" }) {
                    null
                } else chain.proceed()
            }
            module.hook(popup.getDeclaredMethod("onFinishInflate")).intercept { chain ->
                val result = chain.proceed()
                chain.thisObject?.let { popups.add(it) }
                result
            }
            runtime.onChanged {
                if (runtime.state.config.hintsHidden) popups.toList().forEach { clear.invoke(it) }
            }
        }

        fun installToast() {
            val toast = loader.loadClass("com.android.keyguard.biometrics.KeyguardBiometricToastView")
            FodCompatibility.toastUpdates(toast).forEach { update ->
                val typeIndex = update.parameterTypes.indexOfFirst { it.name == toast.name + "\$ToastType" }
                module.hook(update).intercept { chain ->
                    val result = chain.proceed()
                    runtime.safely("Update fingerprint toast visibility") {
                        val view = chain.thisObject as? View ?: return@safely
                        toastTypes[view] = (chain.args[typeIndex] as? Enum<*>)?.name.orEmpty()
                        applyToast(view)
                    }
                    result
                }
            }
            runtime.onChanged { toastTypes.keys.toList().forEach(::applyToast) }
        }

        private fun applyToast(view: View) {
            val hide = runtime.state.config.hintsHidden && toastTypes[view] in setOf(
                "FingerprintAuthenticationFail", "FingerprintAuthenticationError", "FingerprintAuthenticationHelp")
            if (hide) {
                if (!hiddenToasts.containsKey(view)) hiddenToasts[view] = view.alpha
                // Samsung animates the inner toast root. Hide its outer view, retaining
                // all native animation completion, haptic, and lock-icon callbacks.
                view.alpha = 0f
            } else hiddenToasts.remove(view)?.let { view.alpha = it }
        }
    }
}
