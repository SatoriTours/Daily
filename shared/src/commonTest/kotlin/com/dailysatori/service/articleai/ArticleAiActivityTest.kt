package com.dailysatori.service.articleai

import com.dailysatori.data.repository.ArticleAiActivity
import com.dailysatori.data.repository.ArticleAiRepository
import kotlinx.coroutines.CompletableDeferred
import com.dailysatori.service.asynctask.AsyncTaskHandlerRegistry
import com.dailysatori.service.asynctask.AsyncTaskRunner
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.util.concurrent.Executors
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Focused evidence for one queue snapshot: retained jobs vs jobs schedulable under the live history
 * switch and real inputs. The same long-lived subscription must see the switch open/close/open, and a
 * fresh subscription must agree with it.
 */
class ArticleAiActivityTest {

    @Test
    fun anIdleQueueShowsNoActivityAndASharedWakeAloneIsNotReadingWork() = withArticleAiFixture {
        assertNull(queue.activity(), "an empty queue must leave the activity surface")
        tasks.enqueueArticleAiWakeup()
        assertNull(queue.activity(), "the shared wake row alone is not an article being processed")
    }

    @Test
    fun queuedJobsAndPaidRetriesAreReportedAsRetainedAndSchedulable() = withArticleAiFixture {
        val first = save("first", "This English article is waiting for its first request.")
        val retry = save("retry", "This English article already spent a request and waits for its retry time.")
        queue.onNewBody(articles.getById(first)!!)
        queue.onNewBody(articles.getById(retry)!!)
        driver.execute(null, "UPDATE article_ai_job SET requests=1, not_before=123456 WHERE article_id=" + retry, 0)

        val activity = assertNotNull(queue.activity())
        assertEquals(2, activity.retainedQueued)
        assertEquals(2, activity.schedulableQueued)
        assertEquals(1, activity.retrying)
        assertTrue(activity.hasWork)
        assertNull(activity.runningArticleId, "nothing is running before the first claim")
        assertEquals(0L, activity.nextAtMs, "the earliest schedulable job is due now")
    }

    @Test
    fun theCurrentArticleComesFromTheRunningJobAndAVanishedTitleIsNotInvented() = withArticleAiFixture {
        val id = save("running", "This English article is being processed.")
        queue.onNewBody(articles.getById(id)!!)
        driver.execute(null, "UPDATE article_ai_job SET state='running' WHERE article_id=" + id, 0)

        val activity = assertNotNull(queue.activity())
        assertEquals(id, activity.runningArticleId)
        assertEquals("English article title for the fixture", activity.runningTitle)
        assertEquals(0, activity.retainedQueued)

        driver.execute(null, "DELETE FROM article WHERE id=" + id, 0)
        val orphaned = assertNotNull(queue.activity())
        assertEquals(id, orphaned.runningArticleId)
        assertNull(orphaned.runningTitle, "a missing article row must degrade to an unknown title, not a fake one")
    }

    @Test
    fun aPauseFlagWithoutQueuedWorkIsIdleInsteadOfStandingActivity() = withArticleAiFixture {
        repo.block("configuration")
        assertNull(queue.activity(), "a lingering pause flag alone must not keep the activity on screen")
    }

    @Test
    fun aSucceededWakeNeverHidesAPerArticleFailure() = withArticleAiFixture {
        val id = save("failed", "This English article really failed after a paid request.")
        queue.onNewBody(articles.getById(id)!!)
        val job = assertNotNull(repo.pick(0))
        repo.finish(job, "failed", "http_500")
        assertEquals(1, repo.failures(10).size)
        assertEquals(id, repo.failures(10).single().articleId)

        val wake = tasks.enqueueArticleAiWakeup()
        tasks.finishSuccess(wake, "{}")
        assertNull(queue.activity(), "the wake finishing does not create queue activity")
        assertEquals(1, repo.failureCount(), "the wake succeeding must not hide the failed article")
    }

