package com.dailysatori.service.articleai

import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import com.dailysatori.config.DatabaseConfig
import com.dailysatori.config.SettingKeys
import com.dailysatori.data.repository.*
import com.dailysatori.service.ai.AiHttpFailure
import com.dailysatori.service.ai.AiRequestPriority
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
class ArticleAiQueueTest {
    private enum class ConfigEvent { Enqueue, Manual, History, Process }

    private fun configSequences(length: Int): List<List<ConfigEvent>> =
        if (length == 0) listOf(emptyList())
        else configSequences(length - 1).flatMap { prefix -> ConfigEvent.entries.map { prefix + it } }

    private suspend fun ArticleAiQueueFixture.applyConfigEvent(event: ConfigEvent, articleId: Long) {
        when (event) {
            ConfigEvent.Enqueue -> queue.onNewBody(articles.getById(articleId)!!)
            ConfigEvent.Manual -> queue.manual(articleId)
            ConfigEvent.History -> queue.startHistory()
            ConfigEvent.Process -> tick()
        }
    }

    /**
     * f26be6fb at the queue level, with fixed expectations instead of observations. Without article AI
     * configuration the queue must keep the saved original text and the stored upstream summary, retire the
     * picked work as a configuration failure and never start a paid request or a background retry.
     *
     * Exhaustive over every event sequence of length 1..2 (4 + 16). Each prefix is asserted by contract:
     * queueing prefixes must leave processable work and no pause, a process without queued work changes
     * nothing, and a process with queued work must pause and retire exactly one job.
     */
    @Test fun everyBoundedConfigurationMissingSequenceKeepsTheOriginalAndPausesRetries() = withFixture {
        remoteConfig = null
        val bodyA = "This English body must survive a device without article AI credentials."
        val bodyB = "Another English body is queued in the same missing-configuration sequence."
        fun retiredJobCount(ids: List<Long>): Int = ids.count { id ->
            val job = jobSnapshot(id)
            job != null && job.state == "failed" && job.code == "configuration" && job.requests == 0L
        }

        for (length in 1..2) {
            for (sequence in configSequences(length)) {
                resetQueueTables()
                requests.clear()
                val tag = sequence.joinToString("-")
                val a = save("config-missing-a-" + tag, bodyA, title = "English headline A")
                val b = save("config-missing-b-" + tag, bodyB, title = "English headline B")
                val ids = listOf(a, b)
                val originals = ids.associateWith { articles.getById(it)!!.reusableOriginalBody() }

                var paused = false
                val processAt = sequence.indexOf(ConfigEvent.Process)
                val prefix = if (processAt < 0) sequence else sequence.take(processAt)
                for (event in prefix) applyConfigEvent(event, a)

                // The branch is chosen by the action prefix, never by the observed queue state: only an empty
                // prefix may reach Process without work, and every queueing prefix must leave processable work.
                if (processAt < 0) {
                    assertTrue(prefix.isNotEmpty(), "a sequence without a process event consists of queueing actions: " + tag)
                    assertTrue(repo.blocked().isEmpty(), "without a processing attempt the lane stays open: " + tag)
                    assertTrue(queuedJobCount() > 0, "every queueing prefix leaves processable work: " + tag)
                    assertTrue(pendingWakeIds().isNotEmpty(), "every queueing prefix keeps a wake: " + tag)
                    assertTrue(requests.isEmpty())
                } else if (prefix.isEmpty()) {
                    val before = ids.map { jobSnapshot(it) }
                    tick()
                    assertEquals(before, ids.map { jobSnapshot(it) }, "a process without queued work changes nothing: " + tag)
                    assertTrue(repo.blocked().isEmpty(), "an empty process never pauses: " + tag)
                    assertTrue(requests.isEmpty())
                } else {
                    assertTrue(queuedJobCount() > 0, "a queueing prefix leaves processable work before the process: " + tag)
                    assertTrue(pendingWakeIds().isNotEmpty(), "a queueing prefix keeps a wake before the process: " + tag)
                    tick()
                    assertEquals("configuration", repo.blocked(), "a picked job without configuration pauses the lane: " + tag)
                    assertTrue(requests.isEmpty(), "no paid request without configuration: " + tag)
                    assertEquals(1, retiredJobCount(ids), "exactly the picked job is retired as configuration: " + tag)
                    val retired = ids.map { jobSnapshot(it) }
                    tick()
                    assertTrue(requests.isEmpty(), "a paused lane never replays a paid call: " + tag)
                    assertEquals(retired, ids.map { jobSnapshot(it) }, "a paused lane never changes retired work: " + tag)
                    paused = true
                }

                // Events after the first process still have to respect the paused lane.
                if (processAt >= 0) {
                    for (event in sequence.drop(processAt + 1)) applyConfigEvent(event, a)
                }

                for (id in ids) {
                    val job = jobSnapshot(id)
                    if (job != null) {
                        assertNotEquals("retrying", job.state, "no background retry without configuration: " + tag)
                        assertEquals(0L, job.requests, "no request is started: " + tag)
                        if (job.state == "failed") assertEquals("configuration", job.code, "stable failure reason: " + tag)
                    }
                    assertNull(view(id).translation, "the original stays untranslated: " + tag)
                    assertEquals(originals.getValue(id), view(id).original, "the saved original body never changes: " + tag)
                }
                if (paused) {
                    assertEquals("configuration", repo.blocked(), "late events never un-pause the lane: " + tag)
                    assertTrue(requests.isEmpty(), "late events never start a paid request: " + tag)
                    assertEquals(1, retiredJobCount(ids), "late events never retire more work: " + tag)
                }
            }
        }

        // The pause is reversible: first observe it with configuration still missing, then read the saved body once.
        resetQueueTables()
        requests.clear()
        val recovered = save("config-missing-recovery", bodyA, title = "English headline A")
        val recoveredOriginal = articles.getById(recovered)!!.reusableOriginalBody()
        queue.onNewBody(articles.getById(recovered)!!)
        assertTrue(queuedJobCount() > 0, "recovery starts from processable work")
        tick()
        assertEquals("configuration", repo.blocked())
        assertTrue(requests.isEmpty())
        assertEquals(recoveredOriginal, view(recovered).original)
        remoteConfig = Ai_config(1, "openai", "https://example.com", "fixture", "test", 1, 0, 0)
        queue.resume()
        queue.manual(recovered)
        var ticks = 0
        while (queuedJobCount() > 0 && ticks < 8) {
            tick()
            ticks++
        }
        assertEquals(0L, queuedJobCount())
        assertEquals(1, requests.size, "the saved body is read exactly once after configuration arrives")
        assertNotNull(view(recovered).translation)
        assertEquals(chineseTitleFor("English headline A"), view(recovered).translatedTitle)
    }

