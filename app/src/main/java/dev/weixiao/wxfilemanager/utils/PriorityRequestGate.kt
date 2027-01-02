package dev.weixiao.wxfilemanager.utils

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.PriorityQueue

/**
 * Single-permit queue ordered by priority (lower value runs first, FIFO within the
 * same priority). Waiters are removed as soon as their waiting coroutine is
 * cancelled, and a cancelled coroutine never starts its block even if it is
 * granted the permit concurrently.
 */
class PriorityRequestGate {
    private data class Waiter(
        val priority: Int,
        val sequence: Long
    ) {
        val granted = CompletableDeferred<Unit>()
        var cancelled = false
        var hasPermit = false
    }

    private val mutex = Mutex()
    private val waiters = PriorityQueue(compareBy<Waiter> { it.priority }.thenBy { it.sequence })
    private var sequence = 0L
    private var running = false
    @Volatile
    private var pending = 0

    val pendingCount: Int get() = pending

    suspend fun <T> run(priority: Int, block: suspend () -> T): T {
        currentCoroutineContext().ensureActive()
        var waiter: Waiter? = null
        var acquired = false
        mutex.withLock {
            if (!running) {
                running = true
                acquired = true
            } else {
                val queued = Waiter(priority, sequence++)
                waiters.add(queued)
                pending = waiters.size
                waiter = queued
            }
        }
        if (!acquired) {
            val queued = waiter ?: error("missing waiter")
            try {
                queued.granted.await()
                acquired = true
                currentCoroutineContext().ensureActive()
            } catch (e: CancellationException) {
                var release = false
                withContext(NonCancellable) {
                    mutex.withLock {
                        queued.cancelled = true
                        if (queued.hasPermit) {
                            acquired = true
                            release = true
                        } else {
                            waiters.remove(queued)
                        }
                        pending = waiters.size
                    }
                }
                if (release || acquired) {
                    releasePermit()
                }
                throw e
            }
        }
        try {
            currentCoroutineContext().ensureActive()
            return block()
        } finally {
            releasePermit()
        }
    }

    private suspend fun releasePermit() {
        val next: Waiter? = withContext(NonCancellable) {
            mutex.withLock {
                var candidate = waiters.poll()
                while (candidate != null && candidate.cancelled) {
                    candidate = waiters.poll()
                }
                if (candidate == null) {
                    running = false
                } else {
                    candidate.hasPermit = true
                }
                pending = waiters.size
                candidate
            }
        }
        next?.granted?.complete(Unit)
    }
}
