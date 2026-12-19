package io.github.soclear.oneuix.hook.systemui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class KeyguardStartupTasksTest {
    private val idle = ArrayDeque<() -> Unit>()
    private val failures = mutableListOf<Throwable>()
    private val startup = KeyguardStartupTasks(idle::addLast) { failures.add(it) }

    @Test
    fun cosmeticWorkWaitsForKeyguardFrame() {
        val calls = mutableListOf<String>()
        startup.enqueue { calls.add("FOD") }
        startup.enqueue { calls.add("shade fade") }

        assertTrue(idle.isEmpty())
        assertTrue(calls.isEmpty())

        startup.onKeyguardFrameCommitted()
        startup.onKeyguardFrameCommitted()
        assertEquals(1, idle.size)
        assertTrue(calls.isEmpty())

        idle.removeFirst().invoke()
        assertEquals(listOf("FOD"), calls)
        assertEquals(1, idle.size)

        idle.removeFirst().invoke()
        assertEquals(listOf("FOD", "shade fade"), calls)
        assertTrue(idle.isEmpty())
    }

    @Test
    fun failedTaskDoesNotPreventRemainingOrLaterWork() {
        val failure = IllegalStateException("Unsupported cosmetic hook")
        var completed = 0
        startup.enqueue { throw failure }
        startup.enqueue { completed++ }
        startup.onKeyguardFrameCommitted()

        idle.removeFirst().invoke()
        assertEquals(listOf(failure), failures)

        idle.removeFirst().invoke()
        startup.enqueue { completed++ }
        idle.removeFirst().invoke()
        assertEquals(2, completed)
        assertTrue(idle.isEmpty())
    }
}