    /**
     * 0a443e42, generated with fixed expectations. For every (title class, translation-capable body) pair the
     * request must carry exactly this title (or none) and the queue must save this title's own translated line
     * (or none). All expectations are literal inputs of the table below, never derived from the title policy
     * helper nor from the requests that actually happened.
     */
    @Test fun everyTitleAndBodyPairKeepsItsOwnTranslatedTitle() = withFixture {
        data class TitleCase(val title: String, val needsTitle: Boolean)
        // expectedRequests is null where the body may be split into several model-sized requests.
        data class BodyCase(
            val key: String,
            val body: String,
            val kind: ArticleBodyKind,
            val mode: ArticleAiMode,
            val expectedRequests: Int?,
        )
        val englishLong = "This is a long English body sentence used to verify title translation parity. ".repeat(20)
        val readablePreview =
            "This preview carries several sentences of readable English prose so it counts as a preview worth translating. "
                .repeat(3)
        val titleCases = listOf(
            TitleCase("Introducing kido, a sub-second macOS micro-VM runtime", true),
            TitleCase("GPT-5", false),
            TitleCase("中文标题示例", false),
            TitleCase("", false),
        )
        val translationBodies = listOf(
            BodyCase("long-english", englishLong, ArticleBodyKind.BODY, ArticleAiMode.BOTH, null),
            BodyCase("short-english", "Short English body.", ArticleBodyKind.BODY, ArticleAiMode.TRANSLATION, 1),
            BodyCase("readable-preview", readablePreview, ArticleBodyKind.PREVIEW, ArticleAiMode.TRANSLATION, 1),
        )
        for ((titleIndex, titleCase) in titleCases.withIndex()) {
            for (bodyCase in translationBodies) {
                resetQueueTables()
                requests.clear()
                val key = "title-matrix-" + titleIndex + "-" + bodyCase.key
                val id = save(key, bodyCase.body, bodyKind = bodyCase.kind, title = titleCase.title)
                assertEquals(bodyCase.mode, repo.plan(articles.getById(id)!!), "planned mode for: " + key)
                queue.onNewBody(articles.getById(id)!!)
                var ticks = 0
                while (queuedJobCount() > 0 && ticks < 4) {
                    tick()
                    ticks++
                }
                assertEquals("succeeded", jobSnapshot(id)?.state, "terminal state for: " + key)
                assertEquals(bodyCase.mode, view(id).jobMode, "queued intent for: " + key)
                bodyCase.expectedRequests?.let { assertEquals(it, requests.size, "request count for: " + key) }
                // The article section carries this title (or none); merged summary requests never add a title.
                assertEquals(
                    if (titleCase.needsTitle) titleCase.title else null,
                    requests.first().second.title,
                    "title carried in the request for: " + key,
                )
                assertEquals(
                    if (titleCase.needsTitle) chineseTitleFor(titleCase.title) else null,
                    view(id).translatedTitle,
                    "translated title row for: " + key,
                )
                assertFalse(view(id).titleMissing, "no missing-title state after success: " + key)
            }
        }

        // Summary-only work keeps its mode and success state as contract, but the title line is deliberately NOT
        // asserted: a Chinese body with a foreign prose title plans SUMMARY only, so nothing carries or saves a
        // title while titleMissing stays false. Recorded as an open question in the slice status (2026-12-04);
        // locking "never translated" here would freeze behaviour that the remote contract does not confirm.
        resetQueueTables()
        requests.clear()
        val chineseBody = "这是一段足够长的中文正文，用来验证标题翻译的规划一致性。".repeat(20)
        val summaryOnly = save("title-matrix-summary-only", chineseBody, title = titleCases.first().title)
        assertEquals(ArticleAiMode.SUMMARY, repo.plan(articles.getById(summaryOnly)!!))
        queue.onNewBody(articles.getById(summaryOnly)!!)
        var ticks = 0
        while (queuedJobCount() > 0 && ticks < 4) {
            tick()
            ticks++
        }
        assertEquals("succeeded", jobSnapshot(summaryOnly)?.state)
        assertEquals(ArticleAiMode.SUMMARY, view(summaryOnly).jobMode)
        assertNotNull(view(summaryOnly).summary)
        assertNull(view(summaryOnly).translation)

        // A one-line teaser is translatable, but a short Chinese article still needs no AI.
        resetQueueTables()
        requests.clear()
        val teaser = save(
            "title-matrix-teaser",
            "One-line English teaser.",
            bodyKind = ArticleBodyKind.PREVIEW,
            title = titleCases.first().title,
        )
        assertEquals(ArticleAiMode.TRANSLATION, repo.plan(articles.getById(teaser)!!))
        queue.onNewBody(articles.getById(teaser)!!)
        tick()
        assertNotNull(view(teaser).translation)
        val shortChinese = save("title-matrix-short-chinese", "很短的中文。", title = "中文标题示例")
        assertNull(repo.plan(articles.getById(shortChinese)!!), "a short Chinese body has no automatic plan")
        queue.onNewBody(articles.getById(shortChinese)!!)
        assertNull(jobSnapshot(shortChinese), "a short Chinese body is not queued automatically")
        assertEquals(1, requests.size)

        // Two foreign titles over one body: each keeps its own translated line and both requests really happen.
        resetQueueTables()
        requests.clear()
        val sharedBody = englishLong + " A shared closing paragraph keeps one body snapshot."
        val firstTitle = titleCases.first().title
        val secondTitle = "Another English headline about local-first knowledge tools"
        val left = save("title-matrix-shared-a", sharedBody, title = firstTitle)
        val right = save("title-matrix-shared-b", sharedBody, title = secondTitle)
        queue.onNewBody(articles.getById(left)!!)
        queue.onNewBody(articles.getById(right)!!)
        ticks = 0
        while (queuedJobCount() > 0 && ticks < 8) {
            tick()
            ticks++
        }
        assertTrue(requests.any { it.second.title == firstTitle }, "the first title is requested")
        assertTrue(requests.any { it.second.title == secondTitle }, "the second title is requested")
        assertEquals(chineseTitleFor(firstTitle), view(left).translatedTitle)
        assertEquals(chineseTitleFor(secondTitle), view(right).translatedTitle)
        assertNotNull(view(left).translation)
        assertNotNull(view(right).translation)
    }

