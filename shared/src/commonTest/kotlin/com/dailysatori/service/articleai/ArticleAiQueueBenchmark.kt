package com.dailysatori.service.articleai

import com.dailysatori.service.asynctask.AsyncTaskHandlerRegistry
import com.dailysatori.service.asynctask.AsyncTaskRunner
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.measureTimedValue

/**
 * Reproducible baseline/after benchmark for the article reading queue over the production repositories
 * and the in-memory SQLite fixture. No AI service is contacted (the fixture remote answers in memory).
 *
 * Scenarios, each on its own fresh fixture and with explicit before/after assertions:
 *   throughput            intake + enqueue + full drain of [ARTICLES] short bodies
 *   recovery              legacy duplicate wakes plus a real interrupted owner, then production recovery
 *   long bodies           enqueue of [LONG_ARTICLES] synthetic bodies with the [LONG_LENGTHS] distribution
 *   history candidates    one history scan over the same long-body corpus
 *
 * Body re-analysis is reported with two measured numbers per scenario: wall time and the number of
 * executed `article_ai_source` row reads (each `input()` performs exactly one read plus one
 * `analyzeArticleBody` scan; `hasSummary` performs one further read with no scan).
 *
 * Run explicitly; ordinary test runs skip it:
 * ```
 * DAILY_QUEUE_BENCH=1 ./gradlew -Dorg.gradle.java.home=/usr/lib/jvm/java-21-openjdk \
 *   :shared:testDebugUnitTest --tests '*ArticleAiQueueBenchmark'
 * ```
 */
class ArticleAiQueueBenchmark {
    @Test fun enqueueAndBacklogRecoveryBaseline() {
        if (System.getenv(ENV) != "1") {
            println("ArticleAiQueueBenchmark skipped: set " + ENV + "=1 to run")
            return
        }
        val samples = mutableListOf<Sample>()
        repeat(SAMPLES + 1) { index ->
            val sample = runSample(seed = SEED + index)
            if (index > 0) samples += sample
        }
        report("enqueue_article_us_per_item", samples.map { it.enqueueMs }, scale = ARTICLES)
        report("intake_article_insert_and_record_us_per_item", samples.map { it.intakeMs }, scale = ARTICLES)
        report("queue_drain_us_per_job", samples.map { it.drainMs }, scale = ARTICLES)
        reportMs("history_coalescing_ms", samples.map { it.coalescingMs })
        reportMs("run_recovery_and_first_dispatch_ms", samples.map { it.recoveryMs })
        report("enqueue_long_body_us_per_item", samples.map { it.longEnqueueMs }, scale = LONG_ARTICLES)
        reportMs("history_candidates_ms_total", samples.map { it.historyMs })
        reportCounts("body_state_reads_per_enqueue_short", samples.map { it.shortReads }, ARTICLES)
        reportCounts("body_state_reads_per_enqueue_long", samples.map { it.longReads }, LONG_ARTICLES)
        reportCounts("body_state_reads_per_history_candidate", samples.map { it.historyReads },
            samples.first().historyCandidates)
        println(
            "BENCH summary samples=" + SAMPLES + " articles=" + ARTICLES + " long_articles=" + LONG_ARTICLES +
                " long_lengths=" + LONG_LENGTHS.joinToString(",") + " seed=" + SEED +
                " drained=" + samples.map { it.drained }.distinct() +
                " requests=" + samples.map { it.requests }.distinct() +
                " completed=" + samples.map { it.completed }.distinct() +
                " failed_paid=" + samples.map { it.paidState }.distinct() +
                " coalesced_wakes=" + samples.map { it.coalescedWakes }.distinct() +
                " long_bodies=" + samples.map { it.longEnqueued }.distinct() +
                " history_candidates=" + samples.map { it.historyCandidates }.distinct(),
        )
    }

    private fun runSample(seed: Int): Sample {
        val throughput = throughputSample(seed)
        val recovery = recoverySample(seed)
        val long = longBodySample(seed)
        val history = historySample(seed)
        return Sample(
            intakeMs = throughput.intakeMs,
            enqueueMs = throughput.enqueueMs,
            drainMs = throughput.drainMs,
            drained = throughput.drained,
            requests = throughput.requests,
            completed = throughput.completed,
            shortReads = throughput.bodyReads,
            coalescingMs = recovery.coalescingMs,
            recoveryMs = recovery.recoveryMs,
            paidState = recovery.paidState,
            coalescedWakes = recovery.coalescedWakes,
            longEnqueueMs = long.enqueueMs,
            longEnqueued = long.enqueued,
            longReads = long.bodyReads,
            historyMs = history.ms,
            historyCandidates = history.candidates,
            historyReads = history.bodyReads,
        )
    }

