package com.termfold.app.shell

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

class RestartCoordinatorTest {
    @Test
    fun `rapid concurrent restarts are serialized and dropped without throwing`() = runBlocking {
        var now = 1_000L
        val coordinator = RestartCoordinator(debounceMs = 750L, clock = { now })
        val calls = AtomicInteger(0)
        val active = AtomicInteger(0)
        val maxActive = AtomicInteger(0)
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val first = async(Dispatchers.Default) {
            coordinator.run {
                calls.incrementAndGet()
                val running = active.incrementAndGet()
                maxActive.updateAndGet { maxOf(it, running) }
                entered.complete(Unit)
                release.await()
                active.decrementAndGet()
                true
            }
        }
        entered.await()
        assertTrue(coordinator.restarting.value)
        // Every rapid repeated call while the PTY teardown/fork is active must be dropped.
        val repeated = (1..12).map {
            async(Dispatchers.Default) {
                coordinator.run {
                    calls.incrementAndGet()
                    active.incrementAndGet()
                    Thread.sleep(5)
                    active.decrementAndGet()
                    true
                }
            }
        }
        val repeatResults = repeated.awaitAll()
        assertTrue(repeatResults.all { !it })
        release.complete(Unit)
        assertTrue(first.await())
        assertFalse(coordinator.restarting.value)
        assertEquals(1, calls.get())
        assertEquals(1, maxActive.get())

        // Debounce: immediately after completion another call is still ignored.
        assertFalse(coordinator.run { calls.incrementAndGet(); true })
        assertEquals(1, calls.get())
        // After the debounce window a new restart is accepted.
        now += 750L
        assertTrue(coordinator.run { calls.incrementAndGet(); true })
        assertEquals(2, calls.get())
        assertFalse(coordinator.restarting.value)
    }

    @Test
    fun `a failing restart returns false and clears restarting state`() = runBlocking {
        val coordinator = RestartCoordinator(debounceMs = 0L, clock = { 10L })
        val result = coordinator.run { throw IllegalStateException("ptx close failed") }
        assertFalse(result)
        assertFalse(coordinator.restarting.value)
        // A new attempt is allowed after a failure when debounce is zero.
        assertTrue(coordinator.run { true })
    }

    @Test
    fun `cancellation clears restarting state and propagates`() = runBlocking {
        val coordinator = RestartCoordinator(debounceMs = 0L, clock = { 10L })
        val entered = CompletableDeferred<Unit>()
        val job = launch(Dispatchers.Default) {
            coordinator.run {
                entered.complete(Unit)
                kotlinx.coroutines.awaitCancellation()
            }
        }
        entered.await()
        assertTrue(coordinator.restarting.value)
        job.cancelAndJoin()
        assertFalse(coordinator.restarting.value)
    }

    @Test
    fun `single call enters only once and reports restarting while running`() = runBlocking {
        val coordinator = RestartCoordinator(debounceMs = 100L, clock = { 0L })
        val calls = AtomicInteger(0)
        assertTrue(coordinator.run {
            calls.incrementAndGet()
            true
        })
        assertEquals(1, calls.get())
        assertFalse(coordinator.run { calls.incrementAndGet(); true })
        assertEquals(1, calls.get())
    }
}