    @Test fun publicPlanAgreesWithTheQueuedIntentAcrossBodySnapshots() = withFixture {
        val chineseLong = "这是一个足够长的中文正文段落，用于验证规划路径在复用正文快照前后保持一致。".repeat(20)
        val englishLong = "This is a long English body sentence used to verify planning parity across languages. ".repeat(20)
        val readablePreview =
            "This preview carries several sentences of readable English prose so it counts as a preview worth translating. "
                .repeat(3)
        data class Case(
            val key: String,
            val body: String,
            val kind: ArticleBodyKind,
            val summary: String?,
            val expected: ArticleAiMode?,
        )
        val cases = listOf(
            Case("chinese-long", chineseLong, ArticleBodyKind.BODY, null, ArticleAiMode.SUMMARY),
            Case("english-long", englishLong, ArticleBodyKind.BODY, null, ArticleAiMode.BOTH),
            Case("english-long-existing-summary", englishLong + " Second paragraph.", ArticleBodyKind.BODY,
                "这是已经核验的来源摘要。", ArticleAiMode.TRANSLATION),
            Case("english-long-english-summary", englishLong + " Third paragraph.", ArticleBodyKind.BODY,
                "The publisher wrote this summary for readers before the article body.", ArticleAiMode.TRANSLATION),
            Case("chinese-long-existing-summary", chineseLong + "补充一句。", ArticleBodyKind.BODY,
                "这是已经核验的来源摘要。", null),
            Case("chinese-short", "很短的中文。", ArticleBodyKind.BODY, null, null),
            Case("english-short", "Short English body.", ArticleBodyKind.BODY, null, ArticleAiMode.TRANSLATION),
            Case("readable-preview", readablePreview, ArticleBodyKind.PREVIEW, null, ArticleAiMode.TRANSLATION),
            Case("teaser-preview", "One-line English teaser.", ArticleBodyKind.PREVIEW, null, ArticleAiMode.TRANSLATION),
            Case("unverified-source", englishLong + " Unverified snapshot.", ArticleBodyKind.UNVERIFIED, null, null),
        )
        for (case in cases) {
            val id = save(case.key, case.body, case.summary, case.kind, title = "中文标题")
            val article = articles.getById(id)!!
            assertEquals(case.expected, repo.plan(article), "public plan for " + case.key)
            assertEquals(
                case.expected != null,
                id in repo.historyCandidates().map { it.id },
                "history candidate membership for " + case.key,
            )
            queue.onNewBody(article)
            assertEquals(case.expected, repo.view(articles.getById(id)!!).jobMode, "queued intent for " + case.key)
        }

        // An existing complete translation makes the same snapshot a no-op for both entry points.
        val done = save("plan-parity-done", "A short English body whose translation already exists.")
        queue.onNewBody(articles.getById(done)!!)
        var ticks = 0
        while (queuedJobCount() > 0 && ticks < 16) {
            tick()
            ticks++
        }
        assertEquals(0L, queuedJobCount(), "the matrix work drains before the existing-result case")
        assertEquals("succeeded", repo.view(articles.getById(done)!!).jobState)
        assertNull(repo.plan(articles.getById(done)!!))
        assertFalse(done in repo.historyCandidates().map { it.id })
    }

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

