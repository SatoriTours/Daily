package com.dailysatori.service.articleai

import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import com.dailysatori.config.DatabaseConfig
import com.dailysatori.config.SettingKeys
import com.dailysatori.data.repository.*
import com.dailysatori.service.ai.AiHttpFailure
import com.dailysatori.service.asynctask.AsyncTaskHandlerRegistry
import com.dailysatori.service.asynctask.AsyncTaskProgressReporter
import com.dailysatori.service.asynctask.AsyncTaskRunner
import com.dailysatori.service.asynctask.AsyncTaskRunOutcome
import com.dailysatori.service.migration.DatabaseMigration
import com.dailysatori.service.remotenews.RemoteArticle
import com.dailysatori.shared.db.Ai_config
import com.dailysatori.shared.db.DailySatoriDatabase
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.*
import kotlin.test.*

private const val KIDO_TITLE = "Introducing kido, a sub-second macOS micro-VM runtime"
private val KIDO_PREVIEW = """
Introducing kido, a sub-second macOS micro-VM runtime that runs unmodified Linux binaries on Apple silicon. Each machine boots in well under a second and stays isolated from the host.

kido talks to Apple's Virtualization framework directly instead of shipping a custom hypervisor. A small CLI starts, pauses and snapshots machines, and everything runs locally.

The project is open source, with API documentation and examples at https://github.com/example/kido.
""".trimIndent()
private fun chineseTitleFor(title: String) = "中文标题：" + title.take(6)

class ArticleAiQueueTest {
    @Test fun exhaustedWakePausesRequestsUntilExplicitResume() = withFixture {
        val id = save("exhausted", "This queued English article has not been sent to AI.")
        queue.onNewBody(articles.getById(id)!!)
        val wake = tasks.runnableTasksByType("article_ai", Long.MAX_VALUE).single()
        driver.execute(null, "UPDATE async_task SET attempt_count=max_attempts WHERE id=${wake.id}", 0)

        val runner = AsyncTaskRunner(tasks, AsyncTaskHandlerRegistry(listOf(queue)))
        assertEquals(AsyncTaskRunOutcome.Failed, runner.run(wake.id))
        assertEquals("queued", view(id).jobState)
        assertTrue(queue.historyStatus().blocked.isNotEmpty())
        assertTrue(requests.isEmpty())
        repeat(3) { tasks.reconcileArticleAiWakeups() }
        assertEquals(0L, tasks.observeTaskOverview(0).first().activeCount)

        queue.resume()
        val resumed = tasks.runnableTasksByType("article_ai", Long.MAX_VALUE).single()
        assertNotEquals(wake.id, resumed.id)
        assertEquals(AsyncTaskRunOutcome.Succeeded, runner.run(resumed.id))
        assertEquals(1, requests.size)
        assertNotNull(view(id).translation)
    }

    @Test fun startupWithQueuedJobsButNoWakePausesWithoutSilentlyReplaying() = withFixture {
        val id = save("orphan", "This English article is stored with an old orphaned request.")
        val interrupted = save("interrupted", "This different English article had already started a paid request.")
        queue.onNewBody(articles.getById(id)!!)
        queue.onNewBody(articles.getById(interrupted)!!)
        driver.execute(null, "UPDATE article_ai_job SET state='running', requests=1 WHERE article_id=$interrupted", 0)
        driver.execute(null, "DELETE FROM async_task", 0)

        repeat(3) { tasks.reconcileArticleAiWakeups() }
        assertTrue(view(id).blocked.isNotEmpty())
        assertEquals("queued", view(id).jobState)
        assertEquals("failed", view(interrupted).jobState)
        assertEquals(0L, tasks.observeTaskOverview(0).first().activeCount)

        queue.resume()
        assertEquals(1L, tasks.observeTaskOverview(0).first().activeCount)
        val resumed = tasks.runnableTasksByType("article_ai", Long.MAX_VALUE).single()
        val runner = AsyncTaskRunner(tasks, AsyncTaskHandlerRegistry(listOf(queue)))
        assertEquals(AsyncTaskRunOutcome.Succeeded, runner.run(resumed.id))
        assertEquals(1, requests.size)
        assertNull(view(interrupted).translation)
    }

    @Test fun startupRetiresAnExhaustedPlaceholderInsteadOfSpendingANewBudget() = withFixture {
        val id = save("legacy-budget", "The legacy article is queued, but its task has no retry budget left.")
        queue.onNewBody(articles.getById(id)!!)
        val wake = tasks.runnableTasksByType("article_ai", Long.MAX_VALUE).single()
        driver.execute(null, "UPDATE async_task SET attempt_count=max_attempts WHERE id=${wake.id}", 0)

        repeat(3) { tasks.reconcileArticleAiWakeups() }
        assertEquals("failed", tasks.getById(wake.id)?.status)
        assertEquals("retry_budget_exhausted", tasks.getById(wake.id)?.last_error_code)
        assertTrue(view(id).blocked.isNotEmpty())
        assertEquals(0L, tasks.observeTaskOverview(0).first().activeCount)
        assertTrue(requests.isEmpty())
    }

