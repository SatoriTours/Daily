package com.dailysatori.service.assistant

import android.os.Debug
import android.os.Process
import android.os.SystemClock
import app.cash.sqldelight.db.SqlDriver
import com.dailysatori.service.assistant.data.*
import kotlinx.coroutines.*
import java.io.File

/** Synthetic data only, app_process with AndroidSqliteDriver(name=null). The process must
 * receive an explicit host health acknowledgement between build and single-lane retrieval. */
internal object AssistantPilotDeviceProbe {
    private const val QUESTION = "上次我在日记里说，怎样才能让刚买的鲜花多开几天？"
    private class Clock {
        private val elapsed = SystemClock.elapsedRealtimeNanos()
        private val uptime = System.nanoTime()
        private val cpu = Process.getElapsedCpuTime()

        fun report(stage: String): Long {
            val ns = System.nanoTime() - uptime
            val total = SystemClock.elapsedRealtimeNanos() - elapsed
            println("PILOT $stage ns=$ns elapsedNs=$total cpuMs=${Process.getElapsedCpuTime() - cpu}")
            return ns
        }
    }

    private class Meter {
        var opens = 0
        var closes = 0
        var tokens = 0L
        var jni = 0L
        var infer = 0L
        var calls = 0

        fun open(dir: File): BgeSession {
            val clock = Clock()
            val session = PinnedBge(dir)
            clock.report("open${++opens}")
            return object : BgeSession {
                override fun infer(text: String, query: Boolean): FloatArray {
                    val begin = System.nanoTime()
                    val cpu = Debug.threadCpuTimeNanos()
                    val pieces = session.tokenize(text, query)
                    val mid = Debug.threadCpuTimeNanos()
                    val result = session.runPieces(pieces)
                    tokens += mid - cpu
                    jni += Debug.threadCpuTimeNanos() - mid
                    infer += System.nanoTime() - begin
                    calls++
                    return result
                }
                override fun close() {
                    val release = Clock()
                    session.close()
                    release.report("release${++closes}")
                }
            }
        }

        fun report(stage: String) {
            println("PILOT $stage pssKiB=${Debug.getPss()} nativeKiB=${Debug.getNativeHeapAllocatedSize() / 1024} " +
                "heapKiB=${(Runtime.getRuntime().totalMemory() - Runtime.getRuntime().freeMemory()) / 1024} " +
                "calls=$calls tokenCpu=$tokens jniCpu=$jni inferNs=$infer opens=$opens closes=$closes")
        }
    }

    @JvmStatic fun run(driver: SqlDriver, dir: File, count: Int) = runBlocking<Unit> {
        require(count == 1 || count == 32)
        val meter = Meter()
        val encoder = IdleBgeEncoder(if (count == 1) 550 else 30_000) { meter.open(dir) }
        val index = AssistantLocalVectorIndex.open(driver, PinnedBge.model, encoder)
        val db = AssistantStore(driver)
        try {
            repeat(count) { i ->
                val text = if (i == 0) "瓶插玫瑰延寿：斜剪茎端，清晨换水。" else "图书馆第${i}排的历史书架，周末需要整理目录。"
                db.exec("INSERT INTO diary(id,content,created_at,updated_at) VALUES(?,?,1,1)", i + 1, text)
            }
            val features = AssistantFeatureIndex(driver)
            while (features.processBatch() > 0) { /* bounded synthetic input */ }
            PinnedBge.checkAssets(dir)
            meter.report("before")
            val build = Clock()
            while (index.maintain() > 0) { /* exactly one segment per row */ }
            build.report("build")
            meter.report("built")
            check(meter.calls == count)
            if (count == 1) {
                delay(1200)
                meter.report("idle")
                check(meter.closes == 1)
                check(index.search(QUESTION, setOf("diary")).single().id == "1")
                check(meter.opens == 2)
            } else {
                println("READY")
                System.out.flush()
                if (System.`in`.bufferedReader().readLine() == "GO") measure(driver, index)
            }
        } finally {
            index.releaseOwner()
            encoder.shutdown()
            meter.report("closed")
        }
        check(meter.opens == meter.closes)
    }

    private suspend fun measure(driver: SqlDriver, index: AssistantLocalVectorIndex) {
        val data = AssistantDataGateway(driver)
        val turn = AssistantTurn(1L, "test", "one", 1L, 1750000000000L, "UTC", null, false)
        val plan = checkNotNull(AssistantRetrievalPlan.create(QUESTION, turn))
        val samples = List(20) { i ->
            val clock = Clock()
            val base = plan.collect(data)
            check(base.isEmpty())
            val results = plan.supplement(data, index, QUESTION, base) { true }
            results.forEach { check(it.id == "1" && it.window != null); it.verify(data) }
            clock.report("query=$i hits=${results.size}")
        }.sorted()
        println("PILOT n=20 p50=${samples[9]} p95=${samples[18]}")
    }
}
