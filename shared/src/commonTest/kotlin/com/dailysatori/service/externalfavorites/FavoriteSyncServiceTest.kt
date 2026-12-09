package com.dailysatori.service.externalfavorites

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import com.dailysatori.data.repository.ArticleRepository
import com.dailysatori.data.repository.ExternalFavoriteItemRepository
import com.dailysatori.data.repository.ExternalFavoriteSourceRepository
import com.dailysatori.shared.db.Ai_config
import com.dailysatori.shared.db.DailySatoriDatabase
import com.dailysatori.shared.db.External_favorite_source
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class FavoriteSyncServiceTest {
    @Test
    fun legacyXWithoutRssStopsBeforeConnectorForManualAutomaticAndRetry() = runBlocking {
        withRepositories { _, sources, items, _ ->
            val sourceId = saveXSource(sources)
            items.upsertDraft(sourceId, xDraft("111"))
            val before = sources.getById(sourceId)!!
            val connector = MigrationBlockingConnector()

            val service = FavoriteSyncService(
                sources, items, FavoriteConnectorRegistry(listOf(connector)),
            )
            for ((mode, automatic) in listOf(
                FavoriteSyncMode.sync to false,
                FavoriteSyncMode.sync to true,
                FavoriteSyncMode.retry_failed to false,
            )) {
                assertFailsWith<FavoriteRssRequiredException> {
                    service.syncSource(sourceId, mode, automatic = automatic)
                }
            }

            assertEquals(0, connector.fetchCalls)
            assertEquals(0, connector.refreshCalls)
            val after = sources.getById(sourceId)!!
            assertEquals(before.auth_json, after.auth_json)
            assertEquals(before.config_json, after.config_json)
            assertEquals("rss_required", after.status)
            assertEquals("rss_required", after.last_error_code)
            assertEquals(1, items.countBySource(sourceId).toInt())
        }
    }

    @Test
    fun legacyXWithoutRssMakesZeroOfficialHttpRequestsWithTheRealConnector() = runBlocking {
        withRepositories { _, sources, items, _ ->
            val sourceId = saveXSource(sources)
            items.upsertDraft(sourceId, xDraft("111"))
            val before = sources.getById(sourceId)!!
            val requests = mutableListOf<String>()
            HttpClient(MockEngine { request ->
                requests += request.url.toString()
                respond("{}")
            }).use { http ->
                val connector = XBookmarksConnector(client = http, sourceRepository = sources)
                val service = FavoriteSyncService(
                    sources, items, FavoriteConnectorRegistry(listOf(connector)),
                )
                assertFailsWith<FavoriteRssRequiredException> {
                    service.syncSource(sourceId, FavoriteSyncMode.sync, automatic = true)
                }
            }
            assertTrue(requests.isEmpty())
            val after = sources.getById(sourceId)!!
            assertEquals(before.auth_json, after.auth_json)
            assertEquals(before.config_json, after.config_json)
            assertEquals("rss_required", after.status)
            assertEquals(1, items.countBySource(sourceId).toInt())
        }
    }

    @Test
    fun deferredRetryRequeuesFailedItemsWithoutRepeatingCompletedAiOrFetching() = runBlocking {
        withRepositories { _, sources, items, articles ->
            val sourceId = saveXSource(sources)
            repeat(23) { items.upsertDraft(sourceId, xDraft("retry-$it")) }
            ExternalFavoriteImporter(items, articles).importPendingForSource(sourceId, 30)
            items.getBySource(sourceId).forEach { items.markAiState(it.id, "failed", "ai_failed", "timeout") }
            val completed = items.getBySource(sourceId).first()
            items.markAiState(completed.id, "completed")
            val connector = FakeConnector(pages = emptyList())
            FavoriteSyncService(sources, items, FavoriteConnectorRegistry(listOf(connector)))
                .syncSource(sourceId, FavoriteSyncMode.retry_failed, deferOrganization = true)
            assertEquals(0, connector.fetchCalls)
            assertEquals(22, items.pendingAiBySource(sourceId, 30).size)
            assertEquals("completed", items.getBySourceExternalId(sourceId, completed.external_id)!!.ai_status)
        }
    }

    @Test
    fun organizerDoesNotOverwriteContentUpdatedWhileAiWasRunning() = runBlocking {
        withRepositories { _, sources, items, articles ->
            val sourceId = saveXSource(sources)
            items.upsertDraft(sourceId, xDraft("changed", text = "old"))
            ExternalFavoriteImporter(items, articles).importPendingForSource(sourceId, 10)
            ExternalFavoriteAiOrganizer(items, articles, generateAnalysis = {
                items.upsertDraft(sourceId, xDraft("changed", text = "new"))
                ExternalFavoriteAiAnalysis("过期结果", "旧摘要", "旧正文")
            }).organizePendingForSource(sourceId)
            assertEquals("pending", items.getBySource(sourceId).single().ai_status)
            assertFalse(articles.getByUrl("https://x.com/daily/status/changed")!!.ai_markdown_content.orEmpty().contains("旧正文"))
        }
    }

    private class IdentityRecordingHttpLogger : FavoriteSyncHttpLogger {
        data class Request(val label: String, val requestId: String?, val attempt: Int?, val kind: String?)
        data class Response(val label: String, val status: Int, val requestId: String?, val attempt: Int?, val kind: String?)

        val requests = mutableListOf<Request>()
        val responses = mutableListOf<Response>()

        override fun logRequest(
            taskId: Long?,
            label: String,
            method: String,
            url: String,
            parameters: Map<String, String>,
            requestId: String?,
            attempt: Int?,
            kind: String?,
        ) {
            requests += Request(label, requestId, attempt, kind)
        }

        override fun logResponse(
            taskId: Long?,
            label: String,
            statusCode: Int,
            headers: Map<String, String>,
            body: String,
            requestId: String?,
            attempt: Int?,
            kind: String?,
        ) {
            responses += Response(label, statusCode, requestId, attempt, kind)
        }
    }

    private suspend fun organizeWithRecordingLogger(
        items: ExternalFavoriteItemRepository,
        articles: ArticleRepository,
        sourceId: Long,
        logger: IdentityRecordingHttpLogger,
        organizer: ExternalFavoriteAiOrganizer,
    ): Int = organizer.organizePendingForSource(sourceId, httpLogger = logger, taskId = 1)

    @Test
    fun aiOrganizationSharesOneIdentityAcrossEachItemsRequestAndSuccess() = runBlocking {
        withRepositories { _, sources, items, articles ->
            val sourceId = saveXSource(sources)
            repeat(2) { items.upsertDraft(sourceId, xDraft("ai-" + it)) }
            ExternalFavoriteImporter(items, articles).importPendingForSource(sourceId, 10)
            val logger = IdentityRecordingHttpLogger()
            val organizer = ExternalFavoriteAiOrganizer(items, articles, generateAnalysis = {
                ExternalFavoriteAiAnalysis("标题", "摘要", "正文")
            })

            organizeWithRecordingLogger(items, articles, sourceId, logger, organizer)

            val requests = logger.requests.filter { it.label == "external_favorite_ai" }
            val responses = logger.responses.filter { it.label == "external_favorite_ai" }
            assertEquals(2, requests.size)
            assertEquals(2, responses.size)
            assertTrue(requests.all { !it.requestId.isNullOrBlank() })
            assertTrue(requests.all { it.attempt == 1 })
            assertTrue(responses.all { it.status == 200 && it.attempt == 1 })
            assertEquals(
                requests.map { it.requestId }.toSet(),
                responses.map { it.requestId }.toSet(),
                "each item's request and success share one identity",
            )
            assertEquals(2, requests.map { it.requestId }.distinct().size, "concurrent items never share an id")
            assertTrue(requests.all { it.kind == com.dailysatori.service.diagnostics.TASK_HTTP_KIND_BUSINESS_RESULT })
            assertTrue(responses.all { it.kind == com.dailysatori.service.diagnostics.TASK_HTTP_KIND_BUSINESS_RESULT })
        }
    }

    @Test
    fun aiOrganizationFailureSharesTheRequestIdentity() = runBlocking {
        withRepositories { _, sources, items, articles ->
            val sourceId = saveXSource(sources)
            items.upsertDraft(sourceId, xDraft("ai-failure"))
            ExternalFavoriteImporter(items, articles).importPendingForSource(sourceId, 10)
            val logger = IdentityRecordingHttpLogger()
            val organizer = ExternalFavoriteAiOrganizer(items, articles, generateAnalysis = {
                throw IllegalArgumentException("boom")
            })

            organizeWithRecordingLogger(items, articles, sourceId, logger, organizer)

            val requests = logger.requests.filter { it.label == "external_favorite_ai" }
            val responses = logger.responses.filter { it.label == "external_favorite_ai" }
            assertEquals(1, requests.size)
            assertEquals(1, responses.size)
            assertEquals(requests.single().requestId, responses.single().requestId)
            assertEquals(599, responses.single().status)
            assertEquals(1, requests.single().attempt)
            assertEquals(
                com.dailysatori.service.diagnostics.TASK_HTTP_KIND_BUSINESS_RESULT,
                requests.single().kind,
            )
        }
    }

    @Test
    fun aiOrganizationTimeoutWritesOnePairedOutcomeInsteadOfAnOrphanRequest() = runBlocking {
        withRepositories { _, sources, items, articles ->
            val sourceId = saveXSource(sources)
            items.upsertDraft(sourceId, xDraft("ai-timeout"))
            ExternalFavoriteImporter(items, articles).importPendingForSource(sourceId, 10)
            val logger = IdentityRecordingHttpLogger()
            val organizer = ExternalFavoriteAiOrganizer(items, articles, itemTimeoutMs = 50, generateAnalysis = {
                delay(1_000)
                ExternalFavoriteAiAnalysis("标题", "摘要", "正文")
            })

            organizeWithRecordingLogger(items, articles, sourceId, logger, organizer)

            val requests = logger.requests.filter { it.label == "external_favorite_ai" }
            val responses = logger.responses.filter { it.label == "external_favorite_ai" }
            assertEquals(1, requests.size)
            assertEquals(1, responses.size)
            assertEquals(requests.single().requestId, responses.single().requestId)
            assertEquals(599, responses.single().status)
        }
    }

    @Test
    fun aiOrganizationProviderRejectionKeepsTheRealStatusWithTheSameIdentity() = runBlocking {
        withRepositories { _, sources, items, articles ->
            val sourceId = saveXSource(sources)
            items.upsertDraft(sourceId, xDraft("ai-429"))
            ExternalFavoriteImporter(items, articles).importPendingForSource(sourceId, 10)
            val logger = IdentityRecordingHttpLogger()
            val organizer = ExternalFavoriteAiOrganizer(items, articles, generateAnalysis = {
                throw com.dailysatori.service.ai.AiHttpFailure(429, null)
            })

            assertFailsWith<com.dailysatori.service.ai.AiHttpFailure> {
                organizeWithRecordingLogger(items, articles, sourceId, logger, organizer)
            }

            val requests = logger.requests.filter { it.label == "external_favorite_ai" }
            val responses = logger.responses.filter { it.label == "external_favorite_ai" }
            assertEquals(1, requests.size)
            assertEquals(1, responses.size)
            assertEquals(requests.single().requestId, responses.single().requestId)
            assertEquals(429, responses.single().status, "a real provider status is never replaced by 200/599")
        }
    }

    @Test
    fun deferredSyncImportsWithoutRunningAiOrGlobalRepairs() = runBlocking {
        withRepositories { _, sources, items, articles ->
            val sourceId = saveXSource(sources)
            val service = FavoriteSyncService(sources, items,
                FavoriteConnectorRegistry(listOf(FakeConnector(pages = listOf(FavoriteFetchPage(listOf(xDraft("new")), null))))),
                importer = ExternalFavoriteImporter(items, articles),
                organizePendingForSource = { _, _ -> error("AI must run separately") },
                repairImportedArticleCovers = { error("No global repairs during sync") },
            )
            service.syncSource(sourceId, FavoriteSyncMode.sync, deferOrganization = true)
            assertEquals("imported", items.getBySource(sourceId).single().import_status)
            assertEquals("pending", items.getBySource(sourceId).single().ai_status)
            assertEquals("idle", sources.getById(sourceId)!!.status)
        }
    }

    @Test
    fun organizerBoundsIndividualWorkAndReportsSavedProgress() = runBlocking {
        withRepositories { _, sources, items, articles ->
            val sourceId = saveXSource(sources)
            listOf("fast", "blocked").forEach { items.upsertDraft(sourceId, xDraft(it, text = it)) }
            ExternalFavoriteImporter(items, articles).importPendingForSource(sourceId, 10)
            val progress = mutableListOf<ExternalFavoriteAiProgress>()
            val organizer = ExternalFavoriteAiOrganizer(items, articles, itemTimeoutMs = 50, generateAnalysis = {
                if (it.text == "blocked") kotlinx.coroutines.awaitCancellation()
                ExternalFavoriteAiAnalysis("已整理", "摘要", "正文")
            })
            organizer.organizePendingForSource(sourceId, taskId = 1, onProgress = { update ->
                assertTrue(items.getBySource(sourceId).first { it.id == update.itemId }.ai_status != "pending")
                progress += update
            })
            assertEquals(listOf(1, 2), progress.map { it.processed })
            assertEquals(1, progress.last().failed)
            assertEquals("failed", items.getBySource(sourceId).first { it.external_id == "blocked" }.ai_status)
            assertEquals(0, organizer.organizePendingForSource(sourceId))
        }
    }

    @Test
    fun organizerSavesFinishedItemsBeforeAnotherItemFinishes() = runBlocking {
        withRepositories { _, sources, items, articles ->
            val sourceId = saveXSource(sources)
            listOf("fast", "blocked").forEach { id -> items.upsertDraft(sourceId, xDraft(id, text = id)) }
            ExternalFavoriteImporter(items, articles).importPendingForSource(sourceId, 10)
            val job = async {
                ExternalFavoriteAiOrganizer(items, articles, generateAnalysis = {
                    if (it.text == "blocked") kotlinx.coroutines.awaitCancellation()
                    ExternalFavoriteAiAnalysis("已整理", "摘要", "正文")
                }).organizePendingForSource(sourceId)
            }
            try {
                delay(100)
                assertEquals("completed", items.getBySource(sourceId).first { it.external_id == "fast" }.ai_status)
                assertEquals("pending", items.getBySource(sourceId).first { it.external_id == "blocked" }.ai_status)
            } finally {
                job.cancel()
                job.join()
            }
        }
    }

    @Test
    fun automaticResumedLatestScanStillHonorsDailyBudget() = runBlocking {
        withRepositories { _, sources, items, _ ->
            val sourceId = saveXSource(sources, configJson = """{"x_latest_cursor":"resume"}""")
            val connector = FakeConnector(pages = listOf(FavoriteFetchPage(listOf(xDraft("100")), null)))
            val service = FavoriteSyncService(sources, items, FavoriteConnectorRegistry(listOf(connector)))
            service.syncSource(sourceId, FavoriteSyncMode.sync, automatic = true)
            service.syncSource(sourceId, FavoriteSyncMode.sync, automatic = true)
            assertEquals(listOf<String?>("resume"), connector.cursors)
        }
    }

    @Test
    fun automaticSyncDoesNotFetchWhenIntervalIsDisabled() = runBlocking {
        withRepositories { _, sources, items, _ ->
            val sourceId = sources.save(
                provider = "x", displayName = "X", accountId = "disabled-auto",
                accountName = "daily", authJson = "{}", syncIntervalMinutes = 0,
            )
            val connector = FakeConnector(pages = emptyList(), failOnFetch = true)
            FavoriteSyncService(sources, items, FavoriteConnectorRegistry(listOf(connector)))
                .syncSource(sourceId, FavoriteSyncMode.sync, automatic = true)
            assertEquals(0, connector.fetchCalls)
        }
    }

    @Test
    fun repeatedPaginationTokenStopsWithoutDiscardingCheckpoint() = runBlocking {
        withRepositories { _, sources, items, _ ->
            val sourceId = saveXSource(sources, configJson = """{"x_latest_cursor":"stuck"}""")
            val connector = FakeConnector(pages = listOf(FavoriteFetchPage(listOf(xDraft("123")), "stuck")))
            val service = FavoriteSyncService(sources, items, FavoriteConnectorRegistry(listOf(connector)))
            assertFailsWith<IllegalArgumentException> { service.syncSource(sourceId, FavoriteSyncMode.sync) }
            assertEquals(1, connector.fetchCalls)
            assertTrue(sources.getById(sourceId)!!.config_json.contains("stuck"))
        }
    }

    @Test
    fun latestScanResumesAfterThreePagesWithoutRepeatingHead() = runBlocking {
        withRepositories { _, sources, items, _ ->
            val sourceId = saveXSource(sources)
            val connector = FakeConnector(
                capabilities = xCapabilities(50, 5000),
                pages = (1..4).map { page -> FavoriteFetchPage(
                    (1..20).map { xDraft("${page * 100 + it}") },
                    if (page == 4) null else "page-${page + 1}",
                ) },
            )
            val service = FavoriteSyncService(sources, items, FavoriteConnectorRegistry(listOf(connector)))
            service.syncSource(sourceId, FavoriteSyncMode.sync)
            assertEquals(3, connector.fetchCalls)
            assertTrue(sources.getById(sourceId)!!.config_json.contains("\"x_latest_cursor\":\"page-4\""))
            assertTrue(sources.getById(sourceId)!!.config_json.contains("\"history_complete\":false"))
            service.syncSource(sourceId, FavoriteSyncMode.sync)
            assertEquals(listOf(null, "page-2", "page-3", "page-4"), connector.cursors)
            assertEquals(80, items.getBySource(sourceId).size)
            assertTrue(sources.getById(sourceId)!!.config_json.contains("\"history_complete\":true"))
        }
    }

    @Test
    fun latestRateLimitPreservesCursorAndAlreadySavedItems() = runBlocking {
        withRepositories { _, sources, items, _ ->
            val sourceId = saveXSource(sources)
            val first = FakeConnector(pages = listOf(FavoriteFetchPage(listOf(xDraft("101")), "page-2")), failWithRateLimitOnFetch = 2)
            val service = FavoriteSyncService(sources, items, FavoriteConnectorRegistry(listOf(first)))
            assertFailsWith<XFavoriteRateLimitException> { service.syncSource(sourceId, FavoriteSyncMode.sync) }
            assertEquals(1, items.getBySource(sourceId).size)
            assertTrue(sources.getById(sourceId)!!.config_json.contains("\"x_latest_cursor\":\"page-2\""))
            val resumed = FakeConnector(pages = listOf(FavoriteFetchPage(listOf(xDraft("100")), null)))
            FavoriteSyncService(sources, items, FavoriteConnectorRegistry(listOf(resumed)))
                .syncSource(sourceId, FavoriteSyncMode.sync)
            assertEquals(listOf<String?>("page-2"), resumed.cursors)
            assertEquals(2, items.getBySource(sourceId).size)
        }
    }

    @Test
    fun boundedHistoryResumesDirectlyAndPreservesLatestCompletion() = runBlocking {
        withRepositories { _, sources, items, _ ->
            val sourceId = saveXSource(sources, configJson = """{"history_cursor":"page-10","latest_check_complete":true}""")
            val connector = FakeConnector(capabilities = xCapabilities(50, 5000), pages = listOf(
                FavoriteFetchPage(listOf(xDraft("100")), "page-11"),
                FavoriteFetchPage(listOf(xDraft("99")), "page-12"),
            ))
            FavoriteSyncService(sources, items, FavoriteConnectorRegistry(listOf(connector)))
                .syncSource(sourceId, FavoriteSyncMode.history, historyBatch = true)
            assertEquals(listOf<String?>("page-10", "page-11"), connector.cursors)
            val config = sources.getById(sourceId)!!.config_json
            assertTrue(config.contains("\"latest_check_complete\":true"))
            assertTrue(config.contains("\"history_cursor\":\"page-12\""))
            assertTrue(config.contains("\"history_complete\":false"))
        }
    }

    @Test
    fun newlyBookmarkedOldTweetIsAddedBeforeSavedBoundary() = runBlocking {
        withRepositories { _, sources, items, _ ->
            val sourceId = saveXSource(sources, configJson = """{"x_latest_boundary":["200"],"history_cursor":"old-page"}""")
            items.upsertDraft(sourceId, xDraft("200"))
            val connector = FakeConnector(pages = listOf(FavoriteFetchPage(listOf(xDraft("150"), xDraft("200")), "page-2")))
            val progress = mutableListOf<FavoriteSyncProgress>()
            FavoriteSyncService(sources, items, FavoriteConnectorRegistry(listOf(connector)))
                .syncSource(sourceId, FavoriteSyncMode.sync) { progress += it }
            assertEquals(1, connector.fetchCalls)
            assertEquals(1, progress.last().addedItems)
            assertEquals(1, progress.last().existingItems)
            assertTrue(progress.last().latestComplete)
            assertFalse(progress.last().historyComplete)
            assertTrue(sources.getById(sourceId)!!.config_json.contains("old-page"))
        }
    }

    @Test
    fun manualSyncStopsAtKnownPagesWhenNumericAnchorIsAbsent() = runBlocking {
        withRepositories { _, sources, items, _ ->
            val sourceId = saveXSource(sources)
            items.upsertDraft(sourceId, xDraft("999999"))
            val pages = (0 until 50).map { page ->
                val drafts = (0 until 20).map { offset -> xDraft("${10000 - page * 20 - offset}") }
                drafts.forEach { items.upsertDraft(sourceId, it) }
                FavoriteFetchPage(drafts, "page-${page + 2}")
            }
            val runs = (1..2).map { run ->
                val connector = FakeConnector(
                    capabilities = xCapabilities(maxPagesPerRun = 50, maxItemsPerRun = 5000),
                    pages = pages,
                )
                FavoriteSyncService(
                    sourceRepo = sources,
                    itemRepo = items,
                    registry = FavoriteConnectorRegistry(listOf(connector)),
                    importPending = { 0 },
                    organizePending = { 0 },
                ).syncSource(sourceId, FavoriteSyncMode.sync)
                assertEquals(if (run == 1) 2 else 1, connector.fetchCalls)
                assertEquals(if (run == 1) 40L else 20L, sources.getById(sourceId)!!.last_items_seen_count)
                assertEquals(1001, items.getBySource(sourceId).size)
                assertTrue(sources.getById(sourceId)!!.config_json.contains("page-3"))
                connector.cursors
            }
            assertEquals(runs.first().take(1), runs.last())
            assertEquals(null, runs.last().first())
        }
    }

    @Test
    fun automaticXSyncProbesOncePerUtcDayAndSkipsFullFetchWhenHeadIsKnown() = runBlocking {
        withRepositories { _, sources, items, _ ->
            val sourceId = saveXSource(sources)
            items.upsertDraft(sourceId, xDraft("known-head"))
            val connector = AutomaticProbeConnector(
                probe = FavoriteFetchPage(listOf(xDraft("known-head")), null),
            )
            val service = FavoriteSyncService(
                sourceRepo = sources,
                itemRepo = items,
                registry = FavoriteConnectorRegistry(listOf(connector)),
                importPendingForSource = { _, _ -> 0 },
                organizePendingForSource = { _, _ -> 0 },
                nowMs = { 1_787_529_600_000L },
            )

            service.syncSource(sourceId, FavoriteSyncMode.sync, automatic = true)
            service.syncSource(sourceId, FavoriteSyncMode.sync, automatic = true)

            assertEquals(1, connector.probeCalls)
            assertEquals(0, connector.fetchCalls)
            assertTrue(sources.getById(sourceId)!!.config_json.contains("\"x_auto_sync_utc_day\":\"2026-08-24\""))
        }
    }

    @Test
    fun automaticXSyncFetchesDetailsOnlyWhenProbeFindsUnknownBookmark() = runBlocking {
        withRepositories { _, sources, items, _ ->
            val sourceId = saveXSource(sources)
            items.upsertDraft(sourceId, xDraft("known"))
            val connector = AutomaticProbeConnector(
                probe = FavoriteFetchPage(listOf(xDraft("new"), xDraft("known")), null),
                pages = listOf(FavoriteFetchPage(listOf(xDraft("new"), xDraft("known")), "cursor-2")),
            )
            val service = FavoriteSyncService(
                sourceRepo = sources,
                itemRepo = items,
                registry = FavoriteConnectorRegistry(listOf(connector)),
                importPendingForSource = { _, _ -> 0 },
                organizePendingForSource = { _, _ -> 0 },
                nowMs = { 1_787_529_600_000L },
            )

            service.syncSource(sourceId, FavoriteSyncMode.sync, automatic = true)

            assertEquals(1, connector.probeCalls)
            assertEquals(1, connector.fetchCalls)
            assertEquals(listOf("known", "new"), items.getBySource(sourceId).map { it.external_id }.sorted())
        }
    }

    @Test
    fun automaticXSyncDoesNotRepeatPaidProbeWhenLocalWorkFails() = runBlocking {
        withRepositories { _, sources, items, _ ->
            val sourceId = saveXSource(sources)
            items.upsertDraft(sourceId, xDraft("known-head"))
            val connector = AutomaticProbeConnector(
                probe = FavoriteFetchPage(listOf(xDraft("known-head")), null),
            )
            val service = FavoriteSyncService(
                sourceRepo = sources,
                itemRepo = items,
                registry = FavoriteConnectorRegistry(listOf(connector)),
                importPendingForSource = { _, _ -> 0 },
                organizePendingForSource = { _, _ -> 0 },
                repairImportedPlaceholderArticles = { error("local repair failed") },
                nowMs = { 1_787_529_600_000L },
            )

            assertFailsWith<IllegalStateException> {
                service.syncSource(sourceId, FavoriteSyncMode.sync, automatic = true)
            }
            service.syncSource(sourceId, FavoriteSyncMode.sync, automatic = true)

            assertEquals(1, connector.probeCalls)
        }
    }

    @Test
    fun successfulManualXSyncSuppressesSameDayAutomaticProbe() = runBlocking {
        withRepositories { _, sources, items, _ ->
            val sourceId = saveXSource(sources)
            val connector = AutomaticProbeConnector(
                probe = FavoriteFetchPage(listOf(xDraft("manual-item")), null),
                pages = listOf(FavoriteFetchPage(listOf(xDraft("manual-item")), null)),
            )
            val service = FavoriteSyncService(
                sourceRepo = sources,
                itemRepo = items,
                registry = FavoriteConnectorRegistry(listOf(connector)),
                importPendingForSource = { _, _ -> 0 },
                organizePendingForSource = { _, _ -> 0 },
                nowMs = { 1_787_529_600_000L },
            )

            service.syncSource(sourceId, FavoriteSyncMode.sync)
            service.syncSource(sourceId, FavoriteSyncMode.sync, automatic = true)

            assertEquals(1, connector.fetchCalls)
            assertEquals(0, connector.probeCalls)
        }
    }

    @Test
    fun incrementalSyncBoundsRemoteAndAiWorkSoAnotherSourceCanRun() = runBlocking {
        withRepositories { _, sources, items, _ ->
            val sourceId = saveXSource(sources)
            val pages = (1..7).map { page ->
                FavoriteFetchPage(
                    items = (1..20).map { item -> xDraft("${page}_$item") },
                    nextCursor = "cursor-${page + 1}",
                )
            }
            val connector = FakeConnector(
                capabilities = xCapabilities(maxPagesPerRun = 5, maxItemsPerRun = 400),
                pages = pages,
            )
            var organizeLimit = -1L
            val service = FavoriteSyncService(
                sourceRepo = sources,
                itemRepo = items,
                registry = FavoriteConnectorRegistry(listOf(connector)),
                importPendingForSource = { _, limit -> limit.toInt() },
                organizePendingForSource = { _, limit ->
                    organizeLimit = limit
                    0
                },
            )

            service.syncSource(sourceId, FavoriteSyncMode.sync)

            assertEquals(3, connector.fetchCalls)
            assertEquals(60, items.getBySource(sourceId).size)
            assertEquals(20L, organizeLimit)
            assertTrue(sources.getById(sourceId)!!.config_json.contains("\"history_complete\":false"))
        }
    }

    @Test
    fun recentSyncUsesConnectorLimitsAndUpsertsItems() = runBlocking {
        withRepositories { _, sources, items, _ ->
            val sourceId = saveXSource(sources)
            val connector = FakeConnector(
                capabilities = xCapabilities(maxPagesPerRun = 2, maxItemsPerRun = 10),
                pages = listOf(
                    FavoriteFetchPage(listOf(xDraft("post-1")), "cursor-2"),
                    FavoriteFetchPage(listOf(xDraft("post-2")), "cursor-3"),
                    FavoriteFetchPage(listOf(xDraft("post-3")), "cursor-4"),
                ),
            )
            var imported = 0
            var organized = 0
            val service = FavoriteSyncService(
                sourceRepo = sources,
                itemRepo = items,
                registry = FavoriteConnectorRegistry(listOf(connector)),
                importPending = { limit: Long ->
                    imported += 1
                    limit.toInt()
                },
                organizePending = { limit: Long ->
                    organized += 1
                    limit.toInt()
                },
            )

            service.syncSource(sourceId, FavoriteSyncMode.recent)

            assertEquals(listOf<String?>(null), connector.cursors)
            assertEquals(listOf("post-1"), items.getBySource(sourceId).map { it.external_id }.sorted())
            assertEquals(1, imported)
            assertEquals(1, organized)
            sources.getById(sourceId)!!.let { source ->
                assertEquals("idle", source.status)
                assertEquals(1, source.last_pages_seen_count)
                assertEquals(1, source.last_items_seen_count)
                assertEquals("recent", source.last_sync_mode)
                assertEquals("", source.last_error_code)
                assertEquals("", source.last_error_message)
            }
        }
    }

    @Test
    fun syncSkipsRemoteDetailForExistingCompleteFavoriteItem() = runBlocking {
        withRepositories { _, sources, items, _ ->
            val sourceId = saveXSource(sources)
            val existingDraft = xDraft("post-1", text = "Detailed saved body")
            val incomingListDraft = xDraft("post-1", text = "Short bookmark body")
            items.upsertDraft(sourceId, existingDraft)
            var shouldFetchExistingDetail: Boolean? = null
            val connector = object : FavoriteConnector {
                override val provider: String = ExternalFavoriteProvider.X.id
                override val capabilities: FavoriteConnectorCapabilities = xCapabilities(maxPagesPerRun = 1)

                override suspend fun fetchPage(
                    source: External_favorite_source,
                    cursor: String?,
                    pageSize: Int,
                    httpLogger: FavoriteSyncHttpLogger,
                    taskId: Long?,
                    shouldFetchDetail: FavoriteFetchDetailPolicy,
                    sinceExternalId: String?,
                ): FavoriteFetchPage {
                    shouldFetchExistingDetail = shouldFetchDetail(incomingListDraft)
                    return FavoriteFetchPage(listOf(incomingListDraft), null)
                }
            }
            val service = FavoriteSyncService(
                sourceRepo = sources,
                itemRepo = items,
                registry = FavoriteConnectorRegistry(listOf(connector)),
                importPending = { _: Long -> 0 },
                organizePending = { _: Long -> 0 },
            )

            service.syncSource(sourceId, FavoriteSyncMode.sync)

            assertEquals(false, shouldFetchExistingDetail)
            assertEquals("Detailed saved body", items.getBySource(sourceId).single().text)
        }
    }

    @Test
    fun syncStopsFetchingWhenSavedBookmarkBoundaryIsSeen() = runBlocking {
        withRepositories { _, sources, items, _ ->
            val sourceId = saveXSource(sources, configJson = """{"x_latest_boundary":["101","100"]}""")
            items.upsertDraft(sourceId, xDraft("100"))
            items.upsertDraft(sourceId, xDraft("101"))
            val connector = FakeConnector(
                capabilities = xCapabilities(maxPagesPerRun = 3),
                pages = listOf(
                    FavoriteFetchPage(listOf(xDraft("103"), xDraft("102")), "cursor-2"),
                    FavoriteFetchPage(listOf(xDraft("101"), xDraft("100")), "cursor-3"),
                    FavoriteFetchPage(listOf(xDraft("99")), null),
                ),
            )
            val service = FavoriteSyncService(
                sourceRepo = sources,
                itemRepo = items,
                registry = FavoriteConnectorRegistry(listOf(connector)),
                importPending = { _: Long -> 0 },
                organizePending = { _: Long -> 0 },
            )

            service.syncSource(sourceId, FavoriteSyncMode.sync)

            assertEquals(listOf<String?>(null, "cursor-2"), connector.cursors)
            assertEquals(listOf(20, 20), connector.pageSizes)
            assertEquals(listOf("102", "103"), items.getBySource(sourceId).map { it.external_id }.filter { it > "101" }.sorted())
        }
    }

    @Test
    fun syncContinuesPastUnchangedPageToFindNewlyBookmarkedOlderTweet() = runBlocking {
        withRepositories { _, sources, items, _ ->
            val sourceId = saveXSource(sources)
            items.upsertDraft(sourceId, xDraft("200"))
            items.upsertDraft(sourceId, xDraft("199"))
            items.upsertDraft(sourceId, xDraft("198"))
            val connector = FakeConnector(
                capabilities = xCapabilities(maxPagesPerRun = 3, maxItemsPerRun = 60),
                pages = listOf(
                    FavoriteFetchPage(listOf(xDraft("199"), xDraft("198")), "cursor-2"),
                    FavoriteFetchPage(listOf(xDraft("150")), null),
                ),
            )
            val service = FavoriteSyncService(
                sourceRepo = sources,
                itemRepo = items,
                registry = FavoriteConnectorRegistry(listOf(connector)),
                importPending = { _: Long -> 0 },
                organizePending = { 0 },
            )

            service.syncSource(sourceId, FavoriteSyncMode.sync)

            assertEquals(listOf<String?>(null, "cursor-2"), connector.cursors)
            assertTrue(items.getBySource(sourceId).map { it.external_id }.contains("150"))
        }
    }

    @Test
    fun fullRescanDoesNotPassSinceIdAndUsesLargerPages() = runBlocking {
        withRepositories { _, sources, items, _ ->
            val sourceId = saveXSource(sources)
            items.upsertDraft(sourceId, xDraft("101"))
            val connector = FakeConnector(
                capabilities = xCapabilities(maxPagesPerRun = 3, maxItemsPerRun = 300),
                pages = listOf(FavoriteFetchPage(listOf(xDraft("102")), null)),
            )
            val service = FavoriteSyncService(
                sourceRepo = sources,
                itemRepo = items,
                registry = FavoriteConnectorRegistry(listOf(connector)),
                importPending = { _: Long -> 0 },
                organizePending = { _: Long -> 0 },
            )

            service.syncSource(sourceId, FavoriteSyncMode.full_rescan)

            assertEquals(listOf<String?>(null), connector.sinceExternalIds)
            assertEquals(listOf(100), connector.pageSizes)
        }
    }

    @Test
    fun syncDoesNotSpendAiBudgetWhenNoFavoriteChanged() = runBlocking {
        withRepositories { _, sources, items, _ ->
            val sourceId = saveXSource(sources)
            val existingDraft = xDraft("post-1", text = "Detailed saved body")
            items.upsertDraft(sourceId, existingDraft)
            var organizeCalls = 0
            val connector = FakeConnector(
                capabilities = xCapabilities(maxPagesPerRun = 1),
                pages = listOf(FavoriteFetchPage(listOf(existingDraft), null)),
            )
            val service = FavoriteSyncService(
                sourceRepo = sources,
                itemRepo = items,
                registry = FavoriteConnectorRegistry(listOf(connector)),
                importPending = { 0 },
                organizePendingForSource = { _, _ ->
                    organizeCalls += 1
                    0
                },
            )

            service.syncSource(sourceId, FavoriteSyncMode.sync)

            assertEquals(0, organizeCalls)
        }
    }

    @Test
    fun syncUsesAllLocalWorkItemsAsAiBudgetInsteadOfCappingAtTen() = runBlocking {
        withRepositories { _, sources, items, _ ->
            val sourceId = saveXSource(sources)
            val connector = FakeConnector(
                capabilities = xCapabilities(maxPagesPerRun = 1, maxItemsPerRun = 20),
                pages = listOf(
                    FavoriteFetchPage((1..12).map { xDraft("post-$it") }, null),
                ),
            )
            var organizedLimit = 0L
            val service = FavoriteSyncService(
                sourceRepo = sources,
                itemRepo = items,
                registry = FavoriteConnectorRegistry(listOf(connector)),
                importPendingForSource = { _, limit -> limit.toInt() },
                organizePendingForSource = { _, limit ->
                    organizedLimit = limit
                    0
                },
            )

            service.syncSource(sourceId, FavoriteSyncMode.sync)

            assertTrue(organizedLimit > 10)
        }
    }

    @Test
    fun syncContinuesPendingAiItemsLeftFromEarlierRunEvenWithoutNewFavorites() = runBlocking {
        withRepositories { _, sources, items, articles ->
            val sourceId = saveXSource(sources)
            val existingDraft = xDraft("post-pending", text = "Detailed saved body")
            val (item, _) = items.upsertDraft(sourceId, existingDraft)
            val articleId = articles.insert(
                title = "Pending favorite",
                aiContent = "Detailed saved body",
                aiMarkdownContent = "# X 收藏\n\n## 原文\n\nDetailed saved body\n\n## AI 整理\n\n待整理",
                url = "https://x.com/daily/status/post-pending",
                status = "completed",
            )
            items.markImported(item.id, articleId, duplicateLinked = false)
            var organizedLimit = 0L
            val connector = FakeConnector(
                capabilities = xCapabilities(maxPagesPerRun = 1),
                pages = listOf(FavoriteFetchPage(listOf(existingDraft), null)),
            )
            val service = FavoriteSyncService(
                sourceRepo = sources,
                itemRepo = items,
                registry = FavoriteConnectorRegistry(listOf(connector)),
                importPendingForSource = { _, _ -> 0 },
                organizePendingForSource = { _, limit ->
                    organizedLimit = limit
                    0
                },
            )

            service.syncSource(sourceId, FavoriteSyncMode.sync)

            assertEquals(1, organizedLimit)
        }
    }

    @Test
    fun unifiedSyncCapsProviderPagesAndStoresBackfillCursor() = runBlocking {
        withRepositories { _, sources, items, _ ->
            val sourceId = saveXSource(sources)
            val connector = FakeConnector(
                capabilities = xCapabilities(maxPagesPerRun = 2, maxItemsPerRun = 10),
                pages = listOf(
                    FavoriteFetchPage(listOf(xDraft("post-1")), "cursor-2"),
                    FavoriteFetchPage(listOf(xDraft("post-2")), "cursor-3"),
                    FavoriteFetchPage(listOf(xDraft("post-3")), "cursor-4"),
                ),
            )
            val service = FavoriteSyncService(
                sourceRepo = sources,
                itemRepo = items,
                registry = FavoriteConnectorRegistry(listOf(connector)),
                importPending = { 0 },
                organizePending = { 0 },
            )

            service.syncSource(sourceId, FavoriteSyncMode.history)

            assertEquals(listOf(null, "cursor-2"), connector.cursors)
            assertEquals(listOf("post-1", "post-2"), items.getBySource(sourceId).map { it.external_id }.sorted())
            sources.getById(sourceId)!!.let { source ->
                assertEquals("history", source.last_sync_mode)
                assertTrue(source.config_json.contains(""""history_cursor":"cursor-3""""))
                assertTrue(source.config_json.contains(""""history_complete":false"""))
            }
        }
    }

    @Test
    fun unifiedSyncContinuesSavedBackfillCursorWhenLatestPageIsUnchanged() = runBlocking {
        withRepositories { _, sources, items, _ ->
            val sourceId = saveXSource(
                sources = sources,
                configJson = """{"history_cursor":"cursor-3","history_complete":false}""",
            )
            items.upsertDraft(sourceId, xDraft("post-1"))
            val connector = FakeConnector(
                capabilities = xCapabilities(maxPagesPerRun = 3, maxItemsPerRun = 10),
                pages = listOf(
                    FavoriteFetchPage(listOf(xDraft("post-3")), null),
                ),
            )
            val service = FavoriteSyncService(
                sourceRepo = sources,
                itemRepo = items,
                registry = FavoriteConnectorRegistry(listOf(connector)),
                importPending = { 0 },
                organizePending = { 0 },
            )

            service.syncSource(sourceId, FavoriteSyncMode.history)

            assertEquals(listOf<String?>("cursor-3"), connector.cursors)
            assertEquals(listOf("post-1", "post-3"), items.getBySource(sourceId).map { it.external_id }.sorted())
            sources.getById(sourceId)!!.let { source ->
                assertTrue(source.config_json.contains(""""history_complete":true"""))
                assertFalse(source.config_json.contains("history_cursor"))
            }
        }
    }

    @Test
    fun unifiedSyncContinuesSavedBackfillCursorEvenWhenLatestPageChanged() = runBlocking {
        withRepositories { _, sources, items, _ ->
            val sourceId = saveXSource(
                sources = sources,
                configJson = """{"history_cursor":"cursor-10","history_complete":false}""",
            )
            val connector = FakeConnector(
                capabilities = xCapabilities(maxPagesPerRun = 3, maxItemsPerRun = 100),
                pages = listOf(
                    FavoriteFetchPage(listOf(xDraft("old-post-10")), "cursor-11"),
                    FavoriteFetchPage(listOf(xDraft("old-post-11")), "cursor-12"),
                    FavoriteFetchPage(listOf(xDraft("old-post-12")), "cursor-13"),
                ),
            )
            val service = FavoriteSyncService(
                sourceRepo = sources,
                itemRepo = items,
                registry = FavoriteConnectorRegistry(listOf(connector)),
                importPending = { 0 },
                organizePending = { 0 },
            )

            service.syncSource(sourceId, FavoriteSyncMode.full_rescan)

            assertEquals(listOf<String?>("cursor-10", "cursor-11", "cursor-12"), connector.cursors)
            assertEquals(
                listOf("old-post-10", "old-post-11", "old-post-12"),
                items.getBySource(sourceId).map { it.external_id }.sorted(),
            )
            sources.getById(sourceId)!!.let { source ->
                assertTrue(source.config_json.contains(""""history_cursor":"cursor-13""""))
                assertTrue(source.config_json.contains(""""history_complete":false"""))
            }
        }
    }

    @Test
    fun unifiedSyncStartsBackfillInSameRunWhenLatestPageIsUnchangedAndNoCursorIsSaved() = runBlocking {
        withRepositories { _, sources, items, _ ->
            val sourceId = saveXSource(sources)
            items.upsertDraft(sourceId, xDraft("post-1"))
            val connector = FakeConnector(
                capabilities = xCapabilities(maxPagesPerRun = 3, maxItemsPerRun = 300),
                pages = listOf(
                    FavoriteFetchPage(listOf(xDraft("post-1")), "cursor-2"),
                    FavoriteFetchPage(listOf(xDraft("post-2")), "cursor-3"),
                    FavoriteFetchPage(listOf(xDraft("post-3")), "cursor-4"),
                ),
            )
            val service = FavoriteSyncService(
                sourceRepo = sources,
                itemRepo = items,
                registry = FavoriteConnectorRegistry(listOf(connector)),
                importPending = { 0 },
                organizePending = { 0 },
            )

            service.syncSource(sourceId, FavoriteSyncMode.history)

            assertEquals(listOf(null, "cursor-2", "cursor-3"), connector.cursors)
            assertEquals(listOf("post-1", "post-2", "post-3"), items.getBySource(sourceId).map { it.external_id }.sorted())
            sources.getById(sourceId)!!.let { source ->
                assertEquals(3, source.last_pages_seen_count)
                assertEquals(3, source.last_items_seen_count)
                assertTrue(source.config_json.contains(""""history_cursor":"cursor-4""""))
                assertTrue(source.config_json.contains(""""history_complete":false"""))
            }
        }
    }

    @Test
    fun unifiedSyncContinuesAfterUnchangedNinetyFiveItemLatestPageWithNextCursor() = runBlocking {
        withRepositories { _, sources, items, _ ->
            val sourceId = saveXSource(sources)
            val existingLatest = (1..95).map { index -> xDraft("post-$index") }
            existingLatest.forEach { items.upsertDraft(sourceId, it) }
            val connector = FakeConnector(
                capabilities = xCapabilities(maxPagesPerRun = 3, maxItemsPerRun = 300),
                pages = listOf(
                    FavoriteFetchPage(existingLatest, "cursor-2"),
                    FavoriteFetchPage(listOf(xDraft("post-96")), null),
                ),
            )
            val service = FavoriteSyncService(
                sourceRepo = sources,
                itemRepo = items,
                registry = FavoriteConnectorRegistry(listOf(connector)),
                importPending = { 0 },
                organizePending = { 0 },
            )

            service.syncSource(sourceId, FavoriteSyncMode.history)

            assertEquals(listOf(null, "cursor-2"), connector.cursors)
            assertEquals(96, items.getBySource(sourceId).size)
            sources.getById(sourceId)!!.let { source ->
                assertEquals(2, source.last_pages_seen_count)
                assertEquals(96, source.last_items_seen_count)
                assertTrue(source.config_json.contains(""""history_complete":true"""))
                assertTrue(source.config_json.contains(""""history_complete_anchor_cursor":"cursor-2""""))
            }
        }
    }

    @Test
    fun unifiedSyncRepairsLegacyCompleteStateWhenLatestPageStillHasNextCursor() = runBlocking {
        withRepositories { _, sources, items, _ ->
            val sourceId = saveXSource(
                sources = sources,
                configJson = """{"history_complete":true}""",
            )
            items.upsertDraft(sourceId, xDraft("post-1"))
            val connector = FakeConnector(
                capabilities = xCapabilities(maxPagesPerRun = 3, maxItemsPerRun = 300),
                pages = listOf(
                    FavoriteFetchPage(listOf(xDraft("post-1")), "cursor-2"),
                    FavoriteFetchPage(listOf(xDraft("post-2")), "cursor-3"),
                    FavoriteFetchPage(listOf(xDraft("post-3")), null),
                ),
            )
            val service = FavoriteSyncService(
                sourceRepo = sources,
                itemRepo = items,
                registry = FavoriteConnectorRegistry(listOf(connector)),
                importPending = { 0 },
                organizePending = { 0 },
            )

            service.syncSource(sourceId, FavoriteSyncMode.history)

            assertEquals(listOf(null, "cursor-2", "cursor-3"), connector.cursors)
            assertEquals(listOf("post-1", "post-2", "post-3"), items.getBySource(sourceId).map { it.external_id }.sorted())
            sources.getById(sourceId)!!.let { source ->
                assertTrue(source.config_json.contains(""""history_complete":true"""))
                assertTrue(source.config_json.contains(""""history_complete_anchor_cursor":"cursor-2""""))
            }
        }
    }

    @Test
    fun progressDoesNotReportLegacyCompleteAsCompleteWhenLatestCursorDiffers() = runBlocking {
        withRepositories { _, sources, items, _ ->
            val sourceId = saveXSource(
                sources = sources,
                configJson = """{"history_complete":true}""",
            )
            items.upsertDraft(sourceId, xDraft("post-1"))
            val connector = FakeConnector(
                capabilities = xCapabilities(maxPagesPerRun = 2, maxItemsPerRun = 300),
                pages = listOf(
                    FavoriteFetchPage(listOf(xDraft("post-1")), "cursor-2"),
                    FavoriteFetchPage(listOf(xDraft("post-2")), null),
                ),
            )
            val progress = mutableListOf<FavoriteSyncProgress>()
            val service = FavoriteSyncService(
                sourceRepo = sources,
                itemRepo = items,
                registry = FavoriteConnectorRegistry(listOf(connector)),
                importPending = { 0 },
                organizePending = { 0 },
            )

            service.syncSource(sourceId, FavoriteSyncMode.history) { progress += it }

            val latestProgress = progress.first { it.phase == "latest" }
            assertFalse(latestProgress.historyComplete)
            assertTrue(progress.any { it.phase == "complete" && it.historyComplete })
        }
    }

    @Test
    fun finalProgressReportsCompleteAfterLocalWork() = runBlocking {
        withRepositories { _, sources, items, _ ->
            val sourceId = saveXSource(sources)
            val connector = FakeConnector(
                capabilities = xCapabilities(maxPagesPerRun = 2, maxItemsPerRun = 300),
                pages = listOf(
                    FavoriteFetchPage(listOf(xDraft("post-1")), "cursor-2"),
                    FavoriteFetchPage(listOf(xDraft("post-2")), null),
                ),
            )
            val progress = mutableListOf<FavoriteSyncProgress>()
            val service = FavoriteSyncService(
                sourceRepo = sources,
                itemRepo = items,
                registry = FavoriteConnectorRegistry(listOf(connector)),
                importPending = { 0 },
                organizePending = { 0 },
            )

            service.syncSource(sourceId, FavoriteSyncMode.history) { progress += it }

            val finalProgress = progress.last()
            assertEquals("complete", finalProgress.phase)
            assertEquals(2, finalProgress.pagesSeen)
            assertEquals(2, finalProgress.itemsSeen)
            assertTrue(finalProgress.historyComplete)
        }
    }

    @Test
    fun unifiedSyncSkipsBackfillWhenCompleteStateMatchesLatestCursor() = runBlocking {
        withRepositories { _, sources, items, _ ->
            val sourceId = saveXSource(
                sources = sources,
                configJson = """{"history_complete":true,"history_complete_anchor_cursor":"cursor-2","x_latest_boundary":["post-1"]}""",
            )
            items.upsertDraft(sourceId, xDraft("post-1"))
            val connector = FakeConnector(
                capabilities = xCapabilities(maxPagesPerRun = 3, maxItemsPerRun = 300),
                pages = listOf(
                    FavoriteFetchPage(listOf(xDraft("post-1")), "cursor-2"),
                    FavoriteFetchPage(listOf(xDraft("post-2")), "cursor-3"),
                ),
            )
            val service = FavoriteSyncService(
                sourceRepo = sources,
                itemRepo = items,
                registry = FavoriteConnectorRegistry(listOf(connector)),
                importPending = { 0 },
                organizePending = { 0 },
            )

            service.syncSource(sourceId, FavoriteSyncMode.sync)

            assertEquals(listOf<String?>(null), connector.cursors)
            assertEquals(listOf("post-1"), items.getBySource(sourceId).map { it.external_id }.sorted())
        }
    }

    @Test
    fun completeHistoryIncrementalSyncStopsAfterFirstUnchangedOlderPage() = runBlocking {
        withRepositories { _, sources, items, _ ->
            val sourceId = saveXSource(
                sources = sources,
                configJson = """{"history_complete":true,"history_complete_anchor_cursor":"cursor-2","x_latest_boundary":["old-post"]}""",
            )
            items.upsertDraft(sourceId, xDraft("old-post"))
            val connector = FakeConnector(
                capabilities = xCapabilities(maxPagesPerRun = 5, maxItemsPerRun = 100),
                pages = listOf(
                    FavoriteFetchPage(listOf(xDraft("new-post")), "cursor-2"),
                    FavoriteFetchPage(listOf(xDraft("old-post")), "cursor-3"),
                    FavoriteFetchPage(listOf(xDraft("too-old-post")), null),
                ),
            )
            val service = FavoriteSyncService(
                sourceRepo = sources,
                itemRepo = items,
                registry = FavoriteConnectorRegistry(listOf(connector)),
                importPending = { 0 },
                organizePending = { 0 },
            )

            service.syncSource(sourceId, FavoriteSyncMode.sync)

            assertEquals(listOf(null, "cursor-2"), connector.cursors)
            assertEquals(listOf("new-post", "old-post"), items.getBySource(sourceId).map { it.external_id }.sorted())
            sources.getById(sourceId)!!.let { source ->
                assertTrue(source.config_json.contains(""""history_complete":true"""))
                assertTrue(source.config_json.contains(""""history_complete_anchor_cursor":"cursor-2""""))
            }
        }
    }

    @Test
    fun retryFailedDoesNotFetchProviderPages() = runBlocking {
        withRepositories { _, sources, items, _ ->
            val sourceId = saveXSource(sources)
            items.upsertDraft(sourceId, xDraft("post-1"))
            val connector = FakeConnector(
                pages = emptyList(),
                failOnFetch = true,
            )
            var imported = 0
            var organized = 0
            val service = FavoriteSyncService(
                sourceRepo = sources,
                itemRepo = items,
                registry = FavoriteConnectorRegistry(listOf(connector)),
                importPending = { limit: Long ->
                    imported += limit.toInt()
                    1
                },
                organizePending = { limit: Long ->
                    organized += limit.toInt()
                    1
                },
            )

            service.syncSource(sourceId, FavoriteSyncMode.retry_failed)

            assertEquals(0, connector.fetchCalls)
            assertEquals(50, imported)
            assertEquals(10, organized)
            sources.getById(sourceId)!!.let { source ->
                assertEquals("idle", source.status)
                assertEquals(0, source.last_pages_seen_count)
                assertEquals(0, source.last_items_seen_count)
                assertEquals("retry_failed", source.last_sync_mode)
            }
        }
    }

    @Test
    fun normalSyncStillRetriesLocalImportFailuresWhenFetchedItemsAreUnchanged() = runBlocking {
        withRepositories { _, sources, items, _ ->
            val sourceId = saveXSource(sources)
            items.upsertDraft(sourceId, xDraft("post-1"))
            val connector = FakeConnector(
                pages = listOf(FavoriteFetchPage(listOf(xDraft("post-1")), null)),
            )
            var importLimit = 0L
            val service = FavoriteSyncService(
                sourceRepo = sources,
                itemRepo = items,
                registry = FavoriteConnectorRegistry(listOf(connector)),
                importPendingForSource = { scopedSourceId, limit ->
                    assertEquals(sourceId, scopedSourceId)
                    importLimit = limit
                    1
                },
                organizePending = { 0 },
            )

            service.syncSource(sourceId, FavoriteSyncMode.sync)

            assertEquals(IMPORT_RETRY_EXPECTED_LIMIT, importLimit)
        }
    }

    @Test
    fun syncRefreshesAuthBeforeFetchAndPersistsUpdatedAuth() = runBlocking {
        withRepositories { _, sources, items, _ ->
            val sourceId = saveXSource(sources, authJson = """{"access_token":"old"}""")
            val connector = RefreshingConnector(
                refreshedAuthJson = """{"access_token":"new"}""",
                pages = listOf(FavoriteFetchPage(listOf(xDraft("post-1")), null)),
            )
            val service = FavoriteSyncService(
                sourceRepo = sources,
                itemRepo = items,
                registry = FavoriteConnectorRegistry(listOf(connector)),
                importPending = { 0 },
                organizePending = { 0 },
            )

            service.syncSource(sourceId, FavoriteSyncMode.recent)

            assertEquals(1, connector.refreshCalls)
            assertEquals(listOf("""{"access_token":"new"}"""), connector.fetchAuthJsons)
            assertEquals("""{"access_token":"new"}""", sources.getById(sourceId)!!.auth_json)
        }
    }

    @Test
    fun importerFailureAfterSuccessfulFetchFailsSyncSoTaskCanRetry() = runBlocking {
        withRepositories { _, sources, items, _ ->
            val sourceId = saveXSource(sources)
            val connector = FakeConnector(
                pages = listOf(FavoriteFetchPage(listOf(xDraft("post-1")), null)),
            )
            val service = FavoriteSyncService(
                sourceRepo = sources,
                itemRepo = items,
                registry = FavoriteConnectorRegistry(listOf(connector)),
                importPendingForSource = { _, _ -> error("import failed after fetch") },
                organizePending = { 0 },
            )

            assertFailsWith<IllegalStateException> {
                service.syncSource(sourceId, FavoriteSyncMode.recent)
            }

            sources.getById(sourceId)!!.let { source ->
                assertEquals("failed", source.status)
                assertEquals(null, source.last_success_at)
                assertEquals("sync_failed", source.last_error_code)
            }
            assertEquals(listOf("post-1"), items.getBySource(sourceId).map { it.external_id })
        }
    }

    @Test
    fun sourceRemainsSyncingAndReportsLocalWorkBeforeFinalSuccess() = runBlocking {
        withRepositories { _, sources, items, _ ->
            val sourceId = saveXSource(sources)
            val connector = FakeConnector(
                pages = listOf(FavoriteFetchPage(listOf(xDraft("post-1")), null)),
            )
            val progress = mutableListOf<FavoriteSyncProgress>()
            val statusesDuringLocalWork = mutableListOf<String>()
            val service = FavoriteSyncService(
                sourceRepo = sources,
                itemRepo = items,
                registry = FavoriteConnectorRegistry(listOf(connector)),
                importPendingForSource = { scopedSourceId, _ ->
                    assertEquals(sourceId, scopedSourceId)
                    statusesDuringLocalWork += sources.getById(sourceId)!!.status
                    1
                },
                organizePendingForSource = { scopedSourceId, _ ->
                    assertEquals(sourceId, scopedSourceId)
                    statusesDuringLocalWork += sources.getById(sourceId)!!.status
                    1
                },
            )

            service.syncSource(sourceId, FavoriteSyncMode.recent) { progress += it }

            assertEquals(listOf("syncing", "syncing"), statusesDuringLocalWork)
            assertTrue(progress.any { it.phase == "import" })
            assertTrue(progress.any { it.phase == "organize" })
            sources.getById(sourceId)!!.let { source ->
                assertEquals("idle", source.status)
                assertEquals(1, source.last_items_seen_count)
                assertEquals(1, source.last_pages_seen_count)
                assertTrue(source.last_success_at != null)
            }
        }
    }

    @Test
    fun organizerFailureAfterSuccessfulFetchFailsSyncSoTaskCanRetry() = runBlocking {
        withRepositories { _, sources, items, _ ->
            val sourceId = saveXSource(sources)
            val connector = FakeConnector(
                pages = listOf(FavoriteFetchPage(listOf(xDraft("post-1")), null)),
            )
            val service = FavoriteSyncService(
                sourceRepo = sources,
                itemRepo = items,
                registry = FavoriteConnectorRegistry(listOf(connector)),
                importPendingForSource = { _, _ -> 0 },
                organizePending = { error("organizer failed after fetch") },
            )

            assertFailsWith<IllegalStateException> {
                service.syncSource(sourceId, FavoriteSyncMode.recent)
            }

            sources.getById(sourceId)!!.let { source ->
                assertEquals("failed", source.status)
                assertEquals(null, source.last_success_at)
                assertEquals("sync_failed", source.last_error_code)
            }
            assertEquals(listOf("post-1"), items.getBySource(sourceId).map { it.external_id })
        }
    }

    @Test
    fun cancellationDuringLocalWorkIsRethrownWithoutMarkingSourceSucceeded() = runBlocking {
        withRepositories { _, sources, items, _ ->
            val sourceId = saveXSource(sources)
            val connector = FakeConnector(
                pages = listOf(FavoriteFetchPage(listOf(xDraft("post-1")), null)),
            )
            val service = FavoriteSyncService(
                sourceRepo = sources,
                itemRepo = items,
                registry = FavoriteConnectorRegistry(listOf(connector)),
                importPendingForSource = { _, _ -> 1 },
                organizePendingForSource = { _, _ -> throw CancellationException("cancel local work") },
            )

            assertFailsWith<CancellationException> {
                service.syncSource(sourceId, FavoriteSyncMode.recent)
            }

            sources.getById(sourceId)!!.let { source ->
                assertEquals("idle", source.status)
                assertEquals(null, source.last_success_at)
                assertEquals("", source.last_error_code)
            }
        }
    }

    @Test
    fun rateLimitFailureStoresResetTimeOnSource() = runBlocking {
        withRepositories { _, sources, items, _ ->
            val sourceId = saveXSource(sources)
            val resetAt = 1_780_272_000_000L
            val connector = RateLimitedConnector(resetAt)
            val service = FavoriteSyncService(
                sourceRepo = sources,
                itemRepo = items,
                registry = FavoriteConnectorRegistry(listOf(connector)),
                importPending = { 0 },
                organizePending = { 0 },
            )

            assertFailsWith<XFavoriteRateLimitException> {
                service.syncSource(sourceId, FavoriteSyncMode.recent)
            }

            sources.getById(sourceId)!!.let { source ->
                assertEquals("rate_limited", source.status)
                assertEquals("rate_limited", source.last_error_code)
                assertEquals(resetAt, source.rate_limit_reset_at)
            }
        }
    }

    @Test
    fun rateLimitAfterPartialFetchStoresBackfillCursorBeforeFailing() = runBlocking {
        withRepositories { _, sources, items, _ ->
            val sourceId = saveXSource(sources)
            val resetAt = 1_780_272_000_000L
            val connector = FakeConnector(
                pages = listOf(FavoriteFetchPage(listOf(xDraft("post-1")), "cursor-2")),
                failWithRateLimitOnFetch = 2,
                rateLimitResetAt = resetAt,
            )
            val service = FavoriteSyncService(
                sourceRepo = sources,
                itemRepo = items,
                registry = FavoriteConnectorRegistry(listOf(connector)),
                importPending = { 0 },
                organizePending = { 0 },
            )

            assertFailsWith<XFavoriteRateLimitException> {
                service.syncSource(sourceId, FavoriteSyncMode.full_rescan)
            }

            sources.getById(sourceId)!!.let { source ->
                assertEquals("rate_limited", source.status)
                assertTrue(source.config_json.contains(""""history_cursor":"cursor-2""""))
                assertTrue(source.config_json.contains(""""history_complete":false"""))
                assertEquals(resetAt, source.rate_limit_reset_at)
            }
        }
    }

    @Test
    fun cancellationDuringFetchIsRethrownWithoutMarkingSourceFailed() = runBlocking {
        withRepositories { _, sources, items, _ ->
            val sourceId = saveXSource(sources)
            val connector = CancellingConnector()
            val service = FavoriteSyncService(
                sourceRepo = sources,
                itemRepo = items,
                registry = FavoriteConnectorRegistry(listOf(connector)),
                importPending = { 0 },
                organizePending = { 0 },
            )

            assertFailsWith<CancellationException> {
                service.syncSource(sourceId, FavoriteSyncMode.recent)
            }

            sources.getById(sourceId)!!.let { source ->
                assertEquals("idle", source.status)
                assertEquals("", source.last_error_code)
                assertEquals("", source.last_error_message)
            }
        }
    }

    @Test
    fun disabledSourceDoesNotRefreshFetchImportOrOrganize() = runBlocking {
        withRepositories { _, sources, items, _ ->
            val sourceId = saveXSource(
                sources = sources,
                enabled = false,
            )
            val connector = RefreshingConnector(
                refreshedAuthJson = """{"access_token":"new"}""",
                pages = listOf(FavoriteFetchPage(listOf(xDraft("post-1")), null)),
            )
            var imported = 0
            var organized = 0
            val service = FavoriteSyncService(
                sourceRepo = sources,
                itemRepo = items,
                registry = FavoriteConnectorRegistry(listOf(connector)),
                importPendingForSource = { _, _ ->
                    imported += 1
                    0
                },
                organizePending = {
                    organized += 1
                    0
                },
            )

            service.syncSource(sourceId, FavoriteSyncMode.recent)

            assertEquals(0, connector.refreshCalls)
            assertEquals(0, connector.fetchCalls)
            assertEquals(0, imported)
            assertEquals(0, organized)
            assertEquals(emptyList(), items.getBySource(sourceId))
            sources.getById(sourceId)!!.let { source ->
                assertEquals(0L, source.enabled)
                assertEquals("paused", source.status)
                assertEquals(null, source.last_sync_started_at)
                assertEquals(0, source.last_items_seen_count)
                assertEquals(0, source.last_pages_seen_count)
            }
        }
    }

    @Test
    fun recentUsesPolicyItemCapForFetchPageSize() = runBlocking {
        withRepositories { _, sources, items, _ ->
            val sourceId = saveXSource(sources)
            val connector = FakeConnector(
                capabilities = xCapabilities(maxPagesPerRun = 3, maxItemsPerRun = 1),
                pages = listOf(FavoriteFetchPage(listOf(xDraft("post-1"), xDraft("post-2")), "cursor-2")),
            )
            val service = FavoriteSyncService(
                sourceRepo = sources,
                itemRepo = items,
                registry = FavoriteConnectorRegistry(listOf(connector)),
                importPending = { 0 },
                organizePending = { 0 },
            )

            service.syncSource(sourceId, FavoriteSyncMode.recent)

            assertEquals(listOf(1), connector.pageSizes)
            assertEquals(listOf("post-1"), items.getBySource(sourceId).map { it.external_id })
            assertEquals(1, sources.getById(sourceId)!!.last_items_seen_count)
        }
    }

    @Test
    fun syncUsesConfiguredMaxItemsPerRunWhenProvided() = runBlocking {
        withRepositories { _, sources, items, _ ->
            val sourceId = saveXSource(
                sources = sources,
                configJson = """{"max_items_per_sync":2}""",
            )
            val connector = FakeConnector(
                capabilities = xCapabilities(maxPagesPerRun = 10, maxItemsPerRun = 100),
                pages = listOf(
                    FavoriteFetchPage(
                        listOf(xDraft("post-1"), xDraft("post-2"), xDraft("post-3")),
                        "cursor-2",
                    ),
                    FavoriteFetchPage(listOf(xDraft("post-4")), null),
                ),
            )
            val service = FavoriteSyncService(
                sourceRepo = sources,
                itemRepo = items,
                registry = FavoriteConnectorRegistry(listOf(connector)),
                importPending = { 0 },
                organizePending = { 0 },
            )

            service.syncSource(sourceId, FavoriteSyncMode.sync)

            assertEquals(listOf(2), connector.pageSizes)
            assertEquals(listOf("post-1", "post-2"), items.getBySource(sourceId).map { it.external_id }.sorted())
            sources.getById(sourceId)!!.let { source ->
                assertEquals(2, source.last_items_seen_count)
                assertTrue(source.config_json.contains("\"x_latest_cursor\":\"cursor-2\""))
                assertTrue(source.config_json.contains(""""max_items_per_sync":2"""))
            }
        }
    }

    @Test
    fun concurrentSyncsForSameSourceAreSerialized() = runBlocking {
        withRepositories { _, sources, items, _ ->
            val sourceId = saveXSource(sources)
            val connector = SerializingConnector()
            val service = FavoriteSyncService(
                sourceRepo = sources,
                itemRepo = items,
                registry = FavoriteConnectorRegistry(listOf(connector)),
                importPending = { 0 },
                organizePending = { 0 },
            )

            val first = async { service.syncSource(sourceId, FavoriteSyncMode.recent) }
            val second = async { service.syncSource(sourceId, FavoriteSyncMode.recent) }
            first.await()
            second.await()

            assertFalse(connector.overlapped)
            assertEquals(2, connector.fetchCalls)
            sources.getById(sourceId)!!.let { source ->
                assertEquals("idle", source.status)
                assertEquals("recent", source.last_sync_mode)
                assertEquals("", source.last_error_code)
            }
        }
    }

    @Test
    fun historyUsesUnifiedBackfillPolicyWhenLatestPageIsUnchanged() = runBlocking {
        withRepositories { _, sources, items, _ ->
            val sourceId = saveXSource(sources)
            items.upsertDraft(sourceId, xDraft("post-1"))
            val connector = FakeConnector(
                capabilities = xCapabilities(maxPagesPerRun = 3, maxItemsPerRun = 10),
                pages = listOf(
                    FavoriteFetchPage(listOf(xDraft("post-1")), "cursor-2"),
                    FavoriteFetchPage(listOf(xDraft("post-2")), "cursor-3"),
                    FavoriteFetchPage(listOf(xDraft("post-3")), null),
                ),
            )
            val service = FavoriteSyncService(
                sourceRepo = sources,
                itemRepo = items,
                registry = FavoriteConnectorRegistry(listOf(connector)),
                importPending = { 0 },
                organizePending = { 0 },
            )

            service.syncSource(sourceId, FavoriteSyncMode.history)

            assertEquals(listOf(null, "cursor-2", "cursor-3"), connector.cursors)
            assertEquals(listOf("post-1", "post-2", "post-3"), items.getBySource(sourceId).map { it.external_id }.sorted())
            assertEquals(3, sources.getById(sourceId)!!.last_pages_seen_count)
        }
    }

    @Test
    fun historyNoLongerFetchesAllPagesInOneRun() = runBlocking {
        withRepositories { _, sources, items, _ ->
            val sourceId = saveXSource(sources)
            val connector = FakeConnector(
                capabilities = xCapabilities(maxPagesPerRun = 2, maxItemsPerRun = 10),
                pages = listOf(
                    FavoriteFetchPage(listOf(xDraft("post-1")), "cursor-2"),
                    FavoriteFetchPage(listOf(xDraft("post-2")), "cursor-3"),
                    FavoriteFetchPage(listOf(xDraft("post-3")), null),
                ),
            )
            val service = FavoriteSyncService(
                sourceRepo = sources,
                itemRepo = items,
                registry = FavoriteConnectorRegistry(listOf(connector)),
                importPending = { 0 },
                organizePending = { 0 },
            )

            service.syncSource(sourceId, FavoriteSyncMode.history)

            assertEquals(listOf(null, "cursor-2"), connector.cursors)
            assertEquals(listOf("post-1", "post-2"), items.getBySource(sourceId).map { it.external_id }.sorted())
            sources.getById(sourceId)!!.let { source ->
                assertEquals(2, source.last_pages_seen_count)
                assertTrue(source.config_json.contains(""""history_cursor":"cursor-3""""))
            }
        }
    }

    @Test
    fun fullRescanUsesUnifiedBackfillPolicyWhenLatestPageIsUnchanged() = runBlocking {
        withRepositories { _, sources, items, _ ->
            val sourceId = saveXSource(sources)
            items.upsertDraft(sourceId, xDraft("post-1"))
            val connector = FakeConnector(
                capabilities = xCapabilities(maxPagesPerRun = 3, maxItemsPerRun = 10),
                pages = listOf(
                    FavoriteFetchPage(listOf(xDraft("post-1")), "cursor-2"),
                    FavoriteFetchPage(listOf(xDraft("post-2")), "cursor-3"),
                    FavoriteFetchPage(listOf(xDraft("post-3")), null),
                ),
            )
            val service = FavoriteSyncService(
                sourceRepo = sources,
                itemRepo = items,
                registry = FavoriteConnectorRegistry(listOf(connector)),
                importPending = { 0 },
                organizePending = { 0 },
            )

            service.syncSource(sourceId, FavoriteSyncMode.full_rescan)

            assertEquals(listOf(null, "cursor-2", "cursor-3"), connector.cursors)
            assertEquals(listOf("post-1", "post-2", "post-3"), items.getBySource(sourceId).map { it.external_id }.sorted())
            assertEquals(3, sources.getById(sourceId)!!.last_pages_seen_count)
        }
    }

    @Test
    fun fullRescanIgnoresSavedCompleteStateAndStartsHistoryAgain() = runBlocking {
        withRepositories { _, sources, items, _ ->
            val sourceId = saveXSource(
                sources = sources,
                configJson = """{"history_complete":true,"history_complete_anchor_cursor":"cursor-2"}""",
            )
            items.upsertDraft(sourceId, xDraft("post-1"))
            val connector = FakeConnector(
                capabilities = xCapabilities(maxPagesPerRun = 3, maxItemsPerRun = 10),
                pages = listOf(
                    FavoriteFetchPage(listOf(xDraft("post-1")), "cursor-2"),
                    FavoriteFetchPage(listOf(xDraft("post-2")), "cursor-3"),
                    FavoriteFetchPage(listOf(xDraft("post-3")), null),
                ),
            )
            val service = FavoriteSyncService(
                sourceRepo = sources,
                itemRepo = items,
                registry = FavoriteConnectorRegistry(listOf(connector)),
                importPending = { 0 },
                organizePending = { 0 },
            )

            service.syncSource(sourceId, FavoriteSyncMode.full_rescan)

            assertEquals(listOf(null, "cursor-2", "cursor-3"), connector.cursors)
            assertEquals(listOf("post-1", "post-2", "post-3"), items.getBySource(sourceId).map { it.external_id }.sorted())
            sources.getById(sourceId)!!.let { source ->
                assertTrue(source.config_json.contains(""""history_complete":true"""))
                assertTrue(source.config_json.contains(""""history_complete_anchor_cursor":"cursor-2""""))
            }
        }
    }

    @Test
    fun syncImportsPendingItemsForSyncedSourceBeforeOtherPendingSources() = runBlocking {
        withRepositories { _, sources, items, articles ->
            val sourceA = saveXSource(sources, accountId = "acct-a")
            val sourceB = saveXSource(sources, accountId = "acct-b")
            items.upsertDraft(sourceA, xDraft("post-a", text = "old source A text"))
            delay(2)
            items.upsertDraft(sourceB, xDraft("post-b"))
            val connector = FakeConnector(
                pages = listOf(FavoriteFetchPage(listOf(xDraft("post-a", text = "new source A text")), null)),
            )
            val importer = ExternalFavoriteImporter(items, articles)
            val service = FavoriteSyncService(
                sourceRepo = sources,
                itemRepo = items,
                registry = FavoriteConnectorRegistry(listOf(connector)),
                importer = importer,
                organizePending = { 0 },
            )

            service.syncSource(sourceA, FavoriteSyncMode.recent)

            val sourceAItem = items.getBySource(sourceA).single()
            val sourceBItem = items.getBySource(sourceB).single()
            assertEquals("imported", sourceAItem.import_status)
            assertEquals("not_imported", sourceBItem.import_status)
            assertEquals("https://x.com/daily/status/post-a", articles.getAllSync().single().url)
        }
    }

    @Test
    fun syncRepairsOldPlaceholderBeforeOrganizingSoItIsProcessedInSameRun() = runBlocking {
        withRepositories { _, sources, items, articles ->
            val sourceId = saveXSource(sources)
            val (item, _) = items.upsertDraft(sourceId, xDraft("post-placeholder", text = "旧占位原文"))
            val articleId = articles.insert(
                title = "X 收藏",
                aiContent = "旧占位原文",
                aiMarkdownContent = """
                    # X 收藏

                    ## 原文

                    - 作者：Author
                    - 时间：2023-11-14T22:13:20Z
                    - 链接：https://x.com/daily/status/post-placeholder

                    旧占位原文

                    ## AI 整理

                    待整理
                """.trimIndent(),
                url = "https://x.com/daily/status/post-placeholder",
                isFavorite = 0,
                status = "completed",
            )
            items.markImported(item.id, articleId, duplicateLinked = false)
            items.markAiState(item.id, ExternalItemAiStatus.completed.name)
            val connector = FakeConnector(
                pages = listOf(FavoriteFetchPage(emptyList(), null)),
            )
            val service = FavoriteSyncService(
                sourceRepo = sources,
                itemRepo = items,
                registry = FavoriteConnectorRegistry(listOf(connector)),
                importer = ExternalFavoriteImporter(items, articles),
                organizer = ExternalFavoriteAiOrganizer(
                    itemRepo = items,
                    articleRepo = articles,
                    generateAnalysis = {
                        ExternalFavoriteAiAnalysis("AI 标题", "AI 摘要", "AI 正文")
                    },
                ),
            )

            service.syncSource(sourceId, FavoriteSyncMode.sync)

            assertEquals("completed", items.getBySource(sourceId).single().ai_status)
            assertTrue(articles.getById(articleId)!!.ai_markdown_content.orEmpty().contains("AI 正文"))
        }
    }

    @Test
    fun retryFailedOrganizesPendingAiOnlyForSyncedSource() = runBlocking {
        withRepositories { _, sources, items, articles ->
            val sourceA = saveXSource(sources, accountId = "acct-a")
            val sourceB = saveXSource(sources, accountId = "acct-b")
            val (itemA, _) = items.upsertDraft(sourceA, xDraft("post-a", text = "source A text"))
            val (itemB, _) = items.upsertDraft(sourceB, xDraft("post-b", text = "source B text"))
            val articleA = articles.insert(
                title = "A",
                aiContent = "source A text",
                aiMarkdownContent = "# X 收藏\n\n## 原文\n\nsource A text\n\n## AI 整理\n\n待整理",
                url = "https://x.com/daily/status/post-a",
                status = "completed",
            )
            val articleB = articles.insert(
                title = "B",
                aiContent = "source B text",
                aiMarkdownContent = "# X 收藏\n\n## 原文\n\nsource B text\n\n## AI 整理\n\n待整理",
                url = "https://x.com/daily/status/post-b",
                status = "completed",
            )
            items.markImported(itemA.id, articleA, duplicateLinked = false)
            items.markImported(itemB.id, articleB, duplicateLinked = false)
            val connector = FakeConnector(
                pages = listOf(FavoriteFetchPage(emptyList(), null)),
            )
            val service = FavoriteSyncService(
                sourceRepo = sources,
                itemRepo = items,
                registry = FavoriteConnectorRegistry(listOf(connector)),
                importPendingForSource = { _, _ -> 0 },
                organizePendingForSource = { scopedSourceId, limit ->
                    assertEquals(sourceA, scopedSourceId)
                    ExternalFavoriteAiOrganizer(
                        itemRepo = items,
                        articleRepo = articles,
                        generateAnalysis = {
                            ExternalFavoriteAiAnalysis("AI ${it.text}", "摘要 ${it.text}", "正文 ${it.text}")
                        },
                    ).organizePendingForSource(scopedSourceId, limit)
                },
            )

            service.syncSource(sourceA, FavoriteSyncMode.retry_failed)

            assertEquals("completed", items.getBySource(sourceA).single().ai_status)
            assertEquals("pending", items.getBySource(sourceB).single().ai_status)
            assertTrue(articles.getById(articleA)!!.ai_markdown_content.orEmpty().contains("source A text"))
            assertEquals("# X 收藏\n\n## 原文\n\nsource B text\n\n## AI 整理\n\n待整理", articles.getById(articleB)!!.ai_markdown_content)
        }
    }

    @Test
    fun organizerUsesExternalFavoriteContentForAiAndCompletesLinkedArticle() = runBlocking {
        withRepositories { _, sources, items, articles ->
            val sourceId = saveXSource(sources)
            val (item, _) = items.upsertDraft(sourceId, xDraft("post-1", text = "原文内容"))
            val articleId = articles.insert(
                title = "Imported favorite",
                aiContent = "summary",
                aiMarkdownContent = """
                    # X 收藏

                    ## 原文

                    Body post-1

                    ## AI 整理

                    待整理
                """.trimIndent(),
                url = "https://x.com/daily/status/post-1",
                isFavorite = 1,
                status = "completed",
            )
            items.markImported(item.id, articleId, duplicateLinked = false)

            val organized = ExternalFavoriteAiOrganizer(
                itemRepo = items,
                articleRepo = articles,
                generateAnalysis = { input ->
                    assertEquals("原文内容", input.text)
                    ExternalFavoriteAiAnalysis(
                        title = "AI 标题",
                        summary = "AI 摘要",
                        markdown = "AI 正文整理",
                    )
                },
            ).organizePending(limit = 10)

            assertEquals(1, organized)
            assertEquals("completed", items.getBySource(sourceId).single().ai_status)
            articles.getById(articleId)!!.let { article ->
                assertEquals("AI 标题", article.ai_title)
                assertEquals("AI 摘要", article.ai_content)
                assertEquals("completed", article.status)
                assertTrue(article.ai_markdown_content.orEmpty().contains("## 原文"))
                assertTrue(article.ai_markdown_content.orEmpty().contains("原文内容"))
                assertTrue(article.ai_markdown_content.orEmpty().contains("## AI 整理"))
                assertTrue(article.ai_markdown_content.orEmpty().contains("AI 正文整理"))
            }
        }
    }

    @Test
    fun organizerSkipsSupplementFetchWhenExistingTextIsLongEnough() = runBlocking {
        withRepositories { _, sources, items, articles ->
            val sourceId = saveXSource(sources)
            val longText = "这是一段已经足够完整的收藏正文，长度超过二十个字。"
            val (item, _) = items.upsertDraft(
                sourceId,
                xDraft(
                    "post-long",
                    text = longText,
                    normalizedJson = """{"id":"post-long","primary_url":"https://example.com/full"}""",
                ),
            )
            val articleId = articles.insert(
                title = "Imported favorite",
                aiContent = longText,
                aiMarkdownContent = "# X 收藏\n\n## 原文\n\n$longText\n\n## AI 整理\n\n待整理",
                url = "https://x.com/daily/status/post-long",
                status = "completed",
            )
            items.markImported(item.id, articleId, duplicateLinked = false)
            var supplementCalls = 0

            ExternalFavoriteAiOrganizer(
                itemRepo = items,
                articleRepo = articles,
                supplementResolver = object : ExternalFavoriteSupplementResolver {
                    override suspend fun resolve(
                        item: com.dailysatori.shared.db.External_favorite_item,
                        input: ExternalFavoriteAiInput,
                        httpLogger: FavoriteSyncHttpLogger,
                        taskId: Long?,
                    ): ExternalFavoriteSupplement? {
                        supplementCalls += 1
                        return ExternalFavoriteSupplement(
                            url = "https://example.com/full",
                            title = "补充标题",
                            text = "不应该被抓取的补充正文",
                            sourceType = "web",
                        )
                    }
                },
                generateAnalysis = { input ->
                    assertEquals(longText, input.text)
                    assertEquals(null, input.supplementText)
                    ExternalFavoriteAiAnalysis("AI 标题", "AI 摘要", "AI 正文整理")
                },
            ).organizePending(limit = 10)

            assertEquals(0, supplementCalls)
        }
    }

    @Test
    fun organizerAddsSupplementContentWhenExistingTextIsTooShort() = runBlocking {
        withRepositories { _, sources, items, articles ->
            val sourceId = saveXSource(sources)
            val (item, _) = items.upsertDraft(
                sourceId,
                xDraft(
                    "post-short",
                    text = "看这个",
                    normalizedJson = """{"id":"post-short","primary_url":"https://example.com/full","url_title":"卡片标题"}""",
                ),
            )
            val articleId = articles.insert(
                title = "Imported favorite",
                aiContent = "看这个",
                aiMarkdownContent = "# X 收藏\n\n## 原文\n\n看这个\n\n## AI 整理\n\n待整理",
                url = "https://x.com/daily/status/post-short",
                status = "completed",
            )
            items.markImported(item.id, articleId, duplicateLinked = false)
            var supplementCalls = 0

            ExternalFavoriteAiOrganizer(
                itemRepo = items,
                articleRepo = articles,
                supplementResolver = object : ExternalFavoriteSupplementResolver {
                    override suspend fun resolve(
                        item: com.dailysatori.shared.db.External_favorite_item,
                        input: ExternalFavoriteAiInput,
                        httpLogger: FavoriteSyncHttpLogger,
                        taskId: Long?,
                    ): ExternalFavoriteSupplement? {
                        supplementCalls += 1
                        return ExternalFavoriteSupplement(
                            url = "https://example.com/full",
                            title = "补充标题",
                            text = "这是从远程页面抓取到的补充正文，应该提供给 AI 一起整理。",
                            sourceType = "web",
                        )
                    }
                },
                generateAnalysis = { input ->
                    assertEquals("看这个\n\n卡片标题", input.text)
                    assertEquals("https://example.com/full", input.supplementUrl)
                    assertEquals("补充标题", input.supplementTitle)
                    assertEquals("这是从远程页面抓取到的补充正文，应该提供给 AI 一起整理。", input.supplementText)
                    assertEquals("web", input.supplementSourceType)
                    ExternalFavoriteAiAnalysis("AI 标题", "AI 摘要", "AI 正文整理")
                },
            ).organizePending(limit = 10)

            assertEquals(1, supplementCalls)
        }
    }

    @Test
    fun organizerPropagatesCancellationFromSupplementFetch() = runBlocking {
        withRepositories { _, sources, items, articles ->
            val sourceId = saveXSource(sources)
            val (item, _) = items.upsertDraft(sourceId, xDraft("post-cancel", text = "短"))
            val articleId = articles.insert(
                title = "Imported favorite",
                aiContent = "短",
                aiMarkdownContent = "# X 收藏\n\n## 原文\n\n短\n\n## AI 整理\n\n待整理",
                url = "https://x.com/daily/status/post-cancel",
                status = "completed",
            )
            items.markImported(item.id, articleId, duplicateLinked = false)

            assertFailsWith<CancellationException> {
                ExternalFavoriteAiOrganizer(
                    itemRepo = items,
                    articleRepo = articles,
                    supplementResolver = object : ExternalFavoriteSupplementResolver {
                        override suspend fun resolve(
                            item: com.dailysatori.shared.db.External_favorite_item,
                            input: ExternalFavoriteAiInput,
                            httpLogger: FavoriteSyncHttpLogger,
                            taskId: Long?,
                        ): ExternalFavoriteSupplement? = throw CancellationException("cancel supplement")
                    },
                    generateAnalysis = { ExternalFavoriteAiAnalysis("title", "summary", "markdown") },
                ).organizePending(limit = 10)
            }
        }
    }

    @Test
    fun organizerPropagatesCancellationFromAiRequest() = runBlocking {
        withRepositories { _, sources, items, articles ->
            val sourceId = saveXSource(sources)
            val (item, _) = items.upsertDraft(sourceId, xDraft("post-ai-cancel", text = "正文足够长，不需要补充抓取。"))
            val articleId = articles.insert(
                title = "Imported favorite",
                aiContent = "正文足够长，不需要补充抓取。",
                aiMarkdownContent = "# X 收藏\n\n## 原文\n\n正文足够长，不需要补充抓取。\n\n## AI 整理\n\n待整理",
                url = "https://x.com/daily/status/post-ai-cancel",
                status = "completed",
            )
            items.markImported(item.id, articleId, duplicateLinked = false)

            assertFailsWith<CancellationException> {
                ExternalFavoriteAiOrganizer(
                    itemRepo = items,
                    articleRepo = articles,
                    retryDelayMs = 0,
                    generateAnalysis = { throw CancellationException("cancel AI") },
                ).organizePending(limit = 10)
            }
        }
    }

    @Test
    fun supplementResolverRoutesWebAndXArticleUrlsToMatchingFetcher() = runBlocking {
        withRepositories { _, sources, items, _ ->
            val sourceId = saveXSource(sources)
            val (webItem, _) = items.upsertDraft(
                sourceId,
                xDraft(
                    "post-web",
                    text = "短",
                    normalizedJson = """{"id":"post-web","primary_url":"https://example.com/article"}""",
                ),
            )
            val (xArticleItem, _) = items.upsertDraft(
                sourceId,
                xDraft(
                    "post-article",
                    text = "短",
                    normalizedJson = """{"id":"post-article","primary_url":"https://x.com/i/article/1234567890","canonical_tweet_url":"https://x.com/daily/status/9876543210"}""",
                ),
            )
            val calls = mutableListOf<String>()
            val resolver = DefaultExternalFavoriteSupplementResolver(
                fetchWebSupplement = { url, _, _ ->
                    calls += "web:$url"
                    ExternalFavoriteSupplement(url, "Web", "网页正文", "web")
                },
                fetchXStatusSupplement = { url, owningSourceId, _, _ ->
                    assertEquals(sourceId, owningSourceId)
                    calls += "status:$url"
                    ExternalFavoriteSupplement(url, "Status", "推文正文", "x_status")
                },
                fetchXArticleSupplement = { url, postId, owningSourceId, _, _ ->
                    assertEquals(sourceId, owningSourceId)
                    calls += "article:$url:$postId"
                    ExternalFavoriteSupplement(url, "Article", "X 文章正文", "x_article")
                },
            )

            val web = resolver.resolve(webItem, webItem.toTestAiInput(), NoopFavoriteSyncHttpLogger, null)
            val article = resolver.resolve(xArticleItem, xArticleItem.toTestAiInput(), NoopFavoriteSyncHttpLogger, null)

            assertEquals("web", web?.sourceType)
            assertEquals("x_article", article?.sourceType)
            assertEquals(
                listOf(
                    "web:https://example.com/article",
                    "article:https://x.com/i/article/1234567890:9876543210",
                ),
                calls,
            )
        }
    }

    @Test
    fun organizerWritesAiRequestAndResponseDiagnosticsWhenTaskLoggerIsProvided() = runBlocking {
        withRepositories { _, sources, items, articles ->
            val sourceId = saveXSource(sources)
            val (item, _) = items.upsertDraft(sourceId, xDraft("post-1", text = "原文内容"))
            val articleId = articles.insert(
                title = "Imported favorite",
                aiContent = "summary",
                aiMarkdownContent = "# X 收藏\n\n## 原文\n\nBody post-1\n\n## AI 整理\n\n待整理",
                url = "https://x.com/daily/status/post-1",
                isFavorite = 1,
                status = "completed",
            )
            items.markImported(item.id, articleId, duplicateLinked = false)
            val logger = RecordingHttpLogger()

            ExternalFavoriteAiOrganizer(
                itemRepo = items,
                articleRepo = articles,
                generateAnalysis = {
                    ExternalFavoriteAiAnalysis("AI 标题", "AI 摘要", "AI 正文整理")
                },
            ).organizePendingForSource(
                sourceId = sourceId,
                limit = 10,
                httpLogger = logger,
                taskId = 42,
            )

            assertTrue(logger.entries.any { it.contains("request:42:external_favorite_ai") && it.contains("externalId=post-1") })
            assertTrue(logger.entries.any { it.contains("response:42:external_favorite_ai:200") && it.contains("AI 正文整理") })
        }
    }

    @Test
    fun externalFavoriteAiRequestLogUrlUsesRealConfiguredEndpoint() {
        assertEquals(
            "https://api.openai.com/v1/chat/completions",
            externalFavoriteAiRequestLogUrl(testAiConfig(provider = "openai", apiAddress = "https://api.openai.com/v1")),
        )
        assertEquals(
            "https://api.anthropic.com",
            externalFavoriteAiRequestLogUrl(testAiConfig(provider = "anthropic", apiAddress = "https://api.anthropic.com")),
        )
    }

    @Test
    fun goFavoriteDiagnosticsUseTheSelectedModelsProtocol() {
        val config = testAiConfig(provider = "opencode-go", apiAddress = "https://opencode.ai/zen/go/v1")
        assertEquals("https://opencode.ai/zen/go/v1/messages",
            externalFavoriteAiRequestLogUrl(config.copy(model_name = "minimax-m2.7")))
        assertEquals("https://opencode.ai/zen/go/v1/chat/completions",
            externalFavoriteAiRequestLogUrl(config.copy(model_name = "glm-5.2")))
    }

    @Test
    fun organizerRunsAiAnalysisConcurrentlyUpToConfiguredLimit() = runBlocking {
        withRepositories { _, sources, items, articles ->
            val sourceId = saveXSource(sources)
            repeat(4) { index ->
                val externalId = "post-concurrent-$index"
                val (item, _) = items.upsertDraft(sourceId, xDraft(externalId, text = "原文内容 $index"))
                val articleId = articles.insert(
                    title = "Imported favorite $index",
                    aiContent = "summary $index",
                    aiMarkdownContent = "# X 收藏\n\n## 原文\n\nBody $index\n\n## AI 整理\n\n待整理",
                    url = "https://x.com/daily/status/$externalId",
                    isFavorite = 1,
                    status = "completed",
                )
                items.markImported(item.id, articleId, duplicateLinked = false)
            }
            val lock = Mutex()
            var active = 0
            var maxActive = 0

            val organized = ExternalFavoriteAiOrganizer(
                itemRepo = items,
                articleRepo = articles,
                maxConcurrentAnalysis = 2,
                generateAnalysis = {
                    lock.withLock {
                        active += 1
                        maxActive = maxOf(maxActive, active)
                    }
                    delay(50)
                    lock.withLock { active -= 1 }
                    ExternalFavoriteAiAnalysis("AI 标题", "AI 摘要", "AI 正文整理")
                },
            ).organizePendingForSource(sourceId, limit = 4)

            assertEquals(4, organized)
            assertEquals(2, maxActive)
        }
    }

    @Test
    fun organizerRetriesTransientAiFailureWithinSameSync() = runBlocking {
        withRepositories { _, sources, items, articles ->
            val sourceId = saveXSource(sources)
            val (item, _) = items.upsertDraft(sourceId, xDraft("post-transient", text = "原文内容足够用于整理"))
            val articleId = articles.insert(
                title = "Transient favorite",
                aiContent = "原文内容足够用于整理",
                aiMarkdownContent = "# X 收藏\n\n## 原文\n\n原文内容足够用于整理\n\n## AI 整理\n\n待整理",
                url = "https://x.com/daily/status/post-transient",
                status = "completed",
            )
            items.markImported(item.id, articleId, duplicateLinked = false)
            var attempts = 0

            val organized = ExternalFavoriteAiOrganizer(
                itemRepo = items,
                articleRepo = articles,
                retryDelayMs = 0,
                generateAnalysis = {
                    attempts += 1
                    if (attempts < 3) error("HTTP 503 temporary overload")
                    ExternalFavoriteAiAnalysis("AI title", "AI summary", "AI markdown")
                },
            ).organizePendingForSource(sourceId, limit = 1)

            assertEquals(1, organized)
            assertEquals(3, attempts)
            assertEquals("completed", items.getBySource(sourceId).single().ai_status)
            assertTrue(articles.getById(articleId)!!.ai_markdown_content.orEmpty().contains("AI markdown"))
        }
    }

    @Test
    fun organizerDoesNotRetryPermanentAiConfigurationFailure() = runBlocking {
        assertFalse(isRetryableExternalFavoriteAiFailure(IllegalStateException("AI config not set")))
        assertFalse(isRetryableExternalFavoriteAiFailure(IllegalStateException("HTTP 401 unauthorized")))
        assertTrue(isRetryableExternalFavoriteAiFailure(IllegalStateException("HTTP 429 rate limited")))
        assertFalse(isRetryableExternalFavoriteAiFailure(com.dailysatori.service.ai.AiHttpFailure(429, 123_000)))
        assertTrue(isRetryableExternalFavoriteAiFailure(IllegalStateException("socket timeout")))
    }

    @Test
    fun organizerDoesNotRetryFailedAiItemsDuringNormalSyncBudget() = runBlocking {
        withRepositories { _, sources, items, articles ->
            val sourceId = saveXSource(sources)
            val (item, _) = items.upsertDraft(sourceId, xDraft("post-failed", text = "failed text"))
            val articleId = articles.insert(
                title = "Failed favorite",
                aiContent = "failed text",
                aiMarkdownContent = "# X 收藏\n\n## 原文\n\nfailed text\n\n## AI 整理\n\n待整理",
                url = "https://x.com/daily/status/post-failed",
                status = "completed",
            )
            items.markImported(item.id, articleId, duplicateLinked = false)
            items.markAiState(item.id, ExternalItemAiStatus.failed.name, "ai_failed", "previous failure")
            var aiCalls = 0

            val organized = ExternalFavoriteAiOrganizer(
                itemRepo = items,
                articleRepo = articles,
                generateAnalysis = {
                    aiCalls += 1
                    ExternalFavoriteAiAnalysis("AI title", "AI summary", "AI markdown")
                },
            ).organizePendingForSource(sourceId, limit = 10, includeFailed = false)

            assertEquals(0, organized)
            assertEquals(0, aiCalls)
            assertEquals("failed", items.getBySource(sourceId).single().ai_status)
        }
    }

    @Test
    fun organizerRetriesFailedAiItemsWhenExplicitlyRequested() = runBlocking {
        withRepositories { _, sources, items, articles ->
            val sourceId = saveXSource(sources)
            val (item, _) = items.upsertDraft(sourceId, xDraft("post-failed-retry", text = "retry text"))
            val articleId = articles.insert(
                title = "Retry favorite",
                aiContent = "retry text",
                aiMarkdownContent = "# X 收藏\n\n## 原文\n\nretry text\n\n## AI 整理\n\n待整理",
                url = "https://x.com/daily/status/post-failed-retry",
                status = "completed",
            )
            items.markImported(item.id, articleId, duplicateLinked = false)
            items.markAiState(item.id, ExternalItemAiStatus.failed.name, "ai_failed", "previous failure")

            val organized = ExternalFavoriteAiOrganizer(
                itemRepo = items,
                articleRepo = articles,
                generateAnalysis = {
                    ExternalFavoriteAiAnalysis("Retry AI title", "Retry AI summary", "Retry AI markdown")
                },
            ).organizePendingForSource(sourceId, limit = 10, includeFailed = true)

            assertEquals(1, organized)
            assertEquals("completed", items.getBySource(sourceId).single().ai_status)
            assertTrue(articles.getById(articleId)!!.ai_markdown_content.orEmpty().contains("Retry AI markdown"))
        }
    }

    @Test
    fun aPageThatArrivesAfterTheSourceWasRemovedIsNotStored() = runBlocking {
        withRepositories { _, sources, items, _ ->
            val sourceId = saveXSource(sources)
            val removed = mutableListOf<Long>()
            val connector = RemovingDuringFetchConnector(
                onFetch = { removed += sourceId; sources.remove(sourceId) },
                page = FavoriteFetchPage(listOf(xDraft("late-1")), nextCursor = null),
            )
            val service = FavoriteSyncService(sources, items, FavoriteConnectorRegistry(listOf(connector)))

            service.syncSource(sourceId, FavoriteSyncMode.sync)

            assertEquals(1, connector.fetchCalls, "the run stops instead of requesting another page")
            assertEquals(0, items.countBySource(sourceId).toInt(), "a late page is written nowhere")
            assertTrue(removed.isNotEmpty())
            assertTrue(sources.getEnabled().isEmpty(), "the removed source is not revived by the run")
            assertTrue((sources.getById(sourceId)?.removed_at ?: 0L) > 0L, "the row keeps its removal mark")
        }
    }

    @Test
    fun xLatestPageAfterRemovalWritesNoItemAndKeepsTheCursor() = runBlocking {
        withRepositories { _, sources, items, _ ->
            val sourceId = saveXSource(sources, configJson = "\"{\\\"transport\\\":\\\"api\\\"}\"")
            val before = sources.getById(sourceId)!!.config_json
            val connector = RemovingDuringFetchConnector(
                onFetch = { sources.remove(sourceId) },
                page = FavoriteFetchPage(listOf(xDraft("x-1"), xDraft("x-2")), nextCursor = "page-2"),
            )
            val service = FavoriteSyncService(sources, items, FavoriteConnectorRegistry(listOf(connector)))

            service.syncSource(sourceId, FavoriteSyncMode.sync)

            assertEquals(1, connector.fetchCalls, "no next page is requested")
            assertEquals(0, items.countBySource(sourceId).toInt(), "old items are never written")
            assertEquals(before, sources.getById(sourceId)?.config_json, "the old cursor/config is untouched")
        }
    }

    @Test
    fun xPrivateRssDocumentAfterRemovalWritesNoItemsAndKeepsThePendingCheckpoint() = runBlocking {
        withRepositories { _, sources, items, _ ->
            val subscription = "https://feeds.example/x.rss"
            val authJson = xFavoritesRssAuthJson("""{"access_token":"kept"}""", subscription, "rss-token")
            val sourceId = saveXSource(
                sources,
                authJson = authJson,
                configJson = xFavoritesRssConfigJson("", generation = 1),
            )
            assertTrue(sources.getById(sourceId)!!.usesXRssTransport(), "the source really is on the private RSS branch")
            val entryFingerprint = sha256Hex(subscription)
            var pendingAtRemoval: RssWalkCheckpoint? = null
            val cursors = mutableListOf<String?>()
            val connector = object : FavoriteConnector {
                override val provider: String = ExternalFavoriteProvider.X.id
                override val capabilities: FavoriteConnectorCapabilities = xCapabilities()
                var fetchCalls = 0

                override suspend fun fetchPage(
                    source: External_favorite_source,
                    cursor: String?,
                    pageSize: Int,
                    httpLogger: FavoriteSyncHttpLogger,
                    taskId: Long?,
                    shouldFetchDetail: FavoriteFetchDetailPolicy,
                    sinceExternalId: String?,
                ): FavoriteFetchPage {
                    fetchCalls += 1
                    cursors += cursor
                    // The walk starts at the subscription address itself.
                    assertEquals(subscription, cursor)
                    pendingAtRemoval = readRssWalkCheckpoint(sources.getById(sourceId)!!.config_json, entryFingerprint)
                    sources.remove(sourceId)
                    return FavoriteFetchPage(
                        items = listOf(xDraft("rss-1"), xDraft("rss-2")),
                        nextCursor = "https://feeds.example/x-2.rss",
                    )
                }
            }
            val service = FavoriteSyncService(sources, items, FavoriteConnectorRegistry(listOf(connector)))

            service.syncSource(sourceId, FavoriteSyncMode.sync)

            assertEquals(listOf<String?>(subscription), cursors.toList(), "only the entry document is requested")
            assertEquals(0, items.countBySource(sourceId).toInt(), "old page items are never written")
            val after = readRssWalkCheckpoint(sources.getById(sourceId)!!.config_json, entryFingerprint)
            assertEquals<RssWalkCheckpoint?>(pendingAtRemoval, after, "the pending checkpoint is not advanced by the late page")
        }
    }

    @Test
    fun anOldAuthFailureNeverMarksTheReplacedSource() = runBlocking {
        withRepositories { _, sources, items, _ ->
            val sourceId = saveXSource(sources, configJson = xFavoritesApiConfigJson("", 1))
            assertFalse(sources.getById(sourceId)!!.usesXRssTransport(), "the fixture really is on the API transport")
            val connector = FailingAfterFetchConnector(
                onFetch = { sources.remove(sourceId) },
                error = FavoriteAuthException(401, "old 401"),
            )
            val service = FavoriteSyncService(sources, items, FavoriteConnectorRegistry(listOf(connector)))

            assertFailsWith<com.dailysatori.service.contentsource.SyncOwnership.Lost> {
                service.syncSource(sourceId, FavoriteSyncMode.sync)
            }

            val row = sources.getById(sourceId)!!
            assertNotEquals("auth_required", row.status, "the new configuration is not marked as needing auth")
            assertEquals("", row.last_error_code)
        }
    }

    @Test
    fun anOldRateLimitNeitherMarksNorSchedulesTheReplacedSource() = runBlocking {
        withRepositories { _, sources, items, _ ->
            val sourceId = saveXSource(sources, configJson = xFavoritesApiConfigJson("", 1))
            assertFalse(sources.getById(sourceId)!!.usesXRssTransport())
            val connector = FailingAfterFetchConnector(
                onFetch = { sources.remove(sourceId) },
                error = FavoriteRateLimitException(429, 1_900_000_000_000L, "old 429"),
            )
            val service = FavoriteSyncService(sources, items, FavoriteConnectorRegistry(listOf(connector)))

            assertFailsWith<com.dailysatori.service.contentsource.SyncOwnership.Lost> {
                service.syncSource(sourceId, FavoriteSyncMode.sync)
            }

            val row = sources.getById(sourceId)!!
            assertNotEquals("rate_limited", row.status)
            assertEquals(null, row.rate_limit_reset_at, "no retry time is stored for the replaced source")
        }
    }

    @Test
    fun aCancellationOfAnOldConfigurationStillPropagatesAndWritesNoStatus() = runBlocking {
        withRepositories { _, sources, items, _ ->
            val sourceId = saveXSource(sources, configJson = xFavoritesApiConfigJson("", 1))
            assertFalse(sources.getById(sourceId)!!.usesXRssTransport())
            val connector = FailingAfterFetchConnector(
                onFetch = { sources.remove(sourceId) },
                error = kotlinx.coroutines.CancellationException("cancelled elsewhere"),
            )
            val service = FavoriteSyncService(sources, items, FavoriteConnectorRegistry(listOf(connector)))

            assertFailsWith<kotlinx.coroutines.CancellationException> {
                service.syncSource(sourceId, FavoriteSyncMode.sync)
            }

            val row = sources.getById(sourceId)!!
            assertNotEquals("failed", row.status)
        }
    }

    @Test
    fun aCurrentAuthFailureIsStillReported() = runBlocking {
        withRepositories { _, sources, items, _ ->
            val sourceId = saveXSource(sources, configJson = xFavoritesApiConfigJson("", 1))
            assertFalse(sources.getById(sourceId)!!.usesXRssTransport())
            val connector = FailingAfterFetchConnector(
                onFetch = {},
                error = FavoriteAuthException(401, "current 401"),
            )
            val service = FavoriteSyncService(sources, items, FavoriteConnectorRegistry(listOf(connector)))

            assertFailsWith<FavoriteAuthException> { service.syncSource(sourceId, FavoriteSyncMode.sync) }
            assertEquals("auth_required", sources.getById(sourceId)!!.status)
        }
    }

    private class FailingAfterFetchConnector(
        private val onFetch: suspend () -> Unit,
        private val error: Throwable,
    ) : FavoriteConnector {
        override val provider: String = ExternalFavoriteProvider.X.id
        override val capabilities: FavoriteConnectorCapabilities = xCapabilities()
        var fetchCalls = 0

        override suspend fun fetchPage(
            source: External_favorite_source,
            cursor: String?,
            pageSize: Int,
            httpLogger: FavoriteSyncHttpLogger,
            taskId: Long?,
            shouldFetchDetail: FavoriteFetchDetailPolicy,
            sinceExternalId: String?,
        ): FavoriteFetchPage {
            fetchCalls += 1
            onFetch()
            throw error
        }
    }

    private class RemovingDuringFetchConnector(
        private val onFetch: suspend () -> Unit,
        private val page: FavoriteFetchPage,
    ) : FavoriteConnector {
        override val provider: String = ExternalFavoriteProvider.X.id
        override val capabilities: FavoriteConnectorCapabilities = xCapabilities()
        var fetchCalls = 0

        override suspend fun fetchPage(
            source: External_favorite_source,
            cursor: String?,
            pageSize: Int,
            httpLogger: FavoriteSyncHttpLogger,
            taskId: Long?,
            shouldFetchDetail: FavoriteFetchDetailPolicy,
            sinceExternalId: String?,
        ): FavoriteFetchPage {
            fetchCalls += 1
            if (fetchCalls == 1) onFetch()
            return page
        }
    }

    private suspend fun withRepositories(
        block: suspend (
            db: DailySatoriDatabase,
            sources: ExternalFavoriteSourceRepository,
            items: ExternalFavoriteItemRepository,
            articles: ArticleRepository,
        ) -> Unit,
    ) {
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        driver.execute(null, "PRAGMA foreign_keys=ON", 0)
        DailySatoriDatabase.Schema.create(driver)
        val db = DailySatoriDatabase(driver)
        val sources = ExternalFavoriteSourceRepository(db = db)
        val items = ExternalFavoriteItemRepository(db)
        val articles = ArticleRepository(db)
        block(db, sources, items, articles)
    }

    private fun saveXSource(
        sources: ExternalFavoriteSourceRepository,
        accountId: String = "acct-1",
        authJson: String = """{"access_token":"secret"}""",
        enabled: Boolean = true,
        configJson: String = "",
    ): Long = sources.save(
        provider = ExternalFavoriteProvider.X.id,
        displayName = "X Favorites",
        accountId = accountId,
        accountName = "@daily",
        authJson = authJson,
        enabled = enabled,
        configJson = configJson,
    )

    private companion object {
        fun com.dailysatori.shared.db.External_favorite_item.toTestAiInput(): ExternalFavoriteAiInput =
            ExternalFavoriteAiInput(
                provider = provider,
                title = title,
                text = text,
                authorName = author_name,
                sourceCreatedAt = source_created_at,
                canonicalUrl = canonical_url.orEmpty(),
            )

        fun xDraft(
            externalId: String,
            text: String = "Body $externalId",
            normalizedJson: String = """{"id":"$externalId"}""",
        ): ExternalFavoriteItemDraft = ExternalFavoriteItemDraft(
            provider = ExternalFavoriteProvider.X.id,
            externalId = externalId,
            canonicalUrl = "https://x.com/daily/status/$externalId",
            title = "Title $externalId",
            text = text,
            authorName = "Author",
            sourceCreatedAt = 1_700_000_000_000,
            favoritedAt = 1_700_000_100_000,
            normalizedJson = normalizedJson,
            contentHash = "content-$externalId-$text",
            aiInputHash = "ai-$externalId-$text",
        )

        fun xCapabilities(
            maxPagesPerRun: Int = 3,
            maxItemsPerRun: Int = 300,
        ): FavoriteConnectorCapabilities = FavoriteConnectorCapabilities(
            maxPageSize = 100,
            defaultBackoffMinutes = 15,
            maxPagesPerRun = maxPagesPerRun,
            maxItemsPerRun = maxItemsPerRun,
            supportsFolders = false,
            supportsFavoritedAt = false,
            supportsWriteBack = false,
            supportsRefreshToken = true,
        )

        fun testAiConfig(provider: String, apiAddress: String): Ai_config = Ai_config(
            id = 1,
            provider = provider,
            api_address = apiAddress,
            api_token = "token",
            model_name = "model",
            is_default = 1,
            created_at = 1,
            updated_at = 1,
        )

        const val IMPORT_RETRY_EXPECTED_LIMIT = 50L
    }

    private open class FakeConnector(
        override val capabilities: FavoriteConnectorCapabilities = xCapabilities(),
        private val pages: List<FavoriteFetchPage>,
        private val failOnFetch: Boolean = false,
        private val failWithRateLimitOnFetch: Int? = null,
        private val rateLimitResetAt: Long? = null,
    ) : FavoriteConnector {
        override val provider: String = ExternalFavoriteProvider.X.id
        val cursors = mutableListOf<String?>()
        val pageSizes = mutableListOf<Int>()
        val sinceExternalIds = mutableListOf<String?>()
        val fetchAuthJsons = mutableListOf<String>()
        var fetchCalls = 0

        override suspend fun fetchPage(
            source: External_favorite_source,
            cursor: String?,
            pageSize: Int,
            httpLogger: FavoriteSyncHttpLogger,
            taskId: Long?,
            shouldFetchDetail: FavoriteFetchDetailPolicy,
            sinceExternalId: String?,
        ): FavoriteFetchPage {
            fetchCalls += 1
            cursors += cursor
            pageSizes += pageSize
            sinceExternalIds += sinceExternalId
            fetchAuthJsons += source.auth_json
            if (failWithRateLimitOnFetch == fetchCalls) {
                throw XFavoriteRateLimitException(statusCode = 429, rateLimitResetAt = rateLimitResetAt)
            }
            if (failOnFetch) error("retry_failed must not fetch provider pages")
            return pages.getOrElse(fetchCalls - 1) { FavoriteFetchPage(emptyList(), null) }
        }
    }

    private class AutomaticProbeConnector(
        private val probe: FavoriteFetchPage,
        pages: List<FavoriteFetchPage> = emptyList(),
    ) : FakeConnector(pages = pages) {
        var probeCalls = 0

        override suspend fun probePage(
            source: External_favorite_source,
            pageSize: Int,
            httpLogger: FavoriteSyncHttpLogger,
            taskId: Long?,
        ): FavoriteFetchPage {
            probeCalls += 1
            return probe
        }
    }

    private class MigrationBlockingConnector : FavoriteConnector {
        override val provider: String = ExternalFavoriteProvider.X.id
        override val capabilities: FavoriteConnectorCapabilities = xCapabilities()
        override val requiresRssMigration: Boolean = true
        var fetchCalls = 0
        var refreshCalls = 0

        override suspend fun refreshAuth(source: External_favorite_source): External_favorite_source {
            refreshCalls += 1
            return source
        }

        override suspend fun fetchPage(
            source: External_favorite_source,
            cursor: String?,
            pageSize: Int,
            httpLogger: FavoriteSyncHttpLogger,
            taskId: Long?,
            shouldFetchDetail: FavoriteFetchDetailPolicy,
            sinceExternalId: String?,
        ): FavoriteFetchPage {
            fetchCalls += 1
            return FavoriteFetchPage(emptyList(), null)
        }
    }

    private class RefreshingConnector(
        private val refreshedAuthJson: String,
        pages: List<FavoriteFetchPage>,
    ) : FakeConnector(pages = pages) {
        var refreshCalls = 0

        override suspend fun refreshAuth(source: External_favorite_source): External_favorite_source {
            refreshCalls += 1
            return source.copy(auth_json = refreshedAuthJson)
        }
    }

    private class RateLimitedConnector(
        private val resetAt: Long,
    ) : FavoriteConnector {
        override val provider: String = ExternalFavoriteProvider.X.id
        override val capabilities: FavoriteConnectorCapabilities = xCapabilities()

        override suspend fun fetchPage(
            source: External_favorite_source,
            cursor: String?,
            pageSize: Int,
            httpLogger: FavoriteSyncHttpLogger,
            taskId: Long?,
            shouldFetchDetail: FavoriteFetchDetailPolicy,
            sinceExternalId: String?,
        ): FavoriteFetchPage {
            throw XFavoriteRateLimitException(statusCode = 429, rateLimitResetAt = resetAt)
        }
    }

    private class CancellingConnector : FavoriteConnector {
        override val provider: String = ExternalFavoriteProvider.X.id
        override val capabilities: FavoriteConnectorCapabilities = xCapabilities()

        override suspend fun fetchPage(
            source: External_favorite_source,
            cursor: String?,
            pageSize: Int,
            httpLogger: FavoriteSyncHttpLogger,
            taskId: Long?,
            shouldFetchDetail: FavoriteFetchDetailPolicy,
            sinceExternalId: String?,
        ): FavoriteFetchPage {
            throw CancellationException("sync cancelled")
        }
    }

    private class SerializingConnector : FavoriteConnector {
        override val provider: String = ExternalFavoriteProvider.X.id
        override val capabilities: FavoriteConnectorCapabilities = xCapabilities(maxPagesPerRun = 1)
        var fetchCalls = 0
        var activeFetches = 0
        var overlapped = false

        override suspend fun fetchPage(
            source: External_favorite_source,
            cursor: String?,
            pageSize: Int,
            httpLogger: FavoriteSyncHttpLogger,
            taskId: Long?,
            shouldFetchDetail: FavoriteFetchDetailPolicy,
            sinceExternalId: String?,
        ): FavoriteFetchPage {
            activeFetches += 1
            if (activeFetches > 1) overlapped = true
            delay(25)
            fetchCalls += 1
            activeFetches -= 1
            return FavoriteFetchPage(listOf(xDraft("post-$fetchCalls")), null)
        }
    }

    private class RecordingHttpLogger : FavoriteSyncHttpLogger {
        val entries = mutableListOf<String>()

        override fun logRequest(
            taskId: Long?,
            label: String,
            method: String,
            url: String,
            parameters: Map<String, String>,
            requestId: String?,
            attempt: Int?,
            kind: String?,
        ) {
            entries += "request:$taskId:$label:$method:$url:${parameters.entries.joinToString("&") { "${it.key}=${it.value}" }}"
        }

        override fun logResponse(
            taskId: Long?,
            label: String,
            statusCode: Int,
            headers: Map<String, String>,
            body: String,
            requestId: String?,
            attempt: Int?,
            kind: String?,
        ) {
            entries += "response:$taskId:$label:$statusCode:${headers.entries.joinToString(",") { "${it.key}=${it.value}" }}:$body"
        }
    }
}