    @Test fun cancellingLastWakePausesWithoutConsumingOrRestartingRequests() = withFixture {
        val id = save("cancelled-wake", "This English article should wait for an explicit resume.")
        queue.onNewBody(articles.getById(id)!!)
        val wake = tasks.runnableTasksByType("article_ai", Long.MAX_VALUE).single()
        tasks.cancelActive(wake.id, 1)
        assertTrue(view(id).blocked.isNotEmpty())
        assertEquals("queued", view(id).jobState)

        tasks.reconcileArticleAiWakeups()
        queue.resumeHistory()
        val later = save("after-cancel", "This later English article must also wait for manual resume.")
        queue.onNewBody(articles.getById(later)!!)
        assertEquals(0L, tasks.observeTaskOverview(0).first().activeCount)
        assertTrue(requests.isEmpty())

        queue.resume()
        assertTrue(view(id).blocked.isEmpty())
        assertEquals(1L, tasks.observeTaskOverview(0).first().activeCount)
    }

    @Test fun exhaustedWakeDoesNotPauseWhenAnotherWakeCanRun() = withFixture {
        val id = save("handoff-budget", "This English text should run under the remaining wake.")
        queue.onNewBody(articles.getById(id)!!)
        val wake = tasks.runnableTasksByType("article_ai", Long.MAX_VALUE).single()
        val survivor = tasks.enqueue("article_ai", "{}")
        driver.execute(null, "UPDATE async_task SET attempt_count=max_attempts WHERE id=${wake.id}", 0)

        val runner = AsyncTaskRunner(tasks, AsyncTaskHandlerRegistry(listOf(queue)))
        assertEquals(AsyncTaskRunOutcome.Failed, runner.run(wake.id))
        assertTrue(view(id).blocked.isEmpty())
        assertEquals(AsyncTaskRunOutcome.Succeeded, runner.run(survivor))
        assertNotNull(view(id).translation)
    }

    @Test fun cancellingAnOwnedWakeNeverReplaysItsAlreadySentRequest() = withFixture {
        val paid = save("paid-cancel", "This English article was sent to the AI provider.")
        val pending = save("pending-cancel", "This other English article has not yet been sent.")
        listOf(paid, pending).forEach { queue.onNewBody(articles.getById(it)!!) }
        val wake = tasks.runnableTasksByType("article_ai", Long.MAX_VALUE).single()
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        beforeResponse = { started.complete(Unit); release.await() }
        val runner = AsyncTaskRunner(tasks, AsyncTaskHandlerRegistry(listOf(queue)))

        kotlinx.coroutines.coroutineScope {
            val execution = async { runner.run(wake.id) }
            withTimeout(5_000) { started.await() }
            try {
                tasks.cancelActive(wake.id, 1)
                assertEquals("failed", view(paid).jobState)
                assertEquals("queued", view(pending).jobState)
                assertTrue(view(pending).blocked.isNotEmpty())
            } finally {
                release.complete(Unit)
            }
            assertEquals(AsyncTaskRunOutcome.Skipped, execution.await())
        }
        beforeResponse = {}
        queue.resume()
        val resumed = tasks.runnableTasksByType("article_ai", Long.MAX_VALUE).single()
        assertEquals(AsyncTaskRunOutcome.Succeeded, runner.run(resumed.id))
        assertEquals(2, requests.size)
        assertNull(view(paid).translation)
        assertNotNull(view(pending).translation)
    }

    @Test fun cancellationAndStartupLeaveAnExistingConfigurationPauseIntact() = withFixture {
        val id = save("configuration-pause", "This English article is queued while credentials need attention.")
        queue.onNewBody(articles.getById(id)!!)
        val wake = tasks.runnableTasksByType("article_ai", Long.MAX_VALUE).single()
        settings.upsert("article_ai_blocked", "configuration")

        tasks.cancelActiveSnapshot(tasks.activeCancellationSnapshot(), 1)
        repeat(3) { tasks.reconcileArticleAiWakeups() }
        assertEquals("cancelled", tasks.getById(wake.id)?.status)
        assertEquals("configuration", view(id).blocked)
        assertEquals("queued", view(id).jobState)
        assertEquals(0L, tasks.observeTaskOverview(0).first().activeCount)
    }