    @Test fun healthRepairOnlySendsOneNeverSentJobAndRetainsTheRest() = withFixture {
        val older = save("repair-older", "This old retained article must not be unblocked with the fresh one.")
        val fresh = save("repair-fresh", "This current article is safe to process once after restoring the wake.")
        val interrupted = save("repair-interrupted", "This article had an already sent request with unknown result.")
        listOf(older, fresh, interrupted).forEach { queue.onNewBody(articles.getById(it)!!) }
        driver.execute(null, "UPDATE article_ai_job SET state='running', requests=1 WHERE article_id=$interrupted", 0)
        driver.execute(null, "UPDATE article_ai_job SET priority=1 WHERE article_id=$older", 0)
        repo.setHistoryEnabled(true)
        historyEnvironment = false
        driver.execute(null, "DELETE FROM async_task", 0)

        val repaired = assertNotNull(queue.repairUnavailableWake())
        assertNull(queue.repairUnavailableWake())
        assertEquals(listOf(repaired), pendingWakeIds())
        val runner = AsyncTaskRunner(tasks, AsyncTaskHandlerRegistry(listOf(queue)))
        assertEquals(AsyncTaskRunOutcome.Succeeded, runner.run(repaired))
        assertEquals(1, requests.size)
        assertNotNull(view(fresh).translation)
        assertEquals("queued", view(older).jobState)
        assertEquals("failed", view(interrupted).jobState)
        assertEquals("", repo.blocked())
        assertNull(queue.repairUnavailableWake())
        val newlyQueued = save("after-repair", "This newly arrived article must not wait for the repair cooldown.")
        val manual = save("after-repair-manual", "This explicit new manual request should run even before the newly arrived article.")
        queue.onNewBody(articles.getById(newlyQueued)!!)
        queue.manual(manual)
        tick()
        assertNotNull(view(manual).translation)
        assertNull(view(newlyQueued).translation)
        tick()
        assertNotNull(view(newlyQueued).translation)
        assertEquals("queued", view(older).jobState)
    }

    @Test fun historyWaitsForItsConditionsAndSpendsAtMostSixJobsPerDay() = withFixture {
        historyEnvironment = false
        repo.setHistoryEnabled(true)
        val historical = List(7) { i ->
            save("budget-$i", "Historical English material for the bounded queue, distinct body $i.")
                .also { repo.enqueue(articles.getById(it)!!, null, ArticleAiRepository.HISTORY_PRIORITY) }
        }
        val fresh = save("budget-fresh", "New reading should outrank every retained history job.")
        queue.onNewBody(articles.getById(fresh)!!)
        tick()
        tick()
        assertEquals(1, requests.size)
        assertNotNull(view(fresh).translation)
        assertTrue(historical.all { view(it).jobState == "queued" })
        historyEnvironment = true
        repeat(8) { tick() }
        assertEquals(7, requests.size)
        assertEquals(1, historical.count { view(it).jobState == "queued" })
    }

