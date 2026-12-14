package com.dailysatori.service.assistant

import kotlinx.coroutines.*
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.*

class AssistantBgeLifecycleTest {
    @Test fun nativeSessionUsesTheSameWorkerForLoadRunAndRelease() = runBlocking<Unit> {
        val threads = java.util.concurrent.ConcurrentHashMap.newKeySet<Long>()
        fun record() { threads.add(Thread.currentThread().id) }
        val encoder = IdleBgeEncoder(1000) {
            record()
            object : BgeSession {
                override fun infer(text: String, query: Boolean): FloatArray {
                    record()
                    return floatArrayOf(1f)
                }
                override fun close() = record()
            }
        }
        try {
            coroutineScope { repeat(24) { launch(Dispatchers.Default) { encoder.encode("样本", true) } } }
        } finally { encoder.shutdown() }
        assertEquals(1, threads.size)
    }

    @Test fun lazySerializedIdleReloadAndShutdown() = runBlocking<Unit> {
        val loads = AtomicInteger()
        val releases = AtomicInteger()
        val active = AtomicInteger()
        val encoder = IdleBgeEncoder(100) {
            loads.incrementAndGet()
            object : BgeSession {
                override fun infer(text: String, query: Boolean): FloatArray {
                    check(active.incrementAndGet() == 1)
                    Thread.sleep(15)
                    active.decrementAndGet()
                    return floatArrayOf(1f)
                }
                override fun close() {
                    check(active.get() == 0)
                    releases.incrementAndGet()
                }
            }
        }
        assertEquals(0, loads.get())
        coroutineScope { repeat(4) { launch { encoder.encode("输入", true) } } }
        assertEquals(1, loads.get())
        withTimeout(3000) { while (releases.get() == 0) delay(50) }
        encoder.encode("重开", false)
        assertEquals(2, loads.get())
        encoder.shutdown()
        encoder.shutdown()
        assertEquals(2, releases.get())
        assertFailsWith<IllegalStateException> { encoder.encode("禁止重开", true) }
    }

    @Test fun failureCoolsDownInsteadOfReopeningEveryQuery() = runBlocking<Unit> {
        val attempts = AtomicInteger()
        val encoder = IdleBgeEncoder(200) { attempts.incrementAndGet(); throw UnsatisfiedLinkError("missing") }
        repeat(4) { assertFailsWith<IllegalStateException> { encoder.encode("输入", true) } }
        assertEquals(1, attempts.get())
        encoder.shutdown()
    }

    @Test fun closeCannotFreeAnActiveNativeCallEvenWhenTheCallerCancels() = runBlocking<Unit> {
        val started = CompletableDeferred<Unit>()
        val finish = CountDownLatch(1)
        val released = AtomicInteger()
        val encoder = IdleBgeEncoder(100) {
            object : BgeSession {
                override fun infer(text: String, query: Boolean): FloatArray {
                    started.complete(Unit)
                    check(finish.await(3, TimeUnit.SECONDS))
                    return floatArrayOf(1f)
                }
                override fun close() { released.incrementAndGet() }
            }
        }
        val task = async(Dispatchers.Default) { encoder.encode("取消", true) }
        withTimeout(2000) { started.await() }
        task.cancel()
        val close = launch { encoder.shutdown() }
        delay(150)
        assertEquals(0, released.get())
        finish.countDown()
        joinAll(close, task)
        assertTrue(task.isCancelled)
        assertEquals(1, released.get())
    }
}