    @Test fun bulkCancellingAnOlderWakeLeavesNewlyEnqueuedWorkAbleToRun() = withFixture {
        val old = tasks.enqueueArticleAiWakeup()
        assertTrue(tasks.claimForRun(old, "running", Long.MAX_VALUE))
        val snapshot = tasks.activeCancellationSnapshot()
        val id = save("post-preview", "This English article was queued after the cancellation preview.")
        queue.onNewBody(articles.getById(id)!!)
        val newer = tasks.runnableTasksByType("article_ai", Long.MAX_VALUE).single()
        tasks.cancelActiveSnapshot(snapshot, 1)
        tasks.reconcileArticleAiWakeups()
        assertEquals("cancelled", tasks.getById(old)?.status)
        assertTrue(view(id).blocked.isEmpty())

        val runner = AsyncTaskRunner(tasks, AsyncTaskHandlerRegistry(listOf(queue)))
        assertEquals(AsyncTaskRunOutcome.Succeeded, runner.run(newer.id))
        assertNotNull(view(id).translation)
    }

    @Test fun importingDistinctArticlesSharesOneWakeWithoutLosingJobs() = withFixture {
        val ids = (1..3).map { save("bulk-$it", "This is distinct imported text in English number $it.") }
        ids.forEach { queue.onNewBody(articles.getById(it)!!) }
        assertEquals(1L, tasks.observeTaskOverview(0).first().activeCount)
        val wake = tasks.runnableTasksByType("article_ai", Long.MAX_VALUE).single()

        val runner = AsyncTaskRunner(tasks, AsyncTaskHandlerRegistry(listOf(queue)))
        repeat(ids.size) {
            runner.run(wake.id)
            driver.execute(null, "UPDATE async_task SET run_after_ms=0 WHERE id=${wake.id}", 0)
        }
        assertEquals("succeeded", tasks.getById(wake.id)?.status)
        ids.forEach { assertNotNull(view(it).translation) }
        assertEquals(0L, tasks.observeTaskOverview(0).first().activeCount)
    }

    @Test fun intentDuringAnOwnedWakeLeavesOnlyOneFollowUp() = withFixture {
        val first = save("first-wake", "This is the first article to read in English.")
        queue.onNewBody(articles.getById(first)!!)
        val wake = tasks.runnableTasksByType("article_ai", Long.MAX_VALUE).single()
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        beforeResponse = { started.complete(Unit); release.await() }
        val runner = AsyncTaskRunner(tasks, AsyncTaskHandlerRegistry(listOf(queue)))
        kotlinx.coroutines.coroutineScope {
            val execution = async { runner.run(wake.id) }
            started.await()
            try {
                (1..3).forEach {
                    val next = save("during-$it", "There is another distinct article to read in English, number $it.")
                    queue.onNewBody(articles.getById(next)!!)
                }
                assertEquals(2L, tasks.observeTaskOverview(0).first().activeCount)
                assertEquals("running", tasks.getById(wake.id)?.status)
            } finally {
                release.complete(Unit)
            }
            assertEquals(AsyncTaskRunOutcome.RetryScheduled, execution.await())
        }
    }

    @Test fun legacyWakeBacklogCollapsesWithoutChangingLiveOrIndependentTasks() = withFixture {
        val live = tasks.enqueue("article_ai", "{}")
        assertTrue(tasks.claimForRun(live, "live", Long.MAX_VALUE))
        val redundant = List(502) { tasks.enqueue("article_ai", "{}") }
        val independent = tasks.enqueue("remote_article_sync", """{"sourceId":12}""", "manual-sync-12")
        val otherPayload = tasks.enqueue("article_ai", """{"intent":7}""", "independent-intent")
        val article = save("legacy", "This legacy article is a distinct text in English.")
        assertEquals(505L, tasks.observeTaskOverview(0).first().activeCount)

        queue.onNewBody(articles.getById(article)!!)
        queue.resume()
        assertEquals(4L, tasks.observeTaskOverview(0).first().activeCount)
        assertTrue(tasks.hasRunningLease(live, "live"))
        assertTrue(queue.historyStatus().blocked.isEmpty())
        assertEquals("queued", tasks.getById(independent)?.status)
        assertEquals("queued", tasks.getById(otherPayload)?.status)
        assertEquals(501, redundant.count { tasks.getById(it)?.status == "cancelled" })

        tasks.markRunningForRetryAfterProcessRestart(1)
        queue.resume()
        queue.resume()
        assertEquals(3L, tasks.observeTaskOverview(0).first().activeCount)
        val runner = AsyncTaskRunner(tasks, AsyncTaskHandlerRegistry(listOf(queue)))
        assertEquals(AsyncTaskRunOutcome.Succeeded, runner.run(live))
        assertNotNull(view(article).translation)
        assertEquals(2L, tasks.observeTaskOverview(0).first().activeCount)
    }

    @Test fun confirmedSummaryReplacesQueuedTranslationEvenAfterManualPromotion() = withFixture {
        val id = save("force", "A trusted article in English.", "这是已经核验的来源摘要。")
        queue.onNewBody(articles.getById(id)!!)
        queue.manual(id)
        queue.manual(id, ArticleAiMode.SUMMARY, redo = true)
        queue.manual(id, ArticleAiMode.SUMMARY, redo = true)
        tick()
        tick()
        assertEquals(listOf(ArticleAiMode.SUMMARY), requests.map { it.first })
    }

