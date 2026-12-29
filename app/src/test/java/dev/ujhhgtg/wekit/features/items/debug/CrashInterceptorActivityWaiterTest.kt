package dev.ujhhgtg.wekit.features.items.debug

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class CrashInterceptorActivityWaiterTest {
    private data class FakeActivity(
        val name: String,
        val isLauncher: Boolean,
        var alive: Boolean = true,
    )

    private class FakeScheduler {
        val pending = mutableListOf<Runnable>()

        fun schedule(@Suppress("UNUSED_PARAMETER") delayMs: Long, runnable: Runnable): () -> Unit {
            pending += runnable
            return { pending.remove(runnable) }
        }

        fun runAll() {
            while (pending.isNotEmpty()) {
                val next = pending.removeAt(0)
                next.run()
            }
        }
    }

    @Test
    fun `delivers once when LauncherUI resumes long after background process start`() {
        val scheduler = FakeScheduler()
        var registeredListener: ((FakeActivity) -> Unit)? = null
        var unregisterCount = 0
        val delivered = mutableListOf<FakeActivity>()

        val waiter =
            LauncherActivityWaiter<FakeActivity>(
                currentLauncher = { null },
                isAlive = { it.alive },
                isTarget = { it.isLauncher },
                registerOnResumed = { listener ->
                    registeredListener = listener
                    ({
                        registeredListener = null
                        unregisterCount++
                    })
                },
                scheduleDelayed = scheduler::schedule,
                onReady = { delivered += it },
            )

        waiter.start()
        assertTrue(registeredListener != null)
        assertTrue(delivered.isEmpty())

        // Non-launcher activity (e.g. splash/proxy) should be ignored.
        registeredListener!!.invoke(FakeActivity("WeChatSplashActivity", isLauncher = false))
        scheduler.runAll()
        assertTrue(delivered.isEmpty())
        assertTrue(registeredListener != null)

        // User opens WeChat later -> LauncherUI resumes.
        val launcher = FakeActivity("LauncherUI", isLauncher = true)
        registeredListener!!.invoke(launcher)
        assertEquals(1, unregisterCount)
        assertEquals(1, scheduler.pending.size)

        scheduler.runAll()
        assertEquals(listOf(launcher), delivered)
    }

    @Test
    fun `re-waits if candidate activity finishes before delayed delivery runs`() {
        val scheduler = FakeScheduler()
        var registeredListener: ((FakeActivity) -> Unit)? = null
        var registerCount = 0
        val delivered = mutableListOf<FakeActivity>()

        val firstLauncher = FakeActivity("LauncherUI#1", isLauncher = true, alive = true)
        var current: FakeActivity? = firstLauncher

        val waiter =
            LauncherActivityWaiter(
                currentLauncher = { current },
                isAlive = { it.alive },
                isTarget = { it.isLauncher },
                registerOnResumed = { listener ->
                    registerCount++
                    registeredListener = listener
                    ({ registeredListener = null })
                },
                scheduleDelayed = scheduler::schedule,
                onReady = { delivered += it },
            )

        waiter.start()
        assertEquals(0, registerCount)
        assertEquals(1, scheduler.pending.size)

        // First LauncherUI closes before the 1s delay expires.
        firstLauncher.alive = false
        current = null
        scheduler.runAll()

        assertTrue(delivered.isEmpty())
        assertEquals(1, registerCount)
        assertTrue(registeredListener != null)

        val secondLauncher = FakeActivity("LauncherUI#2", isLauncher = true, alive = true)
        registeredListener!!.invoke(secondLauncher)
        scheduler.runAll()
        assertEquals(listOf(secondLauncher), delivered)
    }

    @Test
    fun `cancel unregisters callbacks and prevents pending delivery`() {
        val scheduler = FakeScheduler()
        var registered = false
        val delivered = mutableListOf<FakeActivity>()

        val waiter =
            LauncherActivityWaiter<FakeActivity>(
                currentLauncher = { null },
                isAlive = { it.alive },
                isTarget = { it.isLauncher },
                registerOnResumed = {
                    registered = true
                    ({ registered = false })
                },
                scheduleDelayed = scheduler::schedule,
                onReady = { delivered += it },
            )

        waiter.start()
        assertTrue(registered)
        waiter.cancel()
        assertFalse(registered)

        // Repeated cancel is idempotent.
        waiter.cancel()
        scheduler.runAll()
        assertTrue(delivered.isEmpty())
    }

    @Test
    fun `catches LauncherUI that became available right as listener was registered`() {
        val scheduler = FakeScheduler()
        val launcher = FakeActivity("LauncherUI", isLauncher = true, alive = true)
        var current: FakeActivity? = null
        var unregistered = false
        val delivered = mutableListOf<FakeActivity>()

        val waiter =
            LauncherActivityWaiter(
                currentLauncher = { current },
                isAlive = { it.alive },
                isTarget = { it.isLauncher },
                registerOnResumed = {
                    // Simulate LauncherUI appearing concurrently with registration.
                    current = launcher
                    ({ unregistered = true })
                },
                scheduleDelayed = scheduler::schedule,
                onReady = { delivered += it },
            )

        waiter.start()
        assertTrue(unregistered)
        scheduler.runAll()
        assertEquals(listOf(launcher), delivered)
    }
}