    /** Intake, enqueue and drain of [ARTICLES] distinct short reading requests. */
    private fun throughputSample(seed: Int): Throughput {
        var outcome: Throughput? = null
        withArticleAiFixture {
            val order = (1..ARTICLES).shuffled(Random(seed))
            val (ids, intake) = measureTimedValue { order.map { save("bench-" + seed + "-" + it, body(it)) } }
            assertEquals(ARTICLES.toLong(), articleCount(), "the fixture holds exactly the benchmark articles")
            assertEquals(0L, completedJobCount(), "the fixture starts without processed jobs")

            resetCounters()
            val (_, enqueue) = measureTimedValue { ids.forEach { id -> queue.onNewBody(articles.getById(id)!!) } }
            val reads = bodyReads()
            assertEquals(1, pendingWakeIds().size, "one shared wake drives the whole import")
            assertTrue(reads >= ARTICLES, "the counter observes at least one stored-body read per enqueue")

            var jobs = 0
            val (drained, drain) = measureTimedValue {
                while (queuedJobCount() > 0 && jobs < ARTICLES * 2) {
                    tick()
                    jobs++
                }
                completedJobCount()
            }
            assertEquals(ARTICLES.toLong(), drained, "every enqueued reading job reaches a terminal succeeded state")
            assertEquals(0L, queuedJobCount(), "no reading job is left queued")
            assertEquals(ARTICLES, requests.size, "the stub answered exactly one request per article")
            outcome = Throughput(
                intakeMs = intake.inWholeMilliseconds,
                enqueueMs = enqueue.inWholeMilliseconds,
                drainMs = drain.inWholeMilliseconds,
                drained = drained,
                requests = requests.size,
                completed = completedJobCount().toInt(),
                bodyReads = reads,
            )
        }
        return requireNotNull(outcome)
    }

    /** Legacy duplicate history wakes plus a real interrupted owner, then production recovery. */
    private fun recoverySample(seed: Int): Recovery {
        var outcome: Recovery? = null
        withArticleAiFixture {
            val paid = save("recovery-paid-" + seed, body(1))
            queue.onNewBody(articles.getById(paid)!!)
            val wake = pendingWakeIds().single()
            repeat(PENDING) { index ->
                val waiting = save("recovery-waiting-" + seed + "-" + index, body(index + 2))
                queue.onNewBody(articles.getById(waiting)!!)
            }
            assertTrue(tasks.claimForRun(wake, "dead-owner", Long.MAX_VALUE))
            val job = requireNotNull(repo.pick(clock))
            assertEquals(paid, job.article_id)
            repo.begin(job, clock)
            assertEquals("running", jobSnapshot(paid)?.state)
            assertEquals(1L, jobSnapshot(paid)?.requests)
            repeat(LEGACY_WAKES) { tasks.enqueue("article_ai", "{}") }

            val (coalesced, coalescing) = measureTimedValue {
                tasks.markRunningForRetryAfterProcessRestart(1)
                tasks.reconcileArticleAiWakeups()
                pendingWakeIds().size
            }
            assertEquals(1, coalesced, "the legacy duplicate wakes collapse into one pending wake")
            assertEquals("retrying", tasks.getById(wake)?.status, "the dead owner's wake becomes retryable")
            assertFalse(tasks.hasRunningLease(wake, "dead-owner"), "the dead owner's lease is invalid")

            val runner = AsyncTaskRunner(tasks, AsyncTaskHandlerRegistry(listOf(queue)))
            val (paidState, recovery) = measureTimedValue {
                runner.run(wake)
                jobSnapshot(paid)?.state
            }
            assertEquals("failed", paidState, "the interrupted paid request is retired, not replayed")
            val retired = requireNotNull(jobSnapshot(paid))
            assertEquals("interrupted", retired.code)
            assertEquals(1L, retired.requests, "the paid request is not repeated")
            assertEquals(1L, retired.attempts, "no second audit attempt is created")
            assertEquals(1, requests.size, "only the still-queued article reached the stub")
            assertEquals(PENDING.toLong() - 1, queuedJobCount(), "the remaining history work stays queued")
            outcome = Recovery(
                coalescingMs = coalescing.inWholeMilliseconds,
                recoveryMs = recovery.inWholeMilliseconds,
                paidState = paidState,
                coalescedWakes = coalesced,
            )
        }
        return requireNotNull(outcome)
    }