    @Test fun compatibleRunningIntentCoalescesAndMissingFieldFollowsOnce() = withFixture {
        val id = save("force-running", "A trusted article in English.", "这是已经核验的来源摘要。")
        queue.manual(id)
        beforeResponse = {
            queue.manual(id, ArticleAiMode.TRANSLATION, redo = true)
            queue.manual(id, ArticleAiMode.BOTH, redo = true)
            queue.manual(id, ArticleAiMode.BOTH, redo = true)
        }
        tick()
        beforeResponse = {}
        tick()
        tick()
        assertEquals(listOf(ArticleAiMode.TRANSLATION, ArticleAiMode.SUMMARY), requests.map { it.first })
    }

    @Test fun intentChangedAfterWorkerSelectedJobButBeforeRequestUsesLatestMode() = withFixture {
        val id = save("selected", "A trusted article in English.", "这是已经核验的来源摘要。")
        queue.onNewBody(articles.getById(id)!!)
        tick { queue.manual(id, ArticleAiMode.SUMMARY, redo = true) }
        assertEquals(ArticleAiMode.SUMMARY, requests.single().first)
    }

    @Test fun prioritizesManualAndKeepsOnePaidRequestAcrossSources() = withFixture {
        val history = save("history", "This history is yet to be processed.")
        val news = save("new", "This recent article is written in English.")
        val duplicate = save("dup", "This recent article is written in English.\n")
        assertEquals(2, queue.historyStatus().pending)
        assertTrue(requests.isEmpty())
        queue.startHistory()
        queue.pauseHistory()
        queue.manual(duplicate)
        tick()
        assertEquals(listOf(ArticleAiMode.TRANSLATION), requests.map { it.first })
        assertNotNull(view(news).translation)
        assertNull(view(duplicate).summary)
        tick()
        assertEquals(1, requests.size)
        queue.resumeHistory()
        tick()
        assertNotNull(view(history).translation)
        assertEquals(2, requests.size)
    }

    @Test fun explicitRequestProcessesStoredPreviewWithoutWaitingForFullBody() = withFixture {
        val id = save("preview", "A short preview paragraph in English about a release.\n\nA second preview paragraph.",
            bodyKind = ArticleBodyKind.PREVIEW)
        queue.onNewBody(articles.getById(id)!!)
        assertTrue(requests.isEmpty())
        queue.manual(id)
        tick()
        assertEquals(listOf(ArticleAiMode.TRANSLATION), requests.map { it.first })
        val result = view(id)
        assertEquals(ArticleBodyKind.PREVIEW, result.kind)
        assertNull(result.summary)
        assertNotNull(result.translation)
    }

    @Test fun readableForeignPreviewIsQueuedWhileSingleSentenceTeaserStaysManual() = withFixture {
        val preview = save("readable-preview", KIDO_PREVIEW, bodyKind = ArticleBodyKind.PREVIEW, title = KIDO_TITLE)
        val teaser = save("teaser", "A short preview paragraph in English about a release.",
            bodyKind = ArticleBodyKind.PREVIEW)
        queue.onNewBody(articles.getById(preview)!!)
        queue.onNewBody(articles.getById(teaser)!!)
        tick()
        val request = requests.single()
        assertEquals(ArticleAiMode.TRANSLATION, request.first)
        assertEquals(KIDO_TITLE, request.second.title)
        val result = view(preview)
        assertEquals(ArticleBodyKind.PREVIEW, result.kind)
        assertNotNull(result.translation)
        assertEquals(chineseTitleFor(KIDO_TITLE), result.translatedTitle)
        assertNull(view(teaser).translation)
        queue.onNewBody(articles.getById(preview)!!)
        tick()
        assertEquals(1, requests.size, "已翻译的预览不应重复付费")
    }

    @Test fun storedReadablePreviewIsFoundByTheExistingHistoryEntryOnlyWhenStarted() = withFixture {
        val id = save("stored-preview", KIDO_PREVIEW, bodyKind = ArticleBodyKind.PREVIEW, title = KIDO_TITLE)
        assertTrue(requests.isEmpty(), "默认不自动补历史")
        assertEquals(1, queue.historyStatus().pending)
        tick()
        assertTrue(requests.isEmpty())
        queue.startHistory()
        tick()
        assertEquals(listOf(ArticleAiMode.TRANSLATION), requests.map { it.first })
        assertEquals(chineseTitleFor(KIDO_TITLE), view(id).translatedTitle)
    }

