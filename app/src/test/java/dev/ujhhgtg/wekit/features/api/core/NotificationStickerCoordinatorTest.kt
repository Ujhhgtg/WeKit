package dev.ujhhgtg.wekit.features.api.core

import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class NotificationStickerCoordinatorTest {
    @Test
    fun `concurrent requests for the same md5 share one load and warn only once on timeout`() {
        val now = AtomicLong(1_000L)
        val loadStarts = AtomicInteger(0)
        val warnings = AtomicInteger(0)
        val leaderStarted = CountDownLatch(1)
        val releaseLeader = CountDownLatch(1)

        val coordinator =
            NotificationStickerCoordinator<String>(
                clock = now::get,
                sleep = { step ->
                    releaseLeader.await(5, TimeUnit.SECONDS)
                    now.addAndGet(step)
                },
                pollIntervalMillis = 50L,
                failureCooldownMillis = 30_000L,
            )

        val pool = Executors.newFixedThreadPool(4)
        try {
            val leaderFuture =
                pool.submit<String?> {
                    coordinator.materialize(
                        md5 = "44c943b04cb1f6bb796175a91ed3cfc9",
                        deadlineElapsedRealtime = 1_150L,
                        wait = true,
                        tryDecode = { null },
                        startLoad = {
                            loadStarts.incrementAndGet()
                            leaderStarted.countDown()
                        },
                        onDeadlineExceeded = { warnings.incrementAndGet() },
                    )
                }

            assertTrue(leaderStarted.await(5, TimeUnit.SECONDS))

            val followerFutures =
                (1..3).map {
                    pool.submit<String?> {
                        coordinator.materialize(
                            md5 = "44c943b04cb1f6bb796175a91ed3cfc9",
                            deadlineElapsedRealtime = 1_300L,
                            wait = true,
                            tryDecode = { null },
                            startLoad = { loadStarts.incrementAndGet() },
                            onDeadlineExceeded = { warnings.incrementAndGet() },
                        )
                    }
                }

            // Let followers enter the shared wait before releasing the leader's poll loop.
            Thread.sleep(50L)
            releaseLeader.countDown()

            assertNull(leaderFuture.get(5, TimeUnit.SECONDS))
            followerFutures.forEach { assertNull(it.get(5, TimeUnit.SECONDS)) }
            assertEquals(1, loadStarts.get())
            assertEquals(1, warnings.get())
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun `concurrent followers receive result when leader succeeds`() {
        val now = AtomicLong(1_000L)
        val loadStarts = AtomicInteger(0)
        val ready = AtomicReference<String?>(null)
        val leaderStarted = CountDownLatch(1)
        val releaseLeader = CountDownLatch(1)

        val coordinator =
            NotificationStickerCoordinator<String>(
                clock = now::get,
                sleep = { step ->
                    releaseLeader.await(5, TimeUnit.SECONDS)
                    ready.set("decoded-gif")
                    now.addAndGet(step)
                },
                pollIntervalMillis = 50L,
                failureCooldownMillis = 30_000L,
            )

        val pool = Executors.newFixedThreadPool(3)
        try {
            val leaderFuture =
                pool.submit<String?> {
                    coordinator.materialize(
                        md5 = "abcd1234",
                        deadlineElapsedRealtime = 4_000L,
                        wait = true,
                        tryDecode = ready::get,
                        startLoad = {
                            loadStarts.incrementAndGet()
                            leaderStarted.countDown()
                        },
                    )
                }

            assertTrue(leaderStarted.await(5, TimeUnit.SECONDS))

            val followerFuture =
                pool.submit<String?> {
                    coordinator.materialize(
                        md5 = "abcd1234",
                        deadlineElapsedRealtime = 4_000L,
                        wait = true,
                        tryDecode = ready::get,
                        startLoad = { loadStarts.incrementAndGet() },
                    )
                }

            Thread.sleep(50L)
            releaseLeader.countDown()

            assertEquals("decoded-gif", leaderFuture.get(5, TimeUnit.SECONDS))
            assertEquals("decoded-gif", followerFuture.get(5, TimeUnit.SECONDS))
            assertEquals(1, loadStarts.get())
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun `cooldown suppresses repeated retries until expiry but never blocks local fast path`() {
        val now = AtomicLong(1_000L)
        val loadStarts = AtomicInteger(0)
        val warnings = AtomicInteger(0)
        var localMedia: String? = null

        val coordinator =
            NotificationStickerCoordinator<String>(
                clock = now::get,
                sleep = { step -> now.addAndGet(step) },
                pollIntervalMillis = 50L,
                failureCooldownMillis = 30_000L,
            )

        // First attempt times out after 100ms and starts the 30s cooldown.
        assertNull(
            coordinator.materialize(
                md5 = "missing123",
                deadlineElapsedRealtime = 1_100L,
                wait = true,
                tryDecode = { localMedia },
                startLoad = { loadStarts.incrementAndGet() },
                onDeadlineExceeded = { warnings.incrementAndGet() },
            ),
        )
        assertEquals(1, loadStarts.get())
        assertEquals(1, warnings.get())

        // Repeat requests inside cooldown return immediately without starting another load.
        now.set(5_000L)
        assertNull(
            coordinator.materialize(
                md5 = "missing123",
                deadlineElapsedRealtime = 8_000L,
                wait = true,
                tryDecode = { localMedia },
                startLoad = { loadStarts.incrementAndGet() },
                onDeadlineExceeded = { warnings.incrementAndGet() },
            ),
        )
        assertEquals(1, loadStarts.get())
        assertEquals(1, warnings.get())
        assertEquals(5_000L, now.get(), "cooldown return must not block or advance time")

        // If the sticker arrives locally during cooldown, the fast path succeeds immediately.
        localMedia = "arrived.gif"
        assertEquals(
            "arrived.gif",
            coordinator.materialize(
                md5 = "missing123",
                deadlineElapsedRealtime = 8_000L,
                wait = true,
                tryDecode = { localMedia },
                startLoad = { loadStarts.incrementAndGet() },
                onDeadlineExceeded = { warnings.incrementAndGet() },
            ),
        )
        assertEquals(1, loadStarts.get())

        // After cooldown expires for another failed md5, retry is allowed again.
        localMedia = null
        assertNull(
            coordinator.materialize(
                md5 = "retryable",
                deadlineElapsedRealtime = 5_100L,
                wait = true,
                tryDecode = { null },
                startLoad = { loadStarts.incrementAndGet() },
                onDeadlineExceeded = { warnings.incrementAndGet() },
            ),
        )
        assertEquals(2, loadStarts.get())

        now.set(36_000L)
        assertNull(
            coordinator.materialize(
                md5 = "retryable",
                deadlineElapsedRealtime = 36_100L,
                wait = true,
                tryDecode = { null },
                startLoad = { loadStarts.incrementAndGet() },
                onDeadlineExceeded = { warnings.incrementAndGet() },
            ),
        )
        assertEquals(3, loadStarts.get())
        assertEquals(3, warnings.get())
    }

    @Test
    fun `interrupted wait exits early without recording failure cooldown`() {
        val now = AtomicLong(1_000L)
        val loadStarts = AtomicInteger(0)
        val warnings = AtomicInteger(0)

        val coordinator =
            NotificationStickerCoordinator<String>(
                clock = now::get,
                sleep = { throw InterruptedException("cancelled") },
                pollIntervalMillis = 50L,
                failureCooldownMillis = 30_000L,
            )

        assertNull(
            coordinator.materialize(
                md5 = "cancelled_md5",
                deadlineElapsedRealtime = 4_000L,
                wait = true,
                tryDecode = { null },
                startLoad = { loadStarts.incrementAndGet() },
                onDeadlineExceeded = { warnings.incrementAndGet() },
            ),
        )
        assertTrue(Thread.interrupted(), "interrupt status should be preserved")
        assertEquals(1, loadStarts.get())
        assertEquals(0, warnings.get())

        // Because the previous attempt was cancelled rather than timed out, next attempt is
        // allowed.
        val nonInterruptingCoordinator = coordinator
        assertNull(
            nonInterruptingCoordinator.materialize(
                md5 = "cancelled_md5",
                deadlineElapsedRealtime = 4_000L,
                wait = true,
                tryDecode = { null },
                startLoad = { loadStarts.incrementAndGet() },
                onDeadlineExceeded = { warnings.incrementAndGet() },
            ),
        )
        Thread.interrupted()
        assertEquals(2, loadStarts.get())
    }
}