    @Test
    fun observingFailuresKeepsArticleBodyReadsOffTheCollectorThread() = withArticleAiFixture {
        val id = save("failed", "This English article really failed after a paid request.")
        queue.onNewBody(articles.getById(id)!!)
        val failed = assertNotNull(repo.pick(0))
        repo.finish(failed, "failed", "http_500")
        resetCounters()
        val collectorName = "taskcenter-collector"
        val executor = Executors.newSingleThreadExecutor { runnable -> Thread(runnable, collectorName) }
        try {
            val failures = withContext(executor.asCoroutineDispatcher()) {
                repo.observeFailures(10).first()
            }
            assertEquals(1, failures.size)
            val threads = bodyReadThreads()
            assertTrue(threads.isNotEmpty(), "the failure check must read the article body")
            assertTrue(
                threads.none { it.startsWith(collectorName) },
                "article failure reads must run off the collector thread, ran on: $threads",
            )
        } finally {
            executor.shutdownNow()
        }
    }

    @Test
    fun aNewerJobForTheSameArticleSupersedesTheOldFailure() = withArticleAiFixture {
        val id = save("retried", "This English article failed once and was queued again.")
        val article = articles.getById(id)!!
        queue.onNewBody(article)
        val failed = assertNotNull(repo.pick(0))
        repo.finish(failed, "failed", "http_500")
        assertEquals(1, repo.failures(10).size)

        assertNotNull(repo.enqueue(article, ArticleAiMode.SUMMARY, ArticleAiRepository.MANUAL))
        assertTrue(repo.failures(10).isEmpty(), "the newer attempt is the one the user should see")
        assertEquals(0, repo.failureCount())
    }

    @Test
    fun cancellingAfterTheFirstSegmentStopsFurtherAndSummaryRequests() = withArticleAiFixture {
        val body = (1..2_000).joinToString(" ") { "Sentence number " + it + " is long enough to split." }
        val limits = articleModelLimits("test")
        val planned = assertNotNull(articleReadingInputs(body, ArticleAiMode.BOTH, limits))
        assertTrue(planned.size > 1, "fixture must really need several sections")

        val id = save("segmented", body)
        val other = tasks.enqueue("save_article", "{}")
        queue.onNewBody(articles.getById(id)!!)
        val wake = assertNotNull(tasks.runnableTasksByType("article_ai", Long.MAX_VALUE).singleOrNull())

        coroutineScope {
            val started = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            beforeResponse = { started.complete(Unit); release.await() }
            val runner = AsyncTaskRunner(tasks, AsyncTaskHandlerRegistry(listOf(queue)))
            val run = async(Dispatchers.Default) { runner.run(wake.id) }
            withTimeout(10_000) { started.await() }
            assertEquals(1, requests.size, "the first section is really sent before cancellation")

            tasks.cancelActive(wake.id, 10_000)
            release.complete(Unit)
            runCatching { withTimeout(10_000) { run.await() } }
        }

        assertEquals(1, requests.size, "no later section and no summary request after the loss")
        assertEquals("failed", view(id).jobState)
        assertEquals("interrupted", view(id).error)
        assertNull(view(id).summary)
        assertNull(view(id).translation)
        assertEquals(0L, queuedJobCount(), "the already-sent section is never retried automatically")
        assertEquals("cancelled", tasks.getById(wake.id)?.status)
        assertEquals("queued", tasks.getById(other)?.status, "other targets stay untouched")
    }

    @Test
    fun theSameSubscriptionSeesHistoryOpenCloseOpenAndAFreshReadAgrees() = withArticleAiFixture {
        val normal = save("normal", "This English article is normal queue work.")
        queue.onNewBody(articles.getById(normal)!!)
        val historyOne = save("history-one", "This English article is older history work.")
        val historyTwo = save("history-two", "This other English article is older history work.")
        repo.enqueue(articles.getById(historyOne)!!, null, ArticleAiRepository.HISTORY_PRIORITY)
        repo.enqueue(articles.getById(historyTwo)!!, null, ArticleAiRepository.HISTORY_PRIORITY)

        coroutineScope {
            val channel = Channel<ArticleAiActivity?>(Channel.UNLIMITED)
            val collector = launch(Dispatchers.Default) { repo.observeActivity().collect { channel.send(it) } }
            suspend fun awaitActivity(predicate: (ArticleAiActivity?) -> Boolean): ArticleAiActivity? =
                withTimeout(10_000) {
                    var found: ArticleAiActivity? = null
                    while (found == null) {
                        val value = channel.receive()
                        if (predicate(value)) found = value
                    }
                    found
                }
            try {
                val initial = assertNotNull(awaitActivity { it != null })
                assertEquals(3, initial.retainedQueued)
                assertEquals(1, initial.schedulableQueued)
                assertEquals(2, initial.historyQueued)

                repo.setHistoryEnabled(true)
                val opened = assertNotNull(awaitActivity { it?.schedulableQueued == 3 })
                assertEquals(3, opened.retainedQueued)

                repo.setHistoryEnabled(false)
                val closed = assertNotNull(awaitActivity { it?.schedulableQueued == 1 })
                assertEquals(3, closed.retainedQueued)

                repo.setHistoryEnabled(true)
                assertNotNull(awaitActivity { it?.schedulableQueued == 3 })

                val fresh = assertNotNull(withTimeout(10_000) { repo.observeActivity().first { it != null } })
                assertEquals(3, fresh.schedulableQueued, "re-entering the page must agree with the live switch")
                assertEquals(3, fresh.retainedQueued)
            } finally {
                collector.cancel()
            }
        }
    }