    @Test fun sameBodyDifferentTitlesKeepTheirOwnTranslatedTitle() = withFixture {
        val firstTitle = "First English article title for readers"
        val secondTitle = "Second English article title for readers"
        val first = save("body-a", "A complete English article about reliable processing.", title = firstTitle)
        val second = save("body-b", "A complete English article about reliable processing.", title = secondTitle)
        assertEquals(hash(first), hash(second))
        queue.manual(first)
        tick()
        assertEquals(firstTitle, requests.single().second.title)
        assertEquals(chineseTitleFor(firstTitle), view(first).translatedTitle)
        assertFalse(view(first).titleMissing)
        assertNotNull(view(second).translation)
        assertNull(view(second).translatedTitle, "同正文的另一标题不能复用第一篇的译标题")
        assertTrue(view(second).titleMissing)
        queue.manual(second)
        tick()
        assertEquals(secondTitle, requests.last().second.title)
        assertEquals(chineseTitleFor(secondTitle), view(second).translatedTitle)
        assertEquals(chineseTitleFor(firstTitle), view(first).translatedTitle)
    }

    @Test fun differentTitlesWithOneBodyQueueAndLandSeparately() = withFixture {
        val firstTitle = "First English article title for readers"
        val secondTitle = "Second English article title for readers"
        val first = save("identity-a", "A complete English article about reliable processing.", title = firstTitle)
        val second = save("identity-b", "A complete English article about reliable processing.", title = secondTitle)
        assertEquals(hash(first), hash(second))
        queue.manual(first, ArticleAiMode.TRANSLATION)
        queue.manual(second)
        tick()
        tick()
        assertEquals(2, requests.size)
        assertEquals(firstTitle, requests.first().second.title)
        assertEquals(secondTitle, requests.last().second.title)
        assertEquals(chineseTitleFor(firstTitle), view(first).translatedTitle)
        assertEquals(chineseTitleFor(secondTitle), view(second).translatedTitle)
    }

    @Test fun titleChangeWhileTheOldRequestRunsQueuesTheNewTitle() = withFixture {
        val id = save("title-during-run", "A complete English article about reliable processing.",
            title = "Original English article title for readers")
        beforeResponse = {
            retitle(id, "Changed English article title for readers")
            queue.manual(id)
        }
        queue.manual(id)
        tick()
        beforeResponse = {}
        assertEquals(1, requests.size)
        assertNull(view(id).translatedTitle, "旧标题请求不能写到新标题键")
        tick()
        assertEquals(2, requests.size)
        assertEquals("Changed English article title for readers", requests.last().second.title)
        assertNotNull(view(id).translation)
        assertNotNull(view(id).translatedTitle)
    }

    @Test fun sameBodyAndSameTitleStillMergeIntoOneRequest() = withFixture {
        val title = "A shared English article title for readers"
        val first = save("same-a", "A complete English article about reliable processing.", title = title)
        val second = save("same-b", "A complete English article about reliable processing.", title = title)
        queue.manual(first)
        queue.manual(second)
        tick()
        tick()
        assertEquals(1, requests.size)
        assertEquals(chineseTitleFor(title), view(first).translatedTitle)
        assertEquals(chineseTitleFor(title), view(second).translatedTitle)
    }

    @Test fun shortForeignProseTitleIsTranslatedInTheRemoteRequest() = withFixture {
        val id = save("short-title", "The library reopens today after repairs.", title = "Library Reopens Today")
        queue.manual(id)
        tick()
        assertEquals("Library Reopens Today", requests.single().second.title)
        assertEquals(chineseTitleFor("Library Reopens Today"), view(id).translatedTitle)
    }

    @Test fun productIdentifierTitleIsNotForcedIntoATranslation() = withFixture {
        val id = save("brand-title", "The release notes explain a faster local runtime.", title = "GPT-5")
        queue.manual(id)
        tick()
        assertNull(requests.single().second.title)
        assertNull(view(id).translatedTitle)
        assertFalse(view(id).titleMissing)
    }

