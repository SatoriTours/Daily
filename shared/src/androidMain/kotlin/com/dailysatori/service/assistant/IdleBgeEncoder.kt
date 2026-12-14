package com.dailysatori.service.assistant

import com.dailysatori.service.assistant.data.OfflineVectorEncoder
import com.dailysatori.service.assistant.data.VectorInferencePermit
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

internal interface BgeSession : AutoCloseable {
    fun infer(text: String, query: Boolean): FloatArray
}

/** One serial worker owns native state. A timed-out waiter can leave immediately, but neither
 * release nor another inference can overtake a synchronous native call already in flight. */
internal class IdleBgeEncoder(private val idleMs: Long, private val load: () -> BgeSession) : OfflineVectorEncoder {
    // A coroutine mutex serializes calls but lets native allocator arenas accumulate across
    // unrelated IO workers. Confine synchronous operations to one lazily started worker.
    private val worker = ThreadPoolExecutor(0, 1, idleMs + 1000, TimeUnit.MILLISECONDS,
        LinkedBlockingQueue(), { task -> Thread(task, "Daily-BGE").apply { isDaemon = true } }).asCoroutineDispatcher()
    private val scope = CoroutineScope(SupervisorJob() + worker)
    private val shutdownGate = Mutex()
    private var session: BgeSession? = null
    private var expiry: Job? = null
    private var retryAt = 0L
    @Volatile private var closed = false

    override suspend fun encode(text: String, query: Boolean): FloatArray {
        val caller = currentCoroutineContext()
        caller.ensureActive()
        check(!closed)
        val task = scope.async {
            fun verify() {
                ensureActive()
                caller.ensureActive()
                caller[VectorInferencePermit]?.verify()
                caller.ensureActive()
                ensureActive()
                check(!closed)
            }
            check(!closed && System.nanoTime() >= retryAt) { "Offline model unavailable" }
            expiry?.cancel()
            try {
                val current = session ?: run {
                    verify()
                    modelCall(load).also { session = it }
                }
                verify()
                modelCall { current.infer(text, query) }
            } finally {
                if (session != null && !closed) scheduleRelease()
            }
        }
        return try {
            task.await()
        } catch (cancelled: CancellationException) {
            task.cancel()
            currentCoroutineContext().ensureActive()
            error("Offline model closed")
        }
    }

    // Only failures of the model itself count towards backoff, never a revoked input.
    private inline fun <T> modelCall(block: () -> T): T = try {
        block()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: LinkageError) {
        unavailable()
    } catch (_: Exception) {
        unavailable()
    }

    private fun scheduleRelease() {
        // Already on the owner worker; start the delay without another queued task.
        expiry = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            delay(idleMs)
            ensureActive()
            release()
        }
    }

    private fun unavailable(): Nothing {
        retryAt = System.nanoTime() + 30_000_000_000L
        release()
        error("Offline model unavailable")
    }

    private fun release() {
        val current = session
        session = null
        current?.close()
    }

    suspend fun shutdown() = withContext(NonCancellable) {
        shutdownGate.withLock {
            if (closed) return@withLock
            closed = true
            scope.cancel()
            try { withContext(worker) { release() } }
            finally { worker.close() }
        }
    }
}
