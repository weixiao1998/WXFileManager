package dev.weixiao.wxfilemanager.utils

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PriorityRequestGateTest {

    @Test
    fun runsWaitersByPriorityAndFifoWithinSamePriority() = runBlocking {
        val gate = PriorityRequestGate()
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val order = ArrayList<String>()

        val holder = launch {
            gate.run(2) {
                started.complete(Unit)
                release.await()
            }
        }
        started.await()

        val jobs = listOf(
            launch { gate.run(3) { order.add("low") } },
            launch { gate.run(2) { order.add("normal") } },
            launch { gate.run(1) { order.add("high-first") } },
            launch { gate.run(0) { order.add("immediate") } },
            launch { gate.run(1) { order.add("high-second") } }
        )
        awaitPending(gate, 5)

        release.complete(Unit)
        holder.join()
        jobs.joinAll()

        assertEquals(
            listOf("immediate", "high-first", "high-second", "normal", "low"),
            order
        )
        assertEquals(0, gate.pendingCount)
    }

    @Test
    fun cancelledWaiterIsRemovedAndNeverRuns() = runBlocking {
        val gate = PriorityRequestGate()
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        var cancelledRan = false
        var nextRan = false

        val holder = launch {
            gate.run(2) {
                started.complete(Unit)
                release.await()
            }
        }
        started.await()

        val cancelledJob = launch {
            gate.run(0) { cancelledRan = true }
        }
        awaitPending(gate, 1)
        cancelledJob.cancelAndJoin()
        awaitPending(gate, 0)

        val nextJob = launch {
            gate.run(2) { nextRan = true }
        }
        awaitPending(gate, 1)
        release.complete(Unit)
        holder.join()
        nextJob.join()

        assertFalse(cancelledRan)
        assertTrue(nextRan)
        assertEquals(0, gate.pendingCount)
    }

    @Test
    fun cancellationInsideBlockReleasesPermitForNextRequest() = runBlocking {
        val gate = PriorityRequestGate()
        var nextRan = false

        val failed = launch {
            gate.run(0) {
                throw CancellationException("request cancelled")
            }
        }
        failed.join()

        withTimeout(1_000) {
            gate.run(2) { nextRan = true }
        }
        assertTrue(nextRan)
        assertEquals(0, gate.pendingCount)
    }

    @Test
    fun exceptionInsideBlockReleasesPermit() = runBlocking {
        val gate = PriorityRequestGate()
        val first = runCatching {
            gate.run(0) { throw IllegalStateException("boom") }
        }
        assertTrue(first.isFailure)

        var nextRan = false
        withTimeout(1_000) {
            gate.run(2) { nextRan = true }
        }
        assertTrue(nextRan)
    }

    private suspend fun awaitPending(gate: PriorityRequestGate, expected: Int) {
        withTimeout(2_000) {
            while (gate.pendingCount != expected) {
                yield()
            }
        }
    }
}