    @Test fun v55QueuedManualPreviewKeepsRunningAfterUpgradeWithoutAnotherClick() = withFixture {
        val title = "Library Reopens Today"
        val id = save("v55-preview", "A short preview paragraph in English about a release.",
            bodyKind = ArticleBodyKind.PREVIEW, title = title)
        // A teaser is not queued automatically; the pending manual translation models the V55 database.
        queue.onNewBody(articles.getById(id)!!)
        tick()
        assertTrue(requests.isEmpty())
        db.articleAiQueries.addArticleAiJob(id, hash(id), "", "TRANSLATION", 1, "zh-Hans", 3)
        val queuedJob = db.articleAiQueries.articleAiJobs(hash(id), 1, "zh-Hans").executeAsList().single()
        db.articleAiQueries.addArticleAiJob(id, hash(id), "", "SUMMARY", 1, "zh-Hans", 2)
        val failedJob = db.articleAiQueries.articleAiLastId().executeAsOne()
        db.articleAiQueries.setArticleAiJob("failed", "http_500", 0, 0, failedJob)

        driver.execute(null, "ALTER TABLE article_ai_job DROP COLUMN title_key", 0)
        settings.upsert(SettingKeys.schemaVersion, "55")
        DatabaseMigration(driver, settings).runMigrations()
        assertEquals(DatabaseConfig.currentSchemaVersion.toString(), settings.get(SettingKeys.schemaVersion))

        // The upgrade keeps the queued task's identity, id, state, priority and intent.
        val backfilled = db.articleAiQueries.articleAiJobsForTitle(hash(id), articleTitleKey(title), 1, "zh-Hans")
            .executeAsList().single()
        assertEquals(queuedJob.id, backfilled.id)
        assertEquals("queued", backfilled.state)
        assertEquals(3L, backfilled.priority)
        assertEquals("TRANSLATION", backfilled.mode)
        // Failed tasks are not restarted and keep the empty identity.
        val failed = db.articleAiQueries.articleAiJobsForTitle(hash(id), "", 1, "zh-Hans").executeAsList().single()
        assertEquals(failedJob, failed.id)
        assertEquals("failed", failed.state)

        // No second click: the backfilled task is served from the upgrade-time title.
        tick()
        assertEquals(1, requests.size)
        assertEquals(title, requests.single().second.title)
        assertEquals("succeeded", view(id).jobState)
        assertNotNull(view(id).translation)
        assertEquals(chineseTitleFor(title), view(id).translatedTitle)
        tick()
        assertEquals(1, requests.size)
    }

    @Test fun retitledArticleDoesNotReuseTheOldTranslatedTitle() = withFixture {
        val id = save("retitle", "A complete English article about reliable processing.",
            title = "Original English article title for readers")
        queue.manual(id)
        tick()
        val original = view(id).translatedTitle
        assertNotNull(original)
        retitle(id, "Updated English article title for readers")
        assertNull(view(id).translatedTitle, "标题更新后旧译标题不再适用")
        assertTrue(view(id).titleMissing)
        queue.manual(id)
        tick()
        assertEquals("Updated English article title for readers", requests.last().second.title)
        assertNotNull(view(id).translatedTitle)
        assertNotEquals(original, view(id).translatedTitle)
    }

    @Test fun titleChangedDuringTranslationIsNotWrittenUnderTheNewTitle() = withFixture {
        val id = save("moving-title", "A complete English article about reliable processing.",
            title = "Original English article title for readers")
        beforeResponse = { retitle(id, "Changed English article title for readers") }
        queue.manual(id)
        tick()
        beforeResponse = {}
        assertNull(view(id).translation, "旧标题任务作废，不发布其结果")
        assertNull(view(id).translatedTitle, "请求完成后的新标题不能拿到旧标题译文")
        queue.manual(id)
        tick()
        assertEquals("Changed English article title for readers", requests.last().second.title)
        assertNotNull(view(id).translation)
        assertNotNull(view(id).translatedTitle)
    }

    @Test fun cachedTranslationWithoutTitleIsRepairedInsteadOfTreatedAsComplete() = withFixture {
        val id = save("legacy-title", "A complete English article about reliable processing and recovery.")
        db.articleAiQueries.putArticleAiResult(hash(id), "translation", 1, "zh-Hans", "旧的中文译文。", 0)
        queue.manual(id)
        tick()
        assertEquals(1, requests.size)
        assertEquals("English article title for the fixture", requests.single().second.title)
        assertEquals(chineseTitleFor("English article title for the fixture"), view(id).translatedTitle)
        assertEquals("中文翻译", view(id).translation)
    }

    @Test fun refreshRepeatsRequestsForUnchangedBodyWhileAiProcessReusesResults() = withFixture {
        val id = save("redo", "A trusted article in English about reliable processing.")
        queue.manual(id)
        tick()
        assertEquals(1, requests.size)
        queue.manual(id)
        tick()
        assertEquals(1, requests.size, "AI 处理不重抓，也不应重复付费请求")
        queue.manual(id, redo = true)
        tick()
        assertEquals(2, requests.size, "刷新即使正文相同也要重新跑 AI")
    }

    @Test fun retranslationReplacesOnlyTranslationAndRetainsItAfterFailure() = withFixture {
        val id = save("retranslate", "The library is open today. ".repeat(40))
        queue.manual(id)
        tick()
        val started = view(id)
        assertNotNull(started.translation)
        translated = "重新生成的中文译文。"
        queue.manual(id, ArticleAiMode.TRANSLATION, redo = true)
        tick()
        assertEquals(ArticleAiMode.TRANSLATION, requests.last().first)
        assertEquals(started.summary, view(id).summary)
        val replacement = assertNotNull(view(id).translation)
        assertNotEquals(started.translation, replacement)
        assertTrue(replacement.split("\n\n").all { it == translated })
        beforeResponse = { error("fixture failure") }
        queue.manual(id, ArticleAiMode.TRANSLATION, redo = true)
        tick()
        assertEquals("failed", view(id).jobState)
        assertEquals(replacement, view(id).translation)
        assertEquals(started.summary, view(id).summary)
    }

