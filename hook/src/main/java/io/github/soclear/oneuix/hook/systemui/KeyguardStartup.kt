package io.github.soclear.oneuix.hook.systemui

import android.annotation.SuppressLint
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import androidx.core.view.doOnAttach
import androidx.core.view.doOnDetach
import io.github.libxposed.api.XposedModule
import io.github.soclear.oneuix.hook.util.xlog
import java.lang.ref.WeakReference

@SuppressLint("PrivateApi")
internal object KeyguardStartup {
    private val main = Handler(Looper.getMainLooper())
    private var pending: KeyguardStartupTasks? = null

    context(module: XposedModule)
    fun enqueue(classLoader: ClassLoader, task: () -> Unit) {
        if (Looper.myLooper() != main.looper) {
            main.post { enqueue(classLoader, task) }
            return
        }
        val tasks = pending ?: KeyguardStartupTasks(
            scheduleOnIdle = { action ->
                main.post {
                    Looper.myQueue().addIdleHandler {
                        action()
                        false
                    }
                }
            },
            reportFailure = { xlog(it) },
        ).also { queue ->
            pending = queue
            runCatching { observeFirstFrame(classLoader, queue) }.onFailure {
                xlog(it)
                // Without the first-frame signal the queued work would never run. Fall back to
                // running it, one task per idle main loop, as on firmware before this gate.
                queue.onKeyguardFrameCommitted()
            }
        }
        tasks.enqueue(task)
    }

    context(module: XposedModule)
    private fun observeFirstFrame(classLoader: ClassLoader, tasks: KeyguardStartupTasks) {
        val manager = classLoader.loadClass("com.android.systemui.statusbar.phone.StatusBarKeyguardViewManager")
        val controller = classLoader.loadClass("com.android.systemui.shade.NotificationShadeWindowControllerImpl")
        val show = manager.getDeclaredMethod("show", Bundle::class.java)
        val controllerField = manager.getDeclaredField("mNotificationShadeWindowController").apply { isAccessible = true }
        val rootField = controller.getDeclaredField("mWindowRootView").apply { isAccessible = true }
        var observedRoot: WeakReference<View>? = null

        module.hook(show).intercept { chain ->
            val result = chain.proceed()
            if (!tasks.hasKeyguardFrame) runCatching {
                val windowController = controllerField.get(chain.thisObject) ?: return@runCatching
                val root = rootField.get(windowController) as? View ?: return@runCatching
                if (observedRoot?.get() === root) return@runCatching
                observedRoot = WeakReference(root)
                // The window can attach after show(). Let SystemUI submit a native lockscreen frame
                // before installing cosmetic hooks. An idle queue alone does not confirm a draw.
                root.doOnAttach { view ->
                    if (observedRoot?.get() !== view || tasks.hasKeyguardFrame) return@doOnAttach
                    val observer = view.viewTreeObserver
                    if (!view.isHardwareAccelerated || !observer.isAlive) {
                        observedRoot = null
                        return@doOnAttach
                    }
                    runCatching {
                        view.doOnDetach {
                            if (observedRoot?.get() === view) observedRoot = null
                        }
                        observer.registerFrameCommitCallback {
                            main.post {
                                if (observedRoot?.get() === view) tasks.onKeyguardFrameCommitted()
                            }
                        }
                        view.postInvalidateOnAnimation()
                    }.onFailure {
                        observedRoot = null
                        xlog(it)
                    }
                }
            }.onFailure { xlog(it) }
            result
        }
    }
}

/** Cosmetic startup work, accessed only on SystemUI's main thread. */
internal class KeyguardStartupTasks(
    private val scheduleOnIdle: (() -> Unit) -> Unit,
    private val reportFailure: (Throwable) -> Unit,
) {
    private val tasks = ArrayDeque<() -> Unit>()
    private var scheduled = false
    var hasKeyguardFrame = false
        private set

    fun enqueue(task: () -> Unit) {
        tasks.addLast(task)
        scheduleNext()
    }

    fun onKeyguardFrameCommitted() {
        hasKeyguardFrame = true
        scheduleNext()
    }

    private fun scheduleNext() {
        if (!hasKeyguardFrame || scheduled || tasks.isEmpty()) return
        scheduled = true
        scheduleOnIdle {
            try {
                tasks.removeFirst().invoke()
            } catch (error: Throwable) {
                reportFailure(error)
            } finally {
                scheduled = false
                scheduleNext()
            }
        }
    }
}