    @Test
    fun historyOnlyPausedIsRetainedWithoutAnExecutableTime() = withArticleAiFixture {
        val one = save("history-only-one", "This English article is history work.")
        val two = save("history-only-two", "This other English article is history work.")
        repo.enqueue(articles.getById(one)!!, null, ArticleAiRepository.HISTORY_PRIORITY)
        repo.enqueue(articles.getById(two)!!, null, ArticleAiRepository.HISTORY_PRIORITY)

        val activity = assertNotNull(queue.activity())
        assertEquals(2, activity.retainedQueued)
        assertEquals(0, activity.schedulableQueued)
        assertEquals(2, activity.historyQueued)
        assertTrue(activity.historyOnly)
        assertNull(activity.nextAtMs)
    }

    @Test
    fun aRunnableNormalArticleIsNotHiddenByParkedHistoryWork() = withArticleAiFixture {
        val normal = save("normal-mixed", "This English article is normal queue work.")
        queue.onNewBody(articles.getById(normal)!!)
        val history = save("history-mixed", "This English article is history work.")
        repo.enqueue(articles.getById(history)!!, null, ArticleAiRepository.HISTORY_PRIORITY)

        val activity = assertNotNull(queue.activity())
        assertEquals(2, activity.retainedQueued)
        assertEquals(1, activity.schedulableQueued)
        assertEquals(1, activity.historyQueued)
        assertEquals("", activity.blocked)
    }

    @Test
    fun jobHistoryReportsRealArticleOutcomesIndependentOfASucceededWake() = withArticleAiFixture {
        val ok = save("history-ok", "This English article finished its reading request.")
        queue.onNewBody(articles.getById(ok)!!)
        val okJob = assertNotNull(repo.pick(0))
        val okAttempt = repo.begin(okJob, 123)
        repo.audit(okAttempt, "succeeded")
        repo.finish(okJob, "succeeded")

        val bad = save("history-bad", "This English article failed its reading request.")
        queue.onNewBody(articles.getById(bad)!!)
        val badJob = assertNotNull(repo.pick(0))
        repo.begin(badJob, 456)
        repo.finish(badJob, "failed", "http_500")

        tasks.enqueueArticleAiWakeup().let { tasks.finishSuccess(it, "{}") }

        val history = repo.jobHistory(null, null, 10)
        assertEquals(2, history.size, "a wake success is never used as an article record")
        val succeeded = history.single { it.articleId == ok }
        assertEquals("succeeded", succeeded.state)
        assertEquals(1L, succeeded.requests, "begin() counts the real request")
        assertEquals(123L, succeeded.atMs)
        val failed = history.single { it.articleId == bad }
        assertEquals("failed", failed.state)
        assertEquals("http_500", failed.code)
        assertEquals(1L, failed.requests)
        assertEquals(456L, failed.atMs)

        assertEquals(1L, repo.jobHistoryCount(setOf("failed"), null))
        assertEquals(1, repo.jobHistory(setOf("failed"), null, 10).size)
        assertEquals(0, repo.jobHistory(setOf("obsolete"), null, 10).size)
    }

    @Test
    fun missingStoredInputIsRetainedButNotSchedulable() = withArticleAiFixture {
        val id = save("missing-input", "This English article lost its stored input snapshot.")
        queue.onNewBody(articles.getById(id)!!)
        driver.execute(null, "DELETE FROM article_ai_source WHERE article_id=" + id, 0)

        val activity = assertNotNull(queue.activity())
        assertEquals(1, activity.retainedQueued)
        assertEquals(0, activity.schedulableQueued)
        assertNull(activity.nextAtMs)
    }
}