    @Test fun versionChangeWhileRemoteRunsFencesTheResult() = withFixture {
        val id = save("moving", "Original English news from yesterday.")
        queue.manual(id)
        val started = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
        beforeResponse = {
            started.complete(Unit)
            finish.await()
        }
        kotlinx.coroutines.coroutineScope {
            val worker = async { tick() }
            started.await()
            assertEquals("running", view(id).jobState)
            queue.manual(id)
            save("moving", "Completely different article after publication.")
            finish.complete(Unit)
            worker.await()
        }
        assertEquals(1, requests.size)
        assertNull(view(id).translation)
        save("another", "Original English news from yesterday.")
        assertNull(view(articles.getByUrl("https://example.com/another")!!.id).translation)
    }

    @Test fun englishParagraphAfterChineseIntroductionAutomaticallyGetsTranslationOnly() = withFixture {
        val chinese = "这是市立图书馆的简体中文导读，内容概括了馆方长期提供的借阅和阅览服务。".repeat(6)
        val english = "The library reopens on May 13. The children's room is on the second floor."
        val id = save("bilingual", "$chinese\n\n$english", "市立图书馆即将重新开放。")
        queue.onNewBody(articles.getById(id)!!)
        tick()
        assertEquals(ArticleAiMode.TRANSLATION, requests.single().first)
        assertEquals("市立图书馆即将重新开放。", view(id).summary)
        assertEquals("中文翻译", view(id).translation)
        assertTrue(view(id).original.orEmpty().endsWith(english))
        queue.onNewBody(articles.getById(id)!!)
        tick()
        assertEquals(1, requests.size)
    }

    @Test fun verifiedUpstreamOnlyRequestsTranslationAndFailedRedoKeepsIt() = withFixture {
        val id = save("upstream", "A trusted article in English.", "这是已经核验的来源摘要。")
        queue.manual(id)
        tick()
        assertEquals(ArticleAiMode.TRANSLATION, requests.single().first)
        assertTrue(view(id).sourceSummary)
        val translation = view(id).translation
        beforeResponse = { throw AiHttpFailure(429) }
        queue.manual(id, ArticleAiMode.BOTH, redo = true)
        tick()
        assertEquals("failed", view(id).jobState)
        assertEquals("http_429", view(id).blocked)
        val next = save("next", "Another English news article.")
        queue.manual(next)
        tick()
        assertEquals(2, requests.size)
        assertEquals(translation, view(id).translation)
    }

    @Test fun neverRetriesAmbiguousTransportFailureButRetries503Once() = withFixture {
        val id = save("retry", "Some brief news in English.")
        queue.manual(id)
        beforeResponse = { throw AiHttpFailure(503) }
        tick()
        assertEquals("queued", view(id).jobState)
        tick()
        assertEquals(1, requests.size)
        clock += 31_000
        beforeResponse = { error("simulated timeout after sending") }
        tick()
        assertEquals("failed", view(id).jobState)
        clock += 3_600_000
        queue.onNewBody(articles.getById(id)!!)
        tick()
        assertEquals(2, requests.size)
    }

    @Test fun upgradeCreatesPassiveTablesAndPreservesOriginal() = withFixture {
        val id = save("old", "Old article body.")
        listOf("attempt", "job", "result", "source").forEach { driver.execute(null, "DROP TABLE article_ai_$it", 0) }
        driver.execute(null, "ALTER TABLE remote_feed_staged_article DROP COLUMN body_kind", 0)
        driver.execute(null, "ALTER TABLE remote_feed_staged_article DROP COLUMN summary_language", 0)
        driver.execute(null, "ALTER TABLE remote_article_sync_item DROP COLUMN ai_feed_admission", 0)
        settings.upsert(SettingKeys.schemaVersion, "52")
        DatabaseMigration(driver, settings).runMigrations()
        assertEquals(DatabaseConfig.currentSchemaVersion.toString(), settings.get(SettingKeys.schemaVersion))
        assertEquals("Old article body.", articles.getById(id)!!.reusableOriginalBody())
        assertFalse(queue.historyStatus().running)
        assertEquals(0, queue.historyStatus().waiting)
        assertTrue(requests.isEmpty())
    }