    /** Fixed representative long-body distribution: enqueue of [LONG_ARTICLES] articles. */
    private fun longBodySample(seed: Int): LongEnqueue {
        var outcome: LongEnqueue? = null
        withArticleAiFixture {
            val ids = (0 until LONG_ARTICLES).map { index ->
                val length = LONG_LENGTHS[index % LONG_LENGTHS.size]
                save("bench-long-" + seed + "-" + index, longBody(index, length))
            }
            assertEquals(LONG_ARTICLES.toLong(), articleCount())
            resetCounters()
            val (_, enqueue) = measureTimedValue { ids.forEach { id -> queue.onNewBody(articles.getById(id)!!) } }
            val reads = bodyReads()
            assertEquals(1, pendingWakeIds().size, "one shared wake drives the long-body import")
            assertEquals(LONG_ARTICLES.toLong(), queuedJobCount(), "every long body is queued once")
            outcome = LongEnqueue(
                enqueueMs = enqueue.inWholeMilliseconds,
                enqueued = LONG_ARTICLES,
                bodyReads = reads,
            )
        }
        return requireNotNull(outcome)
    }

    /** One history scan over the same long-body corpus, measured before any reading job exists. */
    private fun historySample(seed: Int): HistoryScan {
        var outcome: HistoryScan? = null
        withArticleAiFixture {
            (0 until LONG_ARTICLES).forEach { index ->
                val length = LONG_LENGTHS[index % LONG_LENGTHS.size]
                save("bench-history-" + seed + "-" + index, longBody(index, length))
            }
            resetCounters()
            val (candidates, elapsed) = measureTimedValue { repo.historyCandidates() }
            val reads = bodyReads()
            assertTrue(candidates.isNotEmpty(), "the long corpus is made of history candidates")
            assertEquals(LONG_ARTICLES, candidates.size)
            assertEquals(0L, queuedJobCount(), "a history scan only plans, it never enqueues")
            outcome = HistoryScan(
                ms = elapsed.inWholeMilliseconds,
                candidates = candidates.size,
                bodyReads = reads,
            )
        }
        return requireNotNull(outcome)
    }

    private fun body(index: Int): String =
        "Reproducible English benchmark body number " + index + " describes one imported news paragraph. " +
            "It is long enough to look like prose and stable across runs."

    private fun longBody(index: Int, length: Int): String {
        val sentence = "Synthetic English benchmark sentence number " + index +
            " describes a fixed article used to measure body analysis cost across runs. "
        return buildString(length + sentence.length) {
            while (this.length < length) append(sentence)
        }.take(length)
    }

    private fun report(name: String, values: List<Long>, scale: Int = 1) {
        val sorted = values.sorted()
        fun per(value: Long) = if (scale == 1) value else value * 1000 / scale
        println(
            "BENCH " + name + " median=" + per(sorted[sorted.size / 2]) + " min=" + per(sorted.first()) +
                " max=" + per(sorted.last()) + " total_millis=" + values,
        )
    }

    private fun reportMs(name: String, values: List<Long>) {
        val sorted = values.sorted()
        println(
            "BENCH " + name + " median=" + sorted[sorted.size / 2] + " min=" + sorted.first() +
                " max=" + sorted.last() + " millis_all=" + values,
        )
    }

    /** Counts are deterministic integers; per_item_milli = 1000 * reads / items. */
    private fun reportCounts(name: String, totals: List<Int>, scale: Int) {
        val sorted = totals.sorted()
        val median = sorted[sorted.size / 2]
        println(
            "BENCH " + name + " median_total=" + median + " min=" + sorted.first() + " max=" + sorted.last() +
                " per_item_milli=" + (median * 1000 / scale) + " scale=" + scale + " totals=" + totals,
        )
    }

    private data class Throughput(
        val intakeMs: Long,
        val enqueueMs: Long,
        val drainMs: Long,
        val drained: Long,
        val requests: Int,
        val completed: Int,
        val bodyReads: Int,
    )

    private data class Recovery(
        val coalescingMs: Long,
        val recoveryMs: Long,
        val paidState: String?,
        val coalescedWakes: Int,
    )

    private data class LongEnqueue(val enqueueMs: Long, val enqueued: Int, val bodyReads: Int)

    private data class HistoryScan(val ms: Long, val candidates: Int, val bodyReads: Int)

    private data class Sample(
        val intakeMs: Long,
        val enqueueMs: Long,
        val drainMs: Long,
        val drained: Long,
        val requests: Int,
        val completed: Int,
        val shortReads: Int,
        val coalescingMs: Long,
        val recoveryMs: Long,
        val paidState: String?,
        val coalescedWakes: Int,
        val longEnqueueMs: Long,
        val longEnqueued: Int,
        val longReads: Int,
        val historyMs: Long,
        val historyCandidates: Int,
        val historyReads: Int,
    )

    private companion object {
        const val ENV = "DAILY_QUEUE_BENCH"
        const val SEED = 20261204
        const val SAMPLES = 5
        const val ARTICLES = 200
        const val LEGACY_WAKES = 500
        const val PENDING = 20
        const val LONG_ARTICLES = 24
        val LONG_LENGTHS = intArrayOf(8_192, 24_576, 65_536, 131_072)
    }
}