    @Test fun healthRepairNeverClearsUserOrConfigurationPause() = withFixture {
        val id = save("repair-paused", "This safe-looking English article is covered by an explicit queue pause.")
        queue.onNewBody(articles.getById(id)!!)
        driver.execute(null, "DELETE FROM async_task", 0)
        for (reason in listOf("user_cancelled", "configuration", "http_401", "http_402", "http_429")) {
            repo.block(reason)
            assertNull(queue.repairUnavailableWake())
            assertEquals(reason, repo.blocked())
        }
        assertTrue(requests.isEmpty())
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

    @Test fun confirmedPublisherSummaryDoesNotReplaceQueuedTranslation() = withFixture {
        val id = save("force", "A trusted article in English.", "这是已经核验的来源摘要。")
        queue.onNewBody(articles.getById(id)!!)
        queue.manual(id)
        queue.manual(id, ArticleAiMode.SUMMARY, redo = true)
        queue.manual(id, ArticleAiMode.SUMMARY, redo = true)
        tick()
        tick()
        assertEquals(listOf(ArticleAiMode.TRANSLATION), requests.map { it.first })
    }

    @Test fun compatibleRunningIntentCoalescesAndMissingFieldFollowsOnce() = withFixture {
        val id = save("force-running", "A trusted article in English.")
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
        val id = save("selected", "A trusted article in English.")
        queue.onNewBody(articles.getById(id)!!)
        tick { queue.manual(id, ArticleAiMode.SUMMARY, redo = true) }
        assertEquals(ArticleAiMode.SUMMARY, requests.single().first)
    }

    @Test fun prioritizesManualAndKeepsOnePaidRequestAcrossSources() = withFixture {
        val priorities = mutableListOf<AiRequestPriority?>()
        beforeResponse = { priorities += kotlin.coroutines.coroutineContext[AiRequestPriority] }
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
        assertEquals(listOf<AiRequestPriority?>(AiRequestPriority.USER_ACTION, AiRequestPriority.MAINTENANCE), priorities)
        val fresh = save("fresh", "A separate new body is processed normally.")
        queue.onNewBody(articles.getById(fresh)!!)
        tick()
        assertEquals(AiRequestPriority.NORMAL, priorities.last())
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

    @Test fun readableForeignPreviewAndSingleSentenceTeaserAreAutomaticallyTranslated() = withFixture {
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
        tick()
        assertNotNull(view(teaser).translation)
        queue.onNewBody(articles.getById(preview)!!)
        tick()
        assertEquals(2, requests.size, "已翻译的预览不应重复付费")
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
        // Insert the pre-upgrade manual row without running current automatic admission.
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
        assertEquals("", requests.single().second.body)
        assertEquals(chineseTitleFor("English article title for the fixture"), view(id).translatedTitle)
        assertEquals("旧的中文译文。", view(id).translation)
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
        val body = "The library is open today. ".repeat(40).trimEnd()
        val id = save("retranslate", body)
        queue.manual(id)
        tick()
        val started = view(id)
        val originalTranslation = assertNotNull(started.translation)
        val redoStart = requests.size
        beforeResponse = { translated = "第${requests.size - redoStart}片重译。" }
        queue.manual(id, ArticleAiMode.TRANSLATION, redo = true)
        tick()
        val redo = requests.drop(redoStart)
        assertEquals(listOf(ArticleAiMode.TRANSLATION, ArticleAiMode.TRANSLATION), redo.map { it.first })
        assertEquals(body, redo.joinToString(" ") { it.second.body })
        assertEquals("succeeded", view(id).jobState)
        assertEquals(started.summary, view(id).summary)
        val replacement = assertNotNull(view(id).translation)
        assertNotEquals(originalTranslation, replacement)
        assertEquals("第1片重译。 第2片重译。", replacement)
        val failureStart = requests.size
        beforeResponse = {
            if (requests.size == failureStart + 2) error("fixture failure")
            translated = "未完成的重译片段。"
        }
        queue.manual(id, ArticleAiMode.TRANSLATION, redo = true)
        tick()
        assertEquals(redo.map { it.second.body }, requests.drop(failureStart).map { it.second.body })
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

    @Test fun bilingualBodyTranslatesTheForeignTailWithoutRegeneratingTheSourceSummary() = withFixture {
        val chinese = "这是市立图书馆的简体中文导读，内容概括了馆方长期提供的借阅和阅览服务。".repeat(6)
        val english = "The library reopens on May 13. The children's room is on the second floor."
        val id = save("bilingual", "$chinese\n\n$english", "市立图书馆即将重新开放。", title = "图书馆重新开放")

        queue.onNewBody(articles.getById(id)!!)
        tick()
        queue.startHistory()
        tick()
        queue.resume()
        tick()

        assertEquals(listOf(ArticleAiMode.TRANSLATION), requests.map { it.first })
        assertTrue(requests.single().second.body.startsWith(chinese))
        assertEquals(0L, queuedJobCount())
        assertEquals("市立图书馆即将重新开放。", view(id).summary)
        assertTrue(view(id).sourceSummary)
        assertNotNull(view(id).translation)
        assertTrue(view(id).original.orEmpty().endsWith(english))
    }

    @Test fun aVerifiedUpstreamSummarySurvivesAFailedForcedRedo() = withFixture {
        val id = save("upstream", "A trusted article in English.", "这是已经核验的来源摘要。")

        queue.manual(id)
        tick()
        assertEquals(listOf(ArticleAiMode.TRANSLATION), requests.map { it.first })
        assertEquals(0L, queuedJobCount())
        assertTrue(view(id).sourceSummary)
        assertNotNull(view(id).translation)

        queue.manual(id, ArticleAiMode.TRANSLATION)
        tick()
        assertEquals(listOf(ArticleAiMode.TRANSLATION), requests.map { it.first })
        val translation = view(id).translation
        assertNotNull(translation)

        val retryAt = clock + 120_000L
        beforeResponse = { throw AiHttpFailure(429, retryAt) }
        queue.manual(id, ArticleAiMode.BOTH, redo = true)
        tick()
        assertEquals("queued", view(id).jobState)
        assertEquals("", view(id).blocked)
        clock = retryAt - 1
        tick()
        assertEquals(2, requests.size, "a rejected request must wait until Retry-After")
        assertEquals(translation, view(id).translation, "a failed redo never replaces the stored translation")
        assertEquals("这是已经核验的来源摘要。", view(id).summary)
    }

    @Test fun foreignBodyWithChinesePublisherSummaryStillTranslatesAutomatically() = withFixture {
        val id = save("translated-body", "The library has reopened after renovations.", "图书馆翻修后重新开放。")
        queue.onNewBody(articles.getById(id)!!)
        tick()

        assertEquals(listOf(ArticleAiMode.TRANSLATION), requests.map { it.first })
        assertNotNull(view(id).translation)
        assertEquals("图书馆翻修后重新开放。", view(id).summary)
    }

    @Test fun aPublisherSummaryArrivingAfterQueueingOnlyRetiresSummaryGeneration() = withFixture {
        val body = "A trusted article in English that would normally be translated for the reader. ".repeat(15).trim()
        val id = save("late-summary", body)
        val article = articles.getById(id)!!
        queue.onNewBody(article)
        assertEquals(ArticleAiMode.BOTH, repo.view(article).jobMode, "the source was queued before its summary")

        repo.record(article, RemoteArticle(1, article.title, article.url, "The publisher wrote this summary for readers.",
            content = body, bodyKind = ArticleBodyKind.BODY))
        tick()

        assertTrue(requests.isNotEmpty())
        assertTrue(requests.all { it.first == ArticleAiMode.TRANSLATION })
        assertEquals(0L, queuedJobCount())
        assertEquals("succeeded", jobSnapshot(id)?.state)
        assertEquals("The publisher wrote this summary for readers.", view(id).summary)
    }

    @Test fun newFeedTranslatesTitleAndCleanSummaryBeforeTheForeignBody() = withFixture {
        val title = "Library Reopens Today"
        val body = "The library is open and its new study room accepts reservations."
        val id = save("list-first", body, "# $title\nImage source: agency\n**Readers can visit on Friday.**", title = title)
        queue.onNewBody(articles.getById(id)!!, listFirst = true)

        tick()
        assertEquals(title, requests.single().second.title)
        assertEquals("Readers can visit on Friday.", requests.single().second.body)
        assertEquals(chineseTitleFor(title), view(id).translatedTitle)
        assertEquals("中文翻译", view(id).summary)
        assertNull(view(id).translation)
        tick()
        assertEquals(body, requests.last().second.body)
        assertNull(requests.last().second.title)
        assertNotNull(view(id).translation)
    }

    @Test fun titleWithoutBodyOrSummaryCanBeTranslatedWithoutInventingContent() = withFixture {
        val id = save("title-only", "", title = "図書館が再開します")
        queue.onNewBody(articles.getById(id)!!, listFirst = true)
        tick()
        assertEquals("", requests.single().second.body)
        assertNotNull(view(id).translatedTitle)
        assertNull(view(id).translation)
        assertNull(view(id).summary)
    }

    @Test fun completedLongArticleSectionsSurviveAnAmbiguousFailure() = withFixture {
        val body = (1..100).joinToString("\n\n") { "Section $it describes a separate observation at the library." }
        val id = save("section-recovery", body, title = "图书馆工作记录")
        beforeResponse = { if (requests.size == 2) error("lost response") }
        queue.manual(id, ArticleAiMode.TRANSLATION)
        tick()
        assertEquals("failed", view(id).jobState)
        val paid = requests.first().second.body
        assertNull(view(id).translation)
        beforeResponse = {}
        queue.manual(id, ArticleAiMode.TRANSLATION)
        tick()
        assertEquals(1, requests.count { it.second.body == paid })
        assertNotNull(view(id).translation)
    }

    @Test fun verifiedEffectiveConfigurationOnlyClearsRecoverablePauses() = withFixture {
        val current = requireNotNull(remoteConfig)
        repo.block("http_401")
        queue.configurationVerified(current.copy(id = current.id + 1))
        assertEquals("http_401", repo.blocked())
        queue.configurationVerified(current)
        assertEquals("", repo.blocked())
        for (reason in listOf("http_402", "http_429", "user_paused", "wake_unavailable")) {
            repo.block(reason)
            queue.configurationVerified(current)
            assertEquals(reason, repo.blocked())
        }
    }

    @Test fun failedListTitleDoesNotRideWithTheBodyOrReplayItOnRetry() = withFixture {
        val id = save("title-failed", "The complete library story is available now.", title = "Library Reopens Today")
        queue.onNewBody(articles.getById(id)!!, listFirst = true)
        beforeResponse = { if (requests.size == 1) error("lost response") }
        tick()
        tick()
        assertEquals(listOf("Library Reopens Today", null), requests.map { it.second.title })
        assertNotNull(view(id).translation)
        assertEquals("failed", view(id).jobState)
        queue.retry(id)
        tick()
        assertEquals("", requests.last().second.body)
        assertEquals("Library Reopens Today", requests.last().second.title)
        assertEquals("succeeded", view(id).jobState)
        assertTrue(repo.failures(10).isEmpty())
    }

    @Test fun fullRedoHasOneTitleOwnerAndRetryOnlyRepeatsTheFailedLane() = withFixture {
        val id = save("redo-lanes", "The full article explains the library project.",
            "Libraries open Friday.", title = "Library Project Approved")
        queue.onNewBody(articles.getById(id)!!, listFirst = true)
        repeat(2) { tick() }
        val oldIntro = assertNotNull(view(id).excerptTranslation)
        requests.clear()
        beforeResponse = { if (requests.size == 1) error("lost response") }
        queue.manual(id, ArticleAiMode.TRANSLATION, redo = true)
        repeat(2) { tick() }
        assertEquals(listOf("Library Project Approved", null), requests.map { it.second.title })
        assertEquals(oldIntro, view(id).excerptTranslation)
        assertEquals("failed", view(id).jobState)
        queue.retry(id)
        tick()
        assertEquals("Libraries open Friday.", requests.last().second.body)
        assertEquals("succeeded", view(id).jobState)
    }

    @Test fun aLegacyTitleFailureIsHiddenWhenItsTitleAndBodyAreAlreadyAvailable() = withFixture {
        val title = "Library Is Open"
        val id = save("old-list-failure", "The complete original library notice is stored here.", title = title)
        queue.onNewBody(articles.getById(id)!!, listFirst = true)
        beforeResponse = { if (requests.size == 1) error("lost response") }
        repeat(2) { tick() }
        assertEquals("failed", view(id).jobState)
        // The old implementation could put the title in the body call after the list failed.
        db.articleAiQueries.putArticleAiResult(hash(id), "title:" + articleTitleKey(title), 1, "zh-Hans", "图书馆已开放", 0)
        assertEquals("succeeded", view(id).jobState)
        assertTrue(repo.failures(10).isEmpty())
        queue.retry(id)
        tick()
        assertEquals(2, requests.size)
    }

    @Test fun retryingFailedLongRedoReusesItsSectionsAndKeepsOldReadingUntilCompletion() = withFixture {
        val id = save("redo-sections",
            (1..80).joinToString("\n\n") { "Section $it records a distinct observation inside the library." },
            title = "Library Progress Report")
        queue.manual(id, ArticleAiMode.TRANSLATION)
        tick()
        val old = assertNotNull(view(id).translation)
        requests.clear()
        translated = "新版译文"
        beforeResponse = { if (requests.size == 2) error("lost response") }
        queue.manual(id, ArticleAiMode.TRANSLATION, redo = true)
        tick()
        assertEquals(old, view(id).translation)
        val completed = requests.first().second.body
        beforeResponse = {}
        queue.retry(id)
        tick()
        assertEquals(1, requests.count { it.second.body == completed })
        assertEquals(1, requests.count { it.second.title != null })
        assertNotEquals(old, view(id).translation)
    }

    @Test fun automaticBackfillSurvivesNormalHealthChecksWithoutEnablingHistory() = withFixture {
        clock = kotlinx.datetime.Clock.System.now().toEpochMilliseconds()
        val id = save("two-day-old", "The whole article is saved locally.", title = "Library Reopens Today")
        driver.execute(null, "UPDATE article SET created_at = ${clock - 2 * 86_400_000L} WHERE id = $id", 0)
        repeat(2) { queue.repairUnavailableWake(); queue.ensureEligibleHistoryWake() }
        assertEquals(0, queue.historyStatus().waiting)
        repeat(2) { tick() }
        assertNotNull(view(id).translatedTitle)
        assertNotNull(view(id).translation)
    }

    @Test fun completedBackfillPageDoesNotConsumeTheAllowanceForTheNextPage() = withFixture {
        clock = kotlinx.datetime.Clock.System.now().toEpochMilliseconds()
        val id = save("behind-complete-page", "", title = "Some News Is Waiting")
        repeat(16) { save("already-readable-$it", "", title = "已是中文标题") }
        repeat(2) { queue.repairUnavailableWake(); queue.ensureEligibleHistoryWake() }
        tick()
        assertNotNull(view(id).translatedTitle)
    }

    @Test fun laterBackfillCanFindNewRowsAfterReachingTheEnd() = withFixture {
        clock = kotlinx.datetime.Clock.System.now().toEpochMilliseconds()
        queue.ensureEligibleHistoryWake()
        clock += 86_400_000L
        val id = save("next-day", "", title = "Another Local Headline")
        queue.ensureEligibleHistoryWake()
        tick()
        assertNotNull(view(id).translatedTitle)
    }

    @Test fun anIndependentRssDescriptionIsTranslatedWithoutSuppressingSummaryGeneration() = withFixture {
        val body = "这是设施更新的完整中文报道，涉及年度维护、馆藏搬迁和开放时间安排。".repeat(14)
        val description = "Entry is free on Friday."
        val remote = com.dailysatori.service.remotenews.parseRemoteFeedArticles("""
            <rss version="2.0" xmlns:content="http://purl.org/rss/1.0/modules/content/"><channel><item>
            <title>图书馆动态</title><link>https://example.com/rss-description</link>
            <description>$description</description><content:encoded><![CDATA[$body]]></content:encoded>
            </item></channel></rss>
        """.trimIndent(), "https://example.com/feed", 1).single()
        assertNull(remote.summary)
        val row = articles.saveRemoteArticleForSync(remote)!!.article.let { articles.getById(it.id)!! }
        repo.record(row, remote)
        queue.onNewBody(row, listFirst = true)
        tick()
        assertEquals(description, requests.single().second.body)
        assertNull(view(row.id).summary)
        tick()
        assertEquals(listOf(ArticleAiMode.TRANSLATION, ArticleAiMode.SUMMARY), requests.map { it.first })
        assertEquals("中文摘要", view(row.id).summary)
    }

    @Test fun singleWordTitleIsTranslatableAndTitleOnlyPreviewHasNoBodyWork() = withFixture {
        val single = save("single-word", "", title = "Earthquake")
        queue.onNewBody(articles.getById(single)!!, listFirst = true)
        tick()
        assertEquals("Earthquake", requests.single().second.title)
        val duplicate = save("duplicate-title", "School opens again", title = "School opens again",
            bodyKind = ArticleBodyKind.PREVIEW)
        queue.onNewBody(articles.getById(duplicate)!!, listFirst = true)
        tick()
        assertEquals("School opens again", requests.last().second.title)
        assertFalse(view(duplicate).translationPending)
        assertNull(view(duplicate).translation)
    }

    @Test fun introductionOnlyKeepsRawSourceAlongsideItsTranslation() = withFixture {
        val intro = "Readers can visit freely on Friday."
        val id = save("description-original", "", summary = intro, title = "开放通知")
        queue.manual(id, ArticleAiMode.TRANSLATION)
        tick()
        assertNotNull(view(id).excerptTranslation)
        assertEquals(intro, view(id).original)
        assertNull(view(id).translation)
    }

    @Test fun v68FeedStagingUpgradeKeepsOldRowsAndPersistsNewDescriptions() = withFixture {
        val sources = RemoteNewsSourceRepository(db)
        sources.save(null, "Fixture", "https://example.com/feed", "", enabled = true)
        val source = sources.getAll().single().id
        driver.execute(null, "ALTER TABLE remote_feed_staged_article DROP COLUMN source_description", 0)
        driver.execute(null, "INSERT INTO remote_feed_staged_article (remote_source_id,generation,remote_article_id,content,created_at) " +
            "VALUES ($source,1,1,'Existing body.',0)", 0)
        settings.upsert(SettingKeys.schemaVersion, "68")
        DatabaseMigration(driver, settings).runMigrations()
        val staged = RemoteFeedSyncStateRepository(db)
        val remote = RemoteArticle(2, "Library entry", content = "The body stays distinct.", description = "Entry is free.")
        staged.stageArticles(source, 1, "https://example.com/feed", 1, listOf(remote), clock)
        val restored = staged.stagedArticles(source, 1).map { it.article }
        assertEquals("Existing body.", restored[0].content)
        assertEquals("Entry is free.", restored[1].description)
        assertNull(restored[1].summary)
    }

    @Test fun recentBackfillIsBoundedAndDoesNotRunWhileTheUserPaused() = withFixture {
        clock = kotlinx.datetime.Clock.System.now().toEpochMilliseconds()
        val old = save("old-title", "", title = "An Old Headline")
        driver.execute(null, "UPDATE article SET pub_date = 1 WHERE id = $old", 0)
        repeat(19) { save("recent-$it", "", title = "Recent headline number $it") }
        repo.block("user_cancelled")
        queue.ensureEligibleHistoryWake()
        assertEquals(0L, queuedJobCount())
        repo.block("")
        repeat(2) { queue.ensureEligibleHistoryWake() }
        assertEquals(16L, queuedJobCount())
        assertNull(jobSnapshot(old))
        assertTrue(requests.isEmpty(), "admission does not call the provider")
    }

    @Test fun rateLimitAfterAPaidSectionNeverReplaysTheArticle() = withFixture {
        val id = save("partially-paid", "A complete sentence in a long article. ".repeat(600).trim())
        queue.manual(id, ArticleAiMode.BOTH, redo = true)
        beforeResponse = { if (requests.size == 2) throw AiHttpFailure(429, clock + 120_000L) }
        tick()
        assertEquals("failed", view(id).jobState)
        assertEquals("", repo.blocked())
        clock += 130_000L
        tick()
        assertEquals(2, requests.size, "the already paid first section must never be replayed")
    }

    @Test fun laterNewIntentCanWakeWhenOnlyOldAutomaticJobsWereRetained() = withFixture {
        clock = kotlinx.datetime.Clock.System.now().toEpochMilliseconds()
        val old = save("old-new", "A retained automatic article that has become too old for the fresh queue.")
        queue.onNewBody(articles.getById(old)!!)
        driver.execute(null, "UPDATE article SET created_at=1 WHERE id=$old", 0)
        driver.execute(null, "DELETE FROM async_task", 0)
        repo.block("wake_unavailable")
        assertNull(queue.repairUnavailableWake())
        val fresh = save("arrives-after-orphan", "A distinct fresh article that arrives after an empty recovery.")
        queue.onNewBody(articles.getById(fresh)!!)
        val wake = pendingWakeIds().single()
        val runner = AsyncTaskRunner(tasks, AsyncTaskHandlerRegistry(listOf(queue)))
        assertEquals(AsyncTaskRunOutcome.Succeeded, runner.run(wake))
        assertNotNull(view(fresh).translation)
        assertEquals("queued", view(old).jobState)
        assertEquals(1, requests.size)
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
        beforeResponse = { translated = "译文片段${requests.size}" }
        queue.manual(id, ArticleAiMode.BOTH, redo = true)
        tick()
        val translated = requests.filter { it.first.translation }.map { it.second }
        assertTrue(translated.size > 1)
        assertEquals(body, translated.joinToString(" ") { it.body })
        val result = view(id)
        assertEquals(body, result.original)
        assertFalse(result.summaryPartial)
        assertFalse(result.translationPartial)
        assertEquals((1..translated.size).joinToString(" ") { "译文片段$it" }, result.translation,
            "every section is published in order without inventing a paragraph break in the single source paragraph")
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

    private fun withFixture(block: suspend ArticleAiQueueFixture.() -> Unit) = withArticleAiFixture(block)
}