    @Test fun v53KeepsExistingMappingHistoricalAndDoesNotDiscardCachedContent() = withFixture {
        val id = save("installed", "A prior English article with already verified content.")
        queue.manual(id)
        tick()
        val oldTranslation = view(id).translation
        val source = RemoteNewsSourceRepository(db)
        source.save(null, "Fixture", "https://example.org/feed", "", enabled = true)
        val remoteId = source.getAll().single().id
        val mappings = RemoteArticleSyncRepository(db)
        mappings.upsertMapping(remoteId, 73, id, "https://example.com/installed", "2026-11-15", 1L)
        driver.execute(null, "ALTER TABLE remote_article_sync_item DROP COLUMN ai_feed_admission", 0)
        settings.upsert(SettingKeys.schemaVersion, "53")
        DatabaseMigration(driver, settings).runMigrations()
        assertEquals("historical", mappings.findByRemoteIdentity(remoteId, 73)?.ai_feed_admission)
        assertEquals(oldTranslation, view(id).translation)
        assertEquals(1, requests.size)
    }

    @Test fun overBudgetBodyTranslatesEverySectionBeforePublishing() = withFixture {
        val body = "A complete sentence in a long article. ".repeat(600).trim()
        val id = save("oversize", body)
        queue.manual(id, ArticleAiMode.BOTH, redo = true)
        tick()
        val translated = requests.filter { it.first.translation }.map { it.second }
        assertTrue(translated.size > 1)
        assertEquals(body, translated.joinToString(" ") { it.body })
        val result = view(id)
        assertEquals(body, result.original)
        assertFalse(result.summaryPartial)
        assertFalse(result.translationPartial)
        assertEquals(translated.size, result.translation.orEmpty().split("\n\n").size)
    }

    @Test fun requiresStopAndAllFieldsAndKeepsUnknownUsageNull() {
        val payload = buildJsonObject { put("summary", "中文概要"); put("translation", "中文译文") }.toString()
        val output = parseArticleAiResponse(response("stop", payload), ArticleAiMode.BOTH, 100)
        assertEquals(ArticleAiUsage(), output.usage)
        assertFailsWith<InvalidArticleAiOutput> { parseArticleAiResponse(response("length", payload), ArticleAiMode.BOTH, 100) }
        assertFailsWith<InvalidArticleAiOutput> { parseArticleAiResponse(response("stop", "{\"summary\":\"中文\"}"), ArticleAiMode.BOTH, 100) }
    }

    private fun response(finish: String, content: String) = buildJsonObject {
        putJsonArray("choices") { addJsonObject {
            put("finish_reason", finish)
            putJsonObject("message") { put("content", content) }
        } }
    }

    private fun withFixture(block: suspend Fixture.() -> Unit) = runBlocking {
        JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { driver ->
            DailySatoriDatabase.Schema.create(driver)
            Fixture(driver).block()
        }
    }

    private class Fixture(val driver: JdbcSqliteDriver) {
        val db = DailySatoriDatabase(driver)
        val settings = SettingRepository(db)
        val articles = ArticleRepository(db)
        private val repo = ArticleAiRepository(db, settings)
        val requests = mutableListOf<Pair<ArticleAiMode, ArticleAiInput>>()
        var beforeResponse: suspend () -> Unit = {}
        var translated = "中文翻译"
        var clock = 100L
        private val remote = object : ArticleAiRemote {
            override fun config() = Ai_config(1, "openai", "https://example.com", "fixture", "test", 1, 0, 0)
            override suspend fun request(config: Ai_config, mode: ArticleAiMode, input: ArticleAiInput): ArticleAiOutput {
                requests += mode to input
                beforeResponse()
                return ArticleAiOutput("中文摘要".takeIf { mode.summary }, translated.takeIf { mode.translation },
                    ArticleAiUsage(20, 10, null), input.title?.let(::chineseTitleFor))
            }
        }
        val tasks = AsyncTaskRepository(db)
        val queue = ArticleAiQueue(repo, articles, tasks, remote, {}, { clock })

        fun save(
            key: String,
            body: String,
            summary: String? = null,
            bodyKind: ArticleBodyKind = ArticleBodyKind.BODY,
            title: String = "English article title for the fixture",
        ): Long {
            val remote = RemoteArticle(1, title, "https://example.com/$key", summary,
                content = body, bodyKind = bodyKind,
                summaryLanguage = if (summary != null) "zh-CN" else null)
            val id = articles.saveRemoteArticleForSync(remote)!!.article.id
            repo.record(articles.getById(id)!!, remote)
            return id
        }

        fun view(id: Long) = repo.view(articles.getById(id)!!)
        fun hash(id: Long) = repo.input(articles.getById(id)!!).hash
        fun retitle(id: Long, title: String) {
            val current = articles.getById(id)!!
            articles.update(id, title, current.ai_title, current.ai_content, current.ai_markdown_content, current.url,
                current.is_favorite ?: 0L, current.comment, current.status.orEmpty(), current.cover_image,
                current.cover_image_url, current.pub_date)
        }
        suspend fun tick(beforeClaim: () -> Unit = {}) = queue.execute(1, "{}", "{}", object : AsyncTaskProgressReporter {
            override suspend fun report(current: Long, total: Long, message: String, checkpointJson: String) {
                if (current == 0L) beforeClaim()
            }
        })
    }
}
