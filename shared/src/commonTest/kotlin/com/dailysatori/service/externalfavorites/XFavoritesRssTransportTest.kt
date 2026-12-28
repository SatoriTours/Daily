package com.dailysatori.service.externalfavorites

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import com.dailysatori.data.repository.ArticleRepository
import com.dailysatori.data.repository.ExternalFavoriteItemRepository
import com.dailysatori.data.repository.ExternalFavoriteSourceRepository
import com.dailysatori.service.remotenews.REMOTE_FEED_AUTOMATIC_PAGE_BUDGET
import com.dailysatori.service.diagnostics.DiagnosticLog
import com.dailysatori.service.diagnostics.DiagnosticTrace
import com.dailysatori.service.diagnostics.TaskHttpCapture
import com.dailysatori.service.diagnostics.TaskHttpRecord
import com.dailysatori.service.diagnostics.TaskHttpSink
import com.dailysatori.service.remotenews.RemoteNewsService
import com.dailysatori.shared.db.DailySatoriDatabase
import com.dailysatori.shared.db.External_favorite_source
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.Headers
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.InternalAPI
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.yield
import kotlinx.coroutines.withContext
import kotlinx.io.Source
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.yield
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class XFavoritesRssTransportTest {
    @Test
    fun previewReadsPrivateFeedWithoutWritingOrBindingArticles() = runBlocking {
        val fixture = RssFixture { feed(
            item("111"),
            item("222"),
            item("111", guid = "guid-111-again"),
        ) }
        try {
            val sourceId = fixture.saveSource()
            val preview = fixture.switchService.preview(sourceId, FEED_URL, TOKEN)

            val success = assertIs<XFavoritesRssPreviewResult.Success>(preview)
            assertEquals(2, success.newItems)
            assertEquals(0, success.existingItems)
            assertEquals(0, success.unverifiedEntries)
            assertEquals(1, success.duplicateEntries)
            assertEquals("current_window", success.scope)
            assertTrue(success.requiresConfirmation)
            assertEquals(0L, fixture.items.countBySource(sourceId))
            assertEquals(0L, fixture.articles.count())
            assertEquals(OAUTH_JSON, fixture.sources.getById(sourceId)!!.auth_json)
            assertEquals("", fixture.sources.getById(sourceId)!!.config_json)
            assertEquals(listOf<String?>("Bearer $TOKEN"), fixture.authorizations)
        } finally {
            fixture.close()
        }
    }

    @Test
    fun oldOAuthIsNeverSentAsTheRssBearer() = runBlocking {
        val fixture = RssFixture { feed(item("111")) }
        try {
            val sourceId = fixture.saveSource(authJson = """{"access_token":"old-oauth"}""")
            val preview = fixture.switchService.preview(sourceId, FEED_URL, token = "")

            assertIs<XFavoritesRssPreviewResult.Success>(preview)
            assertEquals(listOf<String?>(null), fixture.authorizations)
        } finally {
            fixture.close()
        }
    }

    @Test
    fun switchNeedsExplicitConfirmationAndAnUnchangedFeedFingerprint() = runBlocking {
        val fixture = RssFixture { feed(item("111"), item("222")) }
        try {
            val sourceId = fixture.saveSource()
            fixture.preview(sourceId)

            val denied = fixture.switchService.switchToRss(
                sourceId, FEED_URL, TOKEN, confirmed = false, previewToken = "token",
            )
            val deniedFailure = assertIs<XFavoritesRssSwitchResult.Failure>(denied)
            assertEquals(XFavoritesRssErrorCode.confirmation_required, deniedFailure.code)

            val missing = fixture.switchService.switchToRss(
                sourceId, FEED_URL, TOKEN, confirmed = true, previewToken = "",
            )
            val missingFailure = assertIs<XFavoritesRssSwitchResult.Failure>(missing)
            assertEquals(XFavoritesRssErrorCode.preview_required, missingFailure.code)
            assertEquals("", fixture.sources.getById(sourceId)!!.config_json)
            assertEquals(OAUTH_JSON, fixture.sources.getById(sourceId)!!.auth_json)
        } finally {
            fixture.close()
        }
    }

    @Test
    fun switchingTwiceIsIdempotentAndKeepsExistingItemsAndArticles() = runBlocking {
        val fixture = RssFixture { feed(item("111"), item("222")) }
        try {
            val sourceId = fixture.saveSource(
                configJson = """{"x_latest_cursor":"old-cursor","history_complete":true,"keep":"yes"}""",
            )
            val existing = fixture.items.upsertDraft(
                sourceId,
                draft("111", text = "完整正文".repeat(120)),
            ).first
            ExternalFavoriteImporter(fixture.items, fixture.articles).importPendingForSource(sourceId, 10)
            val articleId = fixture.items.getBySourceExternalId(sourceId, "111")!!.article_id
            assertNotNull(articleId)
            fixture.sources.markSyncFailed(sourceId, "auth_failed", "旧传输错误", "auth_required")

            val first = fixture.preview(sourceId)
            assertEquals(1, first.newItems)
            assertEquals(1, first.existingItems)
            assertEquals(1, first.linkedArticles)

            val switched = fixture.switchService.switchToRss(
                sourceId, FEED_URL, TOKEN, confirmed = true, previewToken = first.confirmationToken,
            )
            assertIs<XFavoritesRssSwitchResult.Success>(switched)

            val secondPreview = fixture.preview(sourceId)
            val switchedAgain = fixture.switchService.switchToRss(
                sourceId, FEED_URL, TOKEN, confirmed = true, previewToken = secondPreview.confirmationToken,
            )
            assertIs<XFavoritesRssSwitchResult.Success>(switchedAgain)

            val source = fixture.sources.getById(sourceId)!!
            assertEquals("rss", xFavoriteTransport(source.config_json))
            assertFalse(source.config_json.contains("x_latest_cursor"))
            assertFalse(source.config_json.contains("history_complete"))
            assertTrue(source.config_json.contains("\"keep\":\"yes\""))
            assertFalse(source.config_json.contains(FEED_URL))
            assertFalse(source.config_json.contains(TOKEN))
            assertTrue(source.auth_json.contains(FEED_URL))
            assertTrue(source.auth_json.contains(TOKEN))
            assertTrue(source.auth_json.contains("old-oauth"))
            assertEquals("idle", source.status)
            assertEquals("", source.last_error_code)
            assertEquals("", source.last_error_message)
            // Switching is not a sync: it must preserve the existing item instead of deleting or duplicating it.
            assertEquals(1L, fixture.items.countBySource(sourceId))
            fixture.sync(sourceId)
            assertEquals(2L, fixture.items.countBySource(sourceId))
            assertEquals("完整正文".repeat(120), fixture.items.getBySourceExternalId(sourceId, "111")!!.text)
            assertEquals(articleId, fixture.items.getBySourceExternalId(sourceId, "111")!!.article_id)
            assertEquals(existing.id, fixture.items.getBySourceExternalId(sourceId, "111")!!.id)
        } finally {
            fixture.close()
        }
    }

    @Test
    fun syncingTwiceDoesNotDuplicateArticlesAndNeverDeletesItemsMissingFromTheFeed() = runBlocking {
        var body = feed(item("111"), item("222"))
        val fixture = RssFixture { body }
        try {
            val sourceId = fixture.saveSource()
            val preview = fixture.preview(sourceId)
            fixture.switchService.switchToRss(
                sourceId, FEED_URL, TOKEN, confirmed = true, previewToken = preview.confirmationToken,
            )

            fixture.sync(sourceId)
            assertEquals(setOf("111", "222"), fixture.items.getBySource(sourceId).map { it.external_id }.toSet())
            assertEquals(2L, fixture.articles.count())

            fixture.sync(sourceId)
            assertEquals(2L, fixture.items.countBySource(sourceId))

            body = feed(item("222"), item("333"))
            fixture.sync(sourceId)

            assertEquals(setOf("111", "222", "333"), fixture.items.getBySource(sourceId).map { it.external_id }.toSet())
            assertEquals(3L, fixture.items.countBySource(sourceId))
            assertEquals(3L, fixture.articles.count())
            assertEquals(1, fixture.items.getBySource(sourceId).count { it.external_id == "222" })
            assertNotNull(fixture.articles.getByUrl("https://x.com/daily/status/111"))
            assertEquals(3, fixture.items.getBySource(sourceId).count { it.article_id != null })
        } finally {
            fixture.close()
        }
    }

    @Test
    fun existingShortBodyAndArticleAreNeverOverwrittenByLongerFeedSummary() = runBlocking {
        // The new summary is longer than the saved body and has no truncation marker: neither fact is
        // allowed to turn it into evidence that the saved content can be replaced.
        val fixture = RssFixture { feed(item("111", description = "这是一段比原文更长的新摘要，没有任何省略号")) }
        try {
            val sourceId = fixture.saveSource()
            val savedText = "短原文"
            val itemId = fixture.items.upsertDraft(sourceId, draft("111", text = savedText)).first.id
            ExternalFavoriteImporter(fixture.items, fixture.articles).importPendingForSource(sourceId, 10)
            val articleBefore = fixture.articles.getByUrl("https://x.com/daily/status/111")!!
            fixture.driver.execute(null, "UPDATE external_favorite_item SET ai_input_hash='' WHERE id=$itemId", 0)
            fixture.switchService.switchToRss(
                sourceId, FEED_URL, TOKEN, confirmed = true,
                previewToken = fixture.preview(sourceId).confirmationToken,
            )

            fixture.sync(sourceId)

            val saved = fixture.items.getBySourceExternalId(sourceId, "111")!!
            assertEquals(savedText, saved.text)
            val articleAfter = fixture.articles.getByUrl("https://x.com/daily/status/111")!!
            assertEquals(articleBefore.id, articleAfter.id)
            assertEquals(articleBefore.ai_markdown_content, articleAfter.ai_markdown_content)
            assertFalse(articleAfter.ai_markdown_content.orEmpty().contains("更长的新摘要"))
        } finally {
            fixture.close()
        }
    }

    @Test
    fun aQueuedOrStaleXCursorNeverCallsTheOfficialApi() = runBlocking {
        val fixture = RssFixture { feed(item("111")) }
        try {
            val sourceId = fixture.saveSource(
                authJson = """{"access_token":"old-oauth","rss_url":"$FEED_URL","rss_token":"$TOKEN"}""",
                configJson = """{"transport":"rss","x_latest_cursor":"old-cursor","history_cursor":"old-history"}""",
            )

            fixture.sync(sourceId, automatic = true)

            assertEquals(1L, fixture.items.countBySource(sourceId))
            assertTrue(fixture.requestUrls.isNotEmpty())
            assertTrue(fixture.requestUrls.all { it.startsWith("https://private.example/feeds/x.xml") })
            assertTrue(fixture.requestUrls.none { it.contains("api.x.com") })
        } finally {
            fixture.close()
        }
    }

    @Test
    fun authorizationAndMalformedFeedFailuresDoNotWriteOrEchoThePrivateAddress() = runBlocking {
        val unauthorized = RssFixture(
            body = { """{"error":"unauthorized https://private.example/feeds/x.xml?token=$TOKEN"}""" },
            status = HttpStatusCode.Unauthorized,
        )
        try {
            val sourceId = unauthorized.saveSource()
            val result = unauthorized.switchService.preview(sourceId, FEED_URL, TOKEN)
            val failure = assertIs<XFavoritesRssPreviewResult.Failure>(result)
            assertEquals(XFavoritesRssErrorCode.auth_failed, failure.code)
            assertFalse(failure.message.contains(TOKEN))
            assertFalse(failure.message.contains("private.example"))
            assertEquals("", unauthorized.sources.getById(sourceId)!!.config_json)
            assertEquals(OAUTH_JSON, unauthorized.sources.getById(sourceId)!!.auth_json)
        } finally {
            unauthorized.close()
        }

        val malformed = RssFixture(body = { "<html>not a feed</html>" })
        try {
            val sourceId = malformed.saveSource()
            val result = malformed.switchService.preview(sourceId, FEED_URL, TOKEN)
            val failure = assertIs<XFavoritesRssPreviewResult.Failure>(result)
            assertEquals(XFavoritesRssErrorCode.not_feed, failure.code)
            assertEquals("", malformed.sources.getById(sourceId)!!.config_json)
        } finally {
            malformed.close()
        }
    }

    @Test
    fun privateFeedBodiesAreNotWrittenToTaskHttpCapture() = runBlocking {
        val fixture = RssFixture { feed(item("111")) }
        val records = mutableListOf<TaskHttpRecord>()
        val previous = TaskHttpCapture.session
        val sink = TaskHttpSink { _, _, record -> records += record }
        previous.bind(sink)
        val taskId = 91L
        previous.arm(taskId, "x-rss-test")
        try {
            val sourceId = fixture.saveSource()
            val result = withContext(DiagnosticLog.traceContext(DiagnosticTrace("trace", taskId))) {
                fixture.switchService.preview(sourceId, FEED_URL, TOKEN)
            }
            assertIs<XFavoritesRssPreviewResult.Success>(result)
            assertFalse(records.any { it.body?.contains(TOKEN) == true })
            assertFalse(records.any { it.body?.contains("Body 111") == true })
        } finally {
            previous.disarm(taskId)
            previous.bind(null)
            fixture.close()
        }
    }

    @Test
    fun githubConnectorPathIsStillRegistered() {
        val registry = FavoriteConnectorRegistry.default()
        assertEquals(ExternalFavoriteProvider.GITHUB.id, registry.get(ExternalFavoriteProvider.GITHUB.id)?.provider)
        assertEquals(ExternalFavoriteProvider.X.id, registry.get(ExternalFavoriteProvider.X.id)?.provider)
    }

    @Test
    fun oldOAuthRefreshWaitsAtHeldGateThenSeesRssCommit() = runBlocking {
        val fixture = RssFixture { feed(item("111")) }
        try {
            val sourceId = fixture.saveSource(
                authJson = """{"access_token":"old-oauth","refresh_token":"refresh-1","client_id":"client-1","expires_at":0}""",
            )
            val staleSnapshot = fixture.sources.getById(sourceId)!!
            val gateHeld = CompletableDeferred<Unit>()
            val releaseGate = CompletableDeferred<Unit>()
            val holder = async {
                fixture.sourceLocks.withOfficialGate(sourceId) {
                    gateHeld.complete(Unit)
                    releaseGate.await()
                    // Same repository primitive used by switchToRss at its commit line.
                    fixture.commitRss(sourceId)
                }
            }
            gateHeld.await()

            val connector = XBookmarksConnector(
                client = fixture.http,
                sourceRepository = fixture.sources,
                sourceLocks = fixture.sourceLocks,
            )
            val refreshJob = async(start = CoroutineStart.UNDISPATCHED) {
                connector.refreshAuth(staleSnapshot)
            }
            assertFalse(refreshJob.isCompleted)
            assertTrue(fixture.requestUrls.isEmpty(), "OAuth must not reach the network while the gate is held")

            releaseGate.complete(Unit)
            holder.await()
            val refreshed = refreshJob.await()

            assertTrue(refreshed.usesXRssTransport())
            assertTrue(fixture.requestUrls.isEmpty())
            val source = fixture.sources.getById(sourceId)!!
            assertEquals("rss", xFavoriteTransport(source.config_json))
            assertEquals(1L, xTransportGeneration(source.config_json))
            assertTrue(source.auth_json.contains(FEED_URL))
            assertTrue(source.auth_json.contains(TOKEN))
            assertTrue(source.auth_json.contains("old-oauth"))
            assertTrue(source.auth_json.contains("refresh-1"))
        } finally {
            fixture.close()
        }
    }

    @Test
    fun staleLookupWaitsAtHeldGateThenIsRejectedByRssCommit() = runBlocking {
        val fixture = RssFixture { feed(item("111")) }
        try {
            val sourceId = fixture.saveSource()
            val staleSnapshot = fixture.sources.getById(sourceId)!!
            val precheckReached = CompletableDeferred<Unit>()
            val gateHeld = CompletableDeferred<Unit>()
            val releaseGate = CompletableDeferred<Unit>()
            val holder = async {
                fixture.sourceLocks.withOfficialGate(sourceId) {
                    gateHeld.complete(Unit)
                    releaseGate.await()
                    fixture.commitRss(sourceId)
                }
            }
            gateHeld.await()

            val connector = XBookmarksConnector(
                client = fixture.http,
                sourceRepository = fixture.sources,
                sourceLocks = fixture.sourceLocks,
            )
            val lookupJob = async(start = CoroutineStart.UNDISPATCHED) {
                runCatching {
                    connector.fetchPostById(null, "123") {
                        precheckReached.complete(Unit)
                        staleSnapshot
                    }
                }
            }
            precheckReached.await()
            // Let the lookup run through the no-suspend precheck into the held gate.
            repeat(4) { yield() }
            assertNull(xFavoriteTransport(fixture.sources.getById(sourceId)!!.config_json))
            assertFalse(lookupJob.isCompleted)
            assertTrue(fixture.requestUrls.none { it.contains("api.x.com") })

            releaseGate.complete(Unit)
            holder.await()
            assertTrue(lookupJob.await().isFailure)
            assertTrue(fixture.requestUrls.none { it.contains("api.x.com") })
            val source = fixture.sources.getById(sourceId)!!
            assertEquals("rss", xFavoriteTransport(source.config_json))
            assertEquals(1L, xTransportGeneration(source.config_json))
        } finally {
            fixture.close()
        }
    }

    @Test
    fun staleOAuthRefreshAfterSwitchDoesNotPostOrWrite() = runBlocking {
        val fixture = RssFixture { feed(item("111")) }
        try {
            val sourceId = fixture.saveSource(
                authJson = """{"access_token":"old-oauth","refresh_token":"refresh-1","client_id":"client-1","expires_at":0}""",
            )
            val staleSnapshot = fixture.sources.getById(sourceId)!!
            val preview = fixture.preview(sourceId)
            assertIs<XFavoritesRssSwitchResult.Success>(
                fixture.switchService.switchToRss(
                    sourceId, FEED_URL, TOKEN, confirmed = true, previewToken = preview.confirmationToken,
                ),
            )
            val before = fixture.requestUrls.size

            val connector = XBookmarksConnector(
                client = fixture.http,
                sourceRepository = fixture.sources,
                sourceLocks = fixture.sourceLocks,
            )
            val refreshed = connector.refreshAuth(staleSnapshot)

            assertTrue(refreshed.usesXRssTransport())
            assertTrue(fixture.requestUrls.drop(before).none { it.contains("api.x.com") })
            val source = fixture.sources.getById(sourceId)!!
            assertTrue(source.auth_json.contains(FEED_URL))
            assertFalse(source.auth_json.contains("refresh-2"))
        } finally {
            fixture.close()
        }
    }



    @Test
    fun staleOfficialSnapshotCannotReachXApiAfterSwitch() = runBlocking {
        val fixture = RssFixture { feed(item("111")) }
        try {
            val sourceId = fixture.saveSource(
                authJson = """{"access_token":"old-oauth","rss_url":"$FEED_URL","rss_token":"$TOKEN"}""",
                configJson = """{"transport":"rss"}""",
            )
            val currentRss = fixture.sources.getById(sourceId)!!
            val staleOfficialSnapshot = currentRss.copy(
                config_json = "{}",
                auth_json = """{"access_token":"old-oauth"}""",
            )

            val error = assertFailsWith<IllegalStateException> {
                XBookmarksConnector(client = fixture.http, sourceRepository = fixture.sources)
                    .fetchPostById(null, "123") { staleOfficialSnapshot }
            }

            assertTrue(error.message.orEmpty().contains("private RSS"))
            assertTrue(fixture.requestUrls.none { it.contains("api.x.com") })
        } finally {
            fixture.close()
        }
    }

    @Test
    fun staleOAuthAndConfigWritesCannotRestoreOfficialState() = runBlocking {
        val fixture = RssFixture { feed(item("111")) }
        try {
            val sourceId = fixture.saveSource()
            val preview = fixture.preview(sourceId)
            assertIs<XFavoritesRssSwitchResult.Success>(
                fixture.switchService.switchToRss(
                    sourceId, FEED_URL, TOKEN, confirmed = true, previewToken = preview.confirmationToken,
                ),
            )

            fixture.sources.updateAuthJson(sourceId, """{"access_token":"stale-refresh"}""")
            fixture.sources.updateConfigJson(
                sourceId,
                """{"transport":"official","x_latest_cursor":"old-cursor","last_added_items":99}""",
            )
            fixture.sources.save(
                id = sourceId,
                provider = ExternalFavoriteProvider.X.id,
                displayName = "Stale editor",
                accountId = "acct-1",
                accountName = "@daily",
                authJson = """{"access_token":"stale-save"}""",
                configJson = """{"transport":"official"}""",
            )

            val source = fixture.sources.getById(sourceId)!!
            assertEquals("rss", xFavoriteTransport(source.config_json))
            assertEquals(1L, xTransportGeneration(source.config_json))
            assertFalse(source.config_json.contains("x_latest_cursor"))
            assertTrue(source.auth_json.contains(FEED_URL))
            assertTrue(source.auth_json.contains(TOKEN))
            assertFalse(source.auth_json.contains("stale-refresh"))
            assertFalse(source.auth_json.contains("stale-save"))
        } finally {
            fixture.close()
        }
    }

    @Test
    fun changedSampleAfterPreviewRequiresANewPreview() = runBlocking {
        var body = feed(item("111"))
        val fixture = RssFixture { body }
        try {
            val sourceId = fixture.saveSource()
            val token = fixture.preview(sourceId).confirmationToken
            body = feed(item("222"))

            val changed = fixture.switchService.switchToRss(
                sourceId, FEED_URL, TOKEN, confirmed = true, previewToken = token,
            )

            assertEquals(
                XFavoritesRssErrorCode.feed_changed,
                assertIs<XFavoritesRssSwitchResult.Failure>(changed).code,
            )
            assertEquals("", fixture.sources.getById(sourceId)!!.config_json)
        } finally {
            fixture.close()
        }
    }

    @Test
    fun stalePreviewCannotOverwriteANewerSwitch() = runBlocking {
        val fixture = RssFixture { feed(item("111")) }
        try {
            val sourceId = fixture.saveSource()
            val olderToken = fixture.preview(sourceId).confirmationToken
            val newerToken = fixture.preview(sourceId).confirmationToken

            assertIs<XFavoritesRssSwitchResult.Success>(
                fixture.switchService.switchToRss(
                    sourceId, FEED_URL, TOKEN, confirmed = true, previewToken = olderToken,
                ),
            )
            val stale = fixture.switchService.switchToRss(
                sourceId, FEED_URL, TOKEN, confirmed = true, previewToken = newerToken,
            )
            assertEquals(
                XFavoritesRssErrorCode.stale_preview,
                assertIs<XFavoritesRssSwitchResult.Failure>(stale).code,
            )
            val source = fixture.sources.getById(sourceId)!!
            assertEquals("rss", xFavoriteTransport(source.config_json))
            assertEquals(1L, xTransportGeneration(source.config_json))
        } finally {
            fixture.close()
        }
    }

    @Test
    fun rawEntriesAreValidatedBeforeGuidDedupe() = runBlocking {
        var body = feed(item("111", guid = "same-guid"), item("222", guid = "same-guid"), noLinkItem())
        val fixture = RssFixture { body }
        try {
            val sourceId = fixture.saveSource()
            val mixed = fixture.switchService.preview(sourceId, FEED_URL, TOKEN)
            assertEquals(
                XFavoritesRssErrorCode.unverified_entries,
                assertIs<XFavoritesRssPreviewResult.Failure>(mixed).code,
            )
            assertEquals("", fixture.sources.getById(sourceId)!!.config_json)

            body = feed(item("111", guid = "same-guid"), item("222", guid = "same-guid"))
            val clean = fixture.preview(sourceId)
            assertIs<XFavoritesRssSwitchResult.Success>(
                fixture.switchService.switchToRss(
                    sourceId, FEED_URL, TOKEN, confirmed = true, previewToken = clean.confirmationToken,
                ),
            )
            fixture.sync(sourceId)
            assertEquals(
                setOf("111", "222"),
                fixture.items.getBySource(sourceId).map { it.external_id }.toSet(),
            )
        } finally {
            fixture.close()
        }
    }

    @Test
    fun privateErrorAndRedirectBodiesAreNeverRead() = runBlocking {
        for ((status, headers) in listOf(
            HttpStatusCode.Unauthorized to emptyMap<String, String>(),
            HttpStatusCode.Found to mapOf(HttpHeaders.Location to "https://evil.example/steal"),
        )) {
            val channel = NeverReadByteChannel()
            val fixture = RssFixture(status = status, extraHeaders = headers, contentChannel = channel) { "" }
            try {
                val sourceId = fixture.saveSource()
                val result = fixture.switchService.preview(sourceId, FEED_URL, TOKEN)
                assertIs<XFavoritesRssPreviewResult.Failure>(result)
                assertFalse(channel.readAttempted, "private $status body must stay unread")
                assertEquals(1, fixture.requestUrls.size)
            } finally {
                fixture.close()
            }
        }
    }

    @Test
    fun privateSuccessStillHonoursTheStreamingByteLimit() = runBlocking {
        val fixture = RssFixture { "x".repeat(4_000) }
        try {
            val sourceId = fixture.saveSource()
            val result = fixture.reader.read(
                XFavoritesRssSubscription(FEED_URL, TOKEN),
                maxBytes = 16,
            )
            assertEquals(
                XFavoritesRssErrorCode.too_large,
                assertIs<XFavoritesRssReadResult.Failure>(result).code,
            )
        } finally {
            fixture.close()
        }
    }

    @Test
    fun privateFeedRefusesRedirectWithoutFollowingIt() = runBlocking {
        val fixture = RssFixture(
            status = HttpStatusCode.Found,
            extraHeaders = mapOf(HttpHeaders.Location to "https://evil.example/steal?token=$TOKEN"),
        ) { "" }
        try {
            val sourceId = fixture.saveSource()
            val result = fixture.switchService.preview(sourceId, FEED_URL, TOKEN)
            assertEquals(
                XFavoritesRssErrorCode.redirect_refused,
                assertIs<XFavoritesRssPreviewResult.Failure>(result).code,
            )
            assertEquals(1, fixture.requestUrls.size)
            assertTrue(fixture.requestUrls.single().startsWith("https://private.example/feeds/x.xml"))
            assertFalse(fixture.requestUrls.any { it.contains("evil.example") })
        } finally {
            fixture.close()
        }
    }

    @Test
    fun switchWaitsForInFlightOfficialSyncAndReplayUsesRss() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val requests = mutableListOf<String>()
        val http = HttpClient(MockEngine { request ->
            requests += request.url.toString()
            respond(feed(item("111")), HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/rss+xml"))
        }) {
            followRedirects = false
        }
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).also {
            it.execute(null, "PRAGMA foreign_keys=ON", 0)
            DailySatoriDatabase.Schema.create(it)
        }
        val db = DailySatoriDatabase(driver)
        val sources = ExternalFavoriteSourceRepository(db)
        val items = ExternalFavoriteItemRepository(db)
        val articles = ArticleRepository(db)
        val reader = XFavoritesRssReader(RemoteNewsService(http))
        val locks = FavoriteSourceLocks()
        val switchService = XFavoritesRssSourceService(sources, items, reader, sourceLocks = locks)
        val connector = XBookmarksConnector(
            client = http,
            sourceRepository = sources,
            rssReader = reader,
            sourceLocks = locks,
        )
        val syncService = FavoriteSyncService(
            sourceRepo = sources,
            itemRepo = items,
            registry = FavoriteConnectorRegistry(listOf(connector)),
            importer = ExternalFavoriteImporter(items, articles),
            sourceLocks = locks,
        )
        val blockingLegacy = object : FavoriteConnector {
            override val provider: String = ExternalFavoriteProvider.X.id
            override val capabilities: FavoriteConnectorCapabilities = FavoriteConnectorCapabilities(
                maxPageSize = 100, defaultBackoffMinutes = 15, maxPagesPerRun = 3, maxItemsPerRun = 300,
                supportsFolders = false, supportsFavoritedAt = false, supportsWriteBack = false,
                supportsRefreshToken = true,
            )
            override val requiresRssMigration: Boolean = false

            override suspend fun refreshAuth(source: External_favorite_source): External_favorite_source {
                started.complete(Unit)
                release.await()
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
            ): FavoriteFetchPage = FavoriteFetchPage(emptyList(), null)
        }
        val oldSyncService = FavoriteSyncService(
            sourceRepo = sources,
            itemRepo = items,
            registry = FavoriteConnectorRegistry(listOf(blockingLegacy)),
            importer = ExternalFavoriteImporter(items, articles),
            sourceLocks = locks,
        )
        try {
            val sourceId = sources.save(
                provider = ExternalFavoriteProvider.X.id,
                displayName = "X Favorites",
                accountId = "acct-1",
                accountName = "@daily",
                authJson = """{"access_token":"old-oauth","refresh_token":"refresh-1","client_id":"client-1","expires_at":0}""",
                enabled = true,
            )
            val syncJob = async { oldSyncService.syncSource(sourceId, FavoriteSyncMode.sync) }
            started.await()
            val preview = assertIs<XFavoritesRssPreviewResult.Success>(
                switchService.preview(sourceId, FEED_URL, TOKEN),
            )
            val switchJob = async {
                switchService.switchToRss(
                    sourceId, FEED_URL, TOKEN, confirmed = true, previewToken = preview.confirmationToken,
                )
            }
            assertNull(withTimeoutOrNull(100) { switchJob.await() })

            release.complete(Unit)
            syncJob.await()
            assertIs<XFavoritesRssSwitchResult.Success>(switchJob.await())

            val source = sources.getById(sourceId)!!
            assertEquals("rss", xFavoriteTransport(source.config_json))
            assertTrue(source.auth_json.contains(FEED_URL))

            val beforeReplay = requests.size
            syncService.syncSource(sourceId, FavoriteSyncMode.sync)
            val replayRequests = requests.drop(beforeReplay)
            assertTrue(replayRequests.isNotEmpty())
            assertTrue(replayRequests.all { it.startsWith("https://private.example/feeds/x.xml") })
            assertTrue(replayRequests.none { it.contains("api.x.com") })
        } finally {
            driver.close()
        }
    }

    @Test
    fun newUserPreviewIsReadOnlyAndCreateRequiresExplicitToken() = runBlocking {
        val fixture = RssFixture { feed(item("111"), item("222")) }
        try {
            val preview = fixture.switchService.previewNew(FEED_URL, TOKEN)
            val success = assertIs<XFavoritesRssPreviewNewResult.Success>(preview)
            assertEquals(2, success.newItems)
            assertEquals(2, success.feedEntries)
            assertNull(success.existingSourceId)
            assertTrue(success.requiresConfirmation)
            assertEquals(0, fixture.sources.getAll().size)
            assertEquals(0L, fixture.items.count())
            assertEquals(0L, fixture.articles.count())

            val denied = fixture.switchService.createFromPreview(
                success.confirmationToken, FEED_URL, TOKEN, confirmed = false,
            )
            assertEquals(
                XFavoritesRssErrorCode.confirmation_required,
                assertIs<XFavoritesRssCreateResult.Failure>(denied).code,
            )
            assertEquals(0, fixture.sources.getAll().size)

            val fresh = fixture.previewNew(FEED_URL, TOKEN)
            val changed = fixture.switchService.createFromPreview(
                fresh.confirmationToken, FEED_URL + "&different=1", TOKEN, confirmed = true,
            )
            assertEquals(
                XFavoritesRssErrorCode.subscription_changed,
                assertIs<XFavoritesRssCreateResult.Failure>(changed).code,
            )

            val createToken = fixture.previewNew(FEED_URL, TOKEN).confirmationToken
            val created = assertIs<XFavoritesRssCreateResult.Created>(
                fixture.switchService.createFromPreview(
                    createToken, FEED_URL, TOKEN, confirmed = true,
                ),
            )
            assertTrue(created.sourceId > 0)
            assertEquals(1, fixture.sources.getAll().size)
            val source = fixture.sources.getById(created.sourceId)!!
            assertEquals(ExternalFavoriteProvider.X.id, source.provider)
            assertTrue(source.account_id.startsWith("x-rss-local-"))
            assertEquals("RSS", source.account_name)
            assertEquals("rss", xFavoriteTransport(source.config_json))
            assertEquals(1L, xTransportGeneration(source.config_json))
            assertTrue(source.auth_json.contains(FEED_URL))
            assertTrue(source.auth_json.contains(TOKEN))
            assertEquals(0L, fixture.items.countBySource(created.sourceId))
            assertEquals(0L, fixture.articles.count())
            assertTrue(fixture.requestUrls.none { it.contains("api.x.com") })
        } finally {
            fixture.close()
        }
    }

    @Test
    fun newPreviewBindsTheSampleLimitAndRejectsMixedSamples() = runBlocking {
        var body = feed(item("111"), noLinkItem())
        val fixture = RssFixture { body }
        try {
            val mixed = fixture.switchService.previewNew(FEED_URL, TOKEN, limit = 2)
            assertEquals(
                XFavoritesRssErrorCode.unverified_entries,
                assertIs<XFavoritesRssPreviewNewResult.Failure>(mixed).code,
            )
            assertEquals(0, fixture.sources.getAll().size)

            body = feed(item("111"), item("222"), item("333"), item("444"))
            val wide = fixture.previewNew(limit = 4)
            val shrunk = fixture.switchService.createFromPreview(
                wide.confirmationToken, FEED_URL, TOKEN, confirmed = true, limit = 2,
            )
            assertEquals(
                XFavoritesRssErrorCode.sample_limit_changed,
                assertIs<XFavoritesRssCreateResult.Failure>(shrunk).code,
            )
            assertEquals(0, fixture.sources.getAll().size)

            val narrow = fixture.previewNew(limit = 2)
            val grew = fixture.switchService.createFromPreview(
                narrow.confirmationToken, FEED_URL, TOKEN, confirmed = true, limit = 4,
            )
            assertEquals(
                XFavoritesRssErrorCode.sample_limit_changed,
                assertIs<XFavoritesRssCreateResult.Failure>(grew).code,
            )
            val tooWide = fixture.switchService.createFromPreview(
                narrow.confirmationToken, FEED_URL, TOKEN, confirmed = true, limit = X_RSS_MAX_ENTRIES + 1,
            )
            assertEquals(
                XFavoritesRssErrorCode.invalid_limit,
                assertIs<XFavoritesRssCreateResult.Failure>(tooWide).code,
            )

            val successToken = fixture.previewNew(limit = 2).confirmationToken
            val created = assertIs<XFavoritesRssCreateResult.Created>(
                fixture.switchService.createFromPreview(
                    successToken, FEED_URL, TOKEN, confirmed = true, limit = 2,
                ),
            )
            assertEquals(1, fixture.sources.getAll().size)
            assertTrue(created.sourceId > 0)
        } finally {
            fixture.close()
        }
    }

    @Test
    fun inPlacePreviewAlsoBindsTheSampleLimit() = runBlocking {
        val fixture = RssFixture { feed(item("111"), item("222"), item("333"), item("444")) }
        try {
            val sourceId = fixture.saveSource()
            val preview = assertIs<XFavoritesRssPreviewResult.Success>(
                fixture.switchService.preview(sourceId, FEED_URL, TOKEN, limit = 4),
            )
            val shrunk = fixture.switchService.switchToRss(
                sourceId, FEED_URL, TOKEN, confirmed = true,
                previewToken = preview.confirmationToken, limit = 2,
            )
            assertEquals(
                XFavoritesRssErrorCode.sample_limit_changed,
                assertIs<XFavoritesRssSwitchResult.Failure>(shrunk).code,
            )
            assertEquals("", fixture.sources.getById(sourceId)!!.config_json)

            val successPreview = assertIs<XFavoritesRssPreviewResult.Success>(
                fixture.switchService.preview(sourceId, FEED_URL, TOKEN, limit = 4),
            )
            val created = assertIs<XFavoritesRssSwitchResult.Success>(
                fixture.switchService.switchToRss(
                    sourceId, FEED_URL, TOKEN, confirmed = true,
                    previewToken = successPreview.confirmationToken, limit = 4,
                ),
            )
            assertTrue(created.newItems > 0)
        } finally {
            fixture.close()
        }
    }

    @Test
    fun cancellationAtTheSaveBoundaryDoesNotCreateSourceOrItems() = runBlocking {
        val fixture = RssFixture { feed(item("111")) }
        try {
            var nowCalls = 0
            var cancelOnNow = false
            var createJob: Job? = null
            val service = XFavoritesRssSourceService(
                fixture.sources,
                fixture.items,
                fixture.reader,
                sourceLocks = fixture.sourceLocks,
                nowMs = {
                    nowCalls += 1
                    // createFromPreview calls nowMs for token lookup, then again while building the
                    // local account id immediately before ensureActive + save.
                    if (cancelOnNow && nowCalls >= 2) createJob?.cancel()
                    fixture.now
                },
            )
            val preview = assertIs<XFavoritesRssPreviewNewResult.Success>(
                service.previewNew(FEED_URL, TOKEN),
            )
            cancelOnNow = true
            nowCalls = 0
            createJob = launch(start = CoroutineStart.LAZY) {
                runCatching {
                    service.createFromPreview(
                        preview.confirmationToken, FEED_URL, TOKEN, confirmed = true,
                    )
                }
            }
            createJob!!.start()
            createJob!!.join()

            assertTrue(createJob!!.isCancelled)
            assertEquals(0, fixture.sources.getAll().size)
            assertEquals(0L, fixture.items.count())
            assertEquals(0L, fixture.articles.count())
        } finally {
            fixture.close()
        }
    }

    @Test
    fun newPreviewExpiryAndFeedErrorsDoNotCreateAnything() = runBlocking {
        val fixture = RssFixture { feed(item("111")) }
        try {
            val token = fixture.previewNew().confirmationToken
            fixture.now += X_RSS_PREVIEW_TTL_MS + 1
            val expired = fixture.switchService.createFromPreview(
                token, FEED_URL, TOKEN, confirmed = true,
            )
            assertEquals(
                XFavoritesRssErrorCode.preview_expired,
                assertIs<XFavoritesRssCreateResult.Failure>(expired).code,
            )
            assertEquals(0, fixture.sources.getAll().size)
        } finally {
            fixture.close()
        }

        val unauthorized = RssFixture(
            status = HttpStatusCode.Unauthorized,
            body = { """{"error":"unauthorized https://private.example/feed?token=secret"}""" },
        )
        try {
            val result = unauthorized.switchService.previewNew(FEED_URL, TOKEN)
            assertIs<XFavoritesRssPreviewNewResult.Failure>(result)
            assertEquals(0, unauthorized.sources.getAll().size)
            assertEquals(0L, unauthorized.items.count())
        } finally {
            unauthorized.close()
        }

        val malformed = RssFixture(body = { "<html>not a feed</html>" })
        try {
            val result = malformed.switchService.previewNew(FEED_URL, TOKEN)
            assertEquals(
                XFavoritesRssErrorCode.not_feed,
                assertIs<XFavoritesRssPreviewNewResult.Failure>(result).code,
            )
            assertEquals(0, malformed.sources.getAll().size)
        } finally {
            malformed.close()
        }
    }

    @Test
    fun newPreviewTokenIsSeparateFromMoveTokenAndCannotBeReplayed() = runBlocking {
        val fixture = RssFixture { feed(item("111")) }
        try {
            val existingId = fixture.saveSource()
            val movePreview = fixture.preview(existingId)
            val newPreview = fixture.switchService.previewNew(FEED_URL, TOKEN)
            val moveToken = assertIs<XFavoritesRssPreviewResult.Success>(movePreview).confirmationToken
            val newToken = assertIs<XFavoritesRssPreviewNewResult.Success>(newPreview).confirmationToken

            val wrongMove = fixture.switchService.switchToRss(
                existingId, FEED_URL, TOKEN, confirmed = true, previewToken = newToken,
            )
            assertEquals(
                XFavoritesRssErrorCode.preview_required,
                assertIs<XFavoritesRssSwitchResult.Failure>(wrongMove).code,
            )
            val wrongCreate = fixture.switchService.createFromPreview(
                moveToken, FEED_URL, TOKEN, confirmed = true,
            )
            assertEquals(
                XFavoritesRssErrorCode.preview_required,
                assertIs<XFavoritesRssCreateResult.Failure>(wrongCreate).code,
            )
            val created = assertIs<XFavoritesRssCreateResult.Created>(
                fixture.switchService.createFromPreview(
                    newToken, FEED_URL, TOKEN, confirmed = true,
                ),
            )
            val replay = fixture.switchService.createFromPreview(
                newToken, FEED_URL, TOKEN, confirmed = true,
            )
            assertEquals(
                XFavoritesRssErrorCode.preview_required,
                assertIs<XFavoritesRssCreateResult.Failure>(replay).code,
            )
            assertEquals(2, fixture.sources.getAll().size)
            assertTrue(created.sourceId > 0)
        } finally {
            fixture.close()
        }
    }

    @Test
    fun duplicateNewPreviewReturnsExistingAndDoesNotOverwrite() = runBlocking {
        val fixture = RssFixture { feed(item("111")) }
        try {
            val firstPreview = fixture.previewNew(FEED_URL)
            val first = assertIs<XFavoritesRssCreateResult.Created>(
                fixture.switchService.createFromPreview(
                    firstPreview.confirmationToken, FEED_URL, TOKEN, confirmed = true,
                ),
            )
            val before = fixture.sources.getById(first.sourceId)!!

            val duplicatePreview = fixture.previewNew(FEED_URL)
            assertEquals(
                first.sourceId,
                assertIs<XFavoritesRssPreviewNewResult.Success>(duplicatePreview).existingSourceId,
            )
            val duplicate = fixture.switchService.createFromPreview(
                duplicatePreview.confirmationToken, FEED_URL, TOKEN, confirmed = true,
            )
            assertEquals(first.sourceId, assertIs<XFavoritesRssCreateResult.Existing>(duplicate).sourceId)
            assertEquals(1, fixture.sources.getAll().size)
            val after = fixture.sources.getById(first.sourceId)!!
            assertEquals(before.auth_json, after.auth_json)
            assertEquals(before.config_json, after.config_json)
            assertEquals(before.enabled, after.enabled)
        } finally {
            fixture.close()
        }
    }

    @Test
    fun concurrentNewPreviewsCreateOnlyOneSource() = runBlocking {
        val fixture = RssFixture { feed(item("111")) }
        try {
            val first = fixture.previewNew(FEED_URL)
            val second = fixture.previewNew(FEED_URL)
            val results = listOf(first, second).map { preview ->
                async {
                    fixture.switchService.createFromPreview(
                        assertIs<XFavoritesRssPreviewNewResult.Success>(preview).confirmationToken,
                        FEED_URL,
                        TOKEN,
                        confirmed = true,
                    )
                }
            }.map { it.await() }
            assertEquals(1, results.count { it is XFavoritesRssCreateResult.Created })
            assertEquals(1, results.count { it is XFavoritesRssCreateResult.Existing })
            assertEquals(1, fixture.sources.getAll().size)
        } finally {
            fixture.close()
        }
    }

    @Test
    fun migratedBookmarkSameUrlIsDuplicateAndOldOfficialSourceIsIndependent() = runBlocking {
        val fixture = RssFixture { feed(item("111")) }
        try {
            val officialId = fixture.saveSource(
                authJson = """{"access_token":"old-oauth"}""",
                accountId = "2244994945",
            )
            val migratedId = fixture.saveSource(accountId = "another-account")
            val movePreview = fixture.preview(migratedId)
            assertIs<XFavoritesRssSwitchResult.Success>(
                fixture.switchService.switchToRss(
                    migratedId, FEED_URL, TOKEN, confirmed = true,
                    previewToken = movePreview.confirmationToken,
                ),
            )
            val migratedBefore = fixture.sources.getById(migratedId)!!

            val duplicatePreview = fixture.previewNew(FEED_URL)
            assertEquals(
                migratedId,
                assertIs<XFavoritesRssPreviewNewResult.Success>(duplicatePreview).existingSourceId,
            )
            val duplicate = fixture.switchService.createFromPreview(
                duplicatePreview.confirmationToken, FEED_URL, TOKEN, confirmed = true,
            )
            assertEquals(migratedId, assertIs<XFavoritesRssCreateResult.Existing>(duplicate).sourceId)
            val migratedAfter = fixture.sources.getById(migratedId)!!
            assertEquals(migratedBefore.auth_json, migratedAfter.auth_json)
            assertEquals(migratedBefore.config_json, migratedAfter.config_json)
            assertEquals(2, fixture.sources.getAll().size)

            val official = fixture.sources.getById(officialId)!!
            assertNull(xFavoriteTransport(official.config_json))
            assertEquals("""{"access_token":"old-oauth"}""", official.auth_json)
        } finally {
            fixture.close()
        }
    }

    @Test
    fun createdSourceSyncImportsFixedXIdsOnce() = runBlocking {
        val fixture = RssFixture { feed(item("111"), item("222")) }
        try {
            val preview = fixture.previewNew(FEED_URL)
            val created = assertIs<XFavoritesRssCreateResult.Created>(
                fixture.switchService.createFromPreview(
                    preview.confirmationToken, FEED_URL, TOKEN, confirmed = true,
                ),
            )
            fixture.sync(created.sourceId)
            fixture.sync(created.sourceId)
            assertEquals(
                setOf("111", "222"),
                fixture.items.getBySource(created.sourceId).map { it.external_id }.toSet(),
            )
            assertEquals(2L, fixture.items.countBySource(created.sourceId))
            assertEquals(2L, fixture.articles.count())
            assertTrue(fixture.items.getBySource(created.sourceId).all { it.article_id != null })
        } finally {
            fixture.close()
        }
    }

    /** Saves an X source already switched to the private RSS transport, exactly like the manual entry. */
    private fun rssSource(fixture: RssFixture): Long = fixture.saveSource(
        authJson = xFavoritesRssAuthJson(OAUTH_JSON, FEED_URL, TOKEN),
        configJson = xFavoritesRssConfigJson("", 1L),
    )

    @Test
    fun manualSyncFollowsEveryDeclaredPageUntilTheFeedDeclaresItsEnd() = runBlocking {
        val fixture = RssFixture { "" }
        try {
            // Nine declared documents: the run has to cross two batch boundaries and lose nothing.
            val pages = (1..9).map { index ->
                val url = if (index == 1) FEED_URL else pageUrl(index)
                url to pagedFeed(
                    listOf((100 + index).toString(), (200 + index).toString()),
                    next = if (index < 9) pageUrl(index + 1) else null,
                )
            }
            pages.forEach { (url, body) -> fixture.pageBodies[url] = body }
            val sourceId = rssSource(fixture)

            fixture.sync(sourceId)

            assertEquals(pages.map { it.first }, fixture.requestUrls, "each declared document is read once, in order")
            assertEquals(
                (1..9).flatMap { listOf((100 + it).toString(), (200 + it).toString()) }.sorted(),
                fixture.items.getBySource(sourceId).map { it.external_id }.sorted(),
                "every declared page is stored, including pages after the first batch boundary",
            )
        } finally {
            fixture.close()
        }
    }

    @Test
    fun aCycleDeclaredAcrossBatchesStillEndsTheChain() = runBlocking {
        val fixture = RssFixture { "" }
        try {
            // The cycle closes on the fifth document, i.e. after the first batch already ended.
            (1..5).forEach { index ->
                val url = if (index == 1) FEED_URL else pageUrl(index)
                fixture.pageBodies[url] = pagedFeed(listOf((300 + index).toString()), next = if (index < 5) pageUrl(index + 1) else pageUrl(2))
            }
            val sourceId = rssSource(fixture)

            fixture.sync(sourceId)

            // Five documents are read once each; the relation back to page 2 closes the cycle there.
            assertEquals((1..5).map { if (it == 1) FEED_URL else pageUrl(it) }, fixture.requestUrls)
            assertEquals(5, fixture.items.getBySource(sourceId).size, "every document before the cycle is stored")
        } finally {
            fixture.close()
        }
    }

    @Test
    fun aLaterBatchThatIsRateLimitedKeepsThePagesAlreadyStored() = runBlocking {
        val fixture = RssFixture { "" }
        try {
            (1..6).forEach { index ->
                val url = if (index == 1) FEED_URL else pageUrl(index)
                fixture.pageBodies[url] = pagedFeed(listOf((400 + index).toString()), next = if (index < 6) pageUrl(index + 1) else null)
            }
            // Document 6 sits in the second batch, after four documents of the first batch.
            fixture.pageStatuses[pageUrl(6)] = HttpStatusCode.TooManyRequests
            val sourceId = rssSource(fixture)

            assertFailsWith<FavoriteRateLimitException> { fixture.sync(sourceId) }

            assertTrue(fixture.requestUrls.size <= 6, "the limited document is never retried inside the run")
            assertEquals(5, fixture.items.getBySource(sourceId).size, "the pages read before the limit stay stored")
        } finally {
            fixture.close()
        }
    }

    @Test
    fun cancellingBetweenBatchesKeepsStoredPagesAndTheNextRunContinues() = runBlocking {
        val fixture = RssFixture { "" }
        try {
            (1..7).forEach { index ->
                val url = if (index == 1) FEED_URL else pageUrl(index)
                fixture.pageBodies[url] = pagedFeed(listOf((600 + index).toString()), next = if (index < 7) pageUrl(index + 1) else null)
            }
            val sourceId = rssSource(fixture)

            val fourthPage = CompletableDeferred<Unit>()
            val releaseFourth = CompletableDeferred<Unit>()
            fixture.beforeRespond = { url ->
                if (fixture.requestUrls.size == 4 && !fourthPage.isCompleted) {
                    fourthPage.complete(Unit)
                    releaseFourth.await()
                }
            }
            val job = async { fixture.sync(sourceId) }
            assertNotNull(withTimeoutOrNull(5_000) { fourthPage.await() },
                "the fourth page must be requested before the test cancels")
            job.cancelAndJoin()
            releaseFourth.complete(Unit)

            assertTrue(job.isCancelled, "cancelling between batches must really cancel the running sync")
            assertTrue(fixture.items.getBySource(sourceId).size >= 3, "completed pages stay stored after cancellation")

            val alreadyStored = fixture.items.getBySource(sourceId).size
            fixture.pageBodies[FEED_URL] = pagedFeed(listOf("599"), next = pageUrl(2))
            fixture.sync(sourceId)

            assertTrue(fixture.items.getBySource(sourceId).size >= alreadyStored + 3, "a later run keeps following the chain")
        } finally {
            fixture.close()
        }
    }

    @Test
    fun aUserItemBudgetIsAHardLimitRememberedByASecretFreeCheckpoint() = runBlocking {
        val fixture = RssFixture { "" }
        try {
            (1..3).forEach { index ->
                val url = if (index == 1) FEED_URL else pageUrl(index)
                fixture.pageBodies[url] = pagedFeed(
                    listOf((700 + index * 2).toString(), (701 + index * 2).toString()),
                    next = if (index < 3) pageUrl(index + 1) else null,
                )
            }
            val sourceId = fixture.saveSource(
                authJson = xFavoritesRssAuthJson(OAUTH_JSON, FEED_URL, TOKEN),
                configJson = xFavoritesRssConfigJson("""{"max_items_per_sync":3}""", 1L),
            )

            fixture.sync(sourceId)

            assertEquals(3, fixture.items.getBySource(sourceId).size, "the user's per-run item limit is a hard limit")
            val config = fixture.sources.getById(sourceId)!!.config_json
            assertTrue(config.contains("rss_walk"), "the pending document is remembered")
            assertFalse(config.contains(TOKEN), "the private token never reaches the configuration")
            assertFalse(config.contains("private.example"), "the private address never reaches the configuration")

            fixture.sync(sourceId)

            assertEquals(6, fixture.items.getBySource(sourceId).size, "the next run completes without duplicates")
        } finally {
            fixture.close()
        }
    }

    @Test
    fun aDeclaredQueryReplacesTheSubscriptionQueryOnTheWire() = runBlocking {
        val fixture = RssFixture { "" }
        try {
            // The entry address carries a synthetic credential in its query; the feed declares "?page=2".
            fixture.pageBodies[FEED_URL] = pagedFeed(listOf("801"), next = "?page=2")
            fixture.pageBodies["https://private.example/feeds/x.xml?page=2"] = pagedFeed(listOf("802"), next = null)
            val sourceId = rssSource(fixture)

            fixture.sync(sourceId)

            assertEquals(
                listOf(FEED_URL, "https://private.example/feeds/x.xml?page=2"),
                fixture.requestUrls,
                "the declared query replaces the subscription query instead of appending to it",
            )
            assertFalse(
                fixture.requestUrls.any { it.contains(TOKEN) },
                "the credential never leaks into a declared page address",
            )
            assertEquals(2, fixture.items.getBySource(sourceId).size)
        } finally {
            fixture.close()
        }
    }

    @Test
    fun aFeedWithoutADeclaredNextDocumentIsReadOnlyOnce() = runBlocking {
        val fixture = RssFixture { pagedFeed(listOf("201", "202"), next = null) }
        try {
            val sourceId = rssSource(fixture)

            fixture.sync(sourceId)

            assertEquals(listOf(FEED_URL), fixture.requestUrls, "no page address is ever guessed")
            assertEquals(2, fixture.items.getBySource(sourceId).size)
        } finally {
            fixture.close()
        }
    }

    @Test
    fun aDeclaredCycleEndsTheChainInsteadOfRepeatingTheSameDocuments() = runBlocking {
        val fixture = RssFixture { "" }
        try {
            fixture.pageBodies[FEED_URL] = pagedFeed(listOf("301"), next = pageUrl(2))
            fixture.pageBodies[pageUrl(2)] = pagedFeed(listOf("302"), next = FEED_URL)
            val sourceId = rssSource(fixture)

            fixture.sync(sourceId)

            // The entry is visited from the start, so the relation back to it ends the walk unread.
            assertEquals(listOf(FEED_URL, pageUrl(2)), fixture.requestUrls)
            assertEquals(
                listOf("301", "302").sorted(),
                fixture.items.getBySource(sourceId).map { it.external_id }.sorted(),
            )
        } finally {
            fixture.close()
        }
    }

    @Test
    fun aFollowUpDocumentThatIsRateLimitedStopsTheRun() = runBlocking {
        val fixture = RssFixture { "" }
        try {
            fixture.pageBodies[FEED_URL] = pagedFeed(listOf("401"), next = pageUrl(2))
            fixture.pageStatuses[pageUrl(2)] = HttpStatusCode.TooManyRequests
            val sourceId = rssSource(fixture)

            assertFailsWith<FavoriteRateLimitException> { fixture.sync(sourceId) }

            assertTrue(fixture.requestUrls.size <= 2, "the limited document is not retried inside the run")
            assertEquals(1, fixture.items.getBySource(sourceId).size, "already stored content is kept")
        } finally {
            fixture.close()
        }
    }

    @Test
    fun rssPageAccessFailureKeepsProgressAndDoesNotBlockTheSubscriptionAsUnconnected() = runBlocking {
        val fixture = RssFixture { "" }
        try {
            val next = pageUrl(2)
            fixture.pageBodies[FEED_URL] = pagedFeed(listOf("411"), next = next)
            fixture.pageStatuses[next] = HttpStatusCode.Forbidden
            val sourceId = rssSource(fixture)
            fixture.sources.markSyncSucceeded(sourceId, itemsSeen = 4448, pagesSeen = 23)

            val error = assertFailsWith<XFavoritesRssAccessException> { fixture.sync(sourceId) }
            assertFalse(error.entryDocument)
            val failed = fixture.sources.getById(sourceId)!!
            assertEquals("failed", failed.status)
            assertEquals("rss_page_access_denied", failed.last_error_code)
            assertEquals(1L, fixture.items.countBySource(sourceId))
            assertFalse(failed.last_error.contains(FEED_URL))
            assertFalse(failed.last_error.contains(next))
            assertFalse(failed.config_json.contains(next))

            // A stored failure from before entry and page errors were distinguished is retryable.
            fixture.sources.markSyncFailed(sourceId, "auth_failed", "旧的 RSS 访问错误", "auth_required")
            assertEquals("failed", fixture.sources.getById(sourceId)!!.effectiveFavoriteSyncStatus())
            fixture.pageStatuses.remove(next)
            fixture.pageBodies[next] = pagedFeed(listOf("412"), next = null)
            fixture.sync(sourceId)
            assertEquals("idle", fixture.sources.getById(sourceId)!!.status)
            assertEquals(2L, fixture.items.countBySource(sourceId))
        } finally {
            fixture.close()
        }
    }

    @Test
    fun deniedRssEntryNeedsItsOwnCredentialsEvenAfterLocalWorkOrRestore() = runBlocking {
        val fixture = RssFixture(status = HttpStatusCode.Unauthorized) { "" }
        try {
            val sourceId = rssSource(fixture)
            val error = assertFailsWith<XFavoritesRssAccessException> { fixture.sync(sourceId) }
            assertTrue(error.entryDocument)
            val failed = fixture.sources.getById(sourceId)!!
            assertEquals("auth_required", failed.status)
            assertEquals("rss_auth_failed", failed.last_error_code)
            assertFalse(failed.last_error.contains(FEED_URL))

            fixture.syncService.syncSource(sourceId, FavoriteSyncMode.retry_failed)
            fixture.sources.markAuthCheckRequiredAfterRestore()
            assertEquals(failed, fixture.sources.getById(sourceId))
            assertEquals(listOf(FEED_URL), fixture.requestUrls)

            fixture.sources.markSyncFailed(sourceId, "auth_failed", "旧的 RSS 访问错误", "auth_required")
            assertEquals("auth_required", fixture.sources.getById(sourceId)!!.effectiveFavoriteSyncStatus())
        } finally {
            fixture.close()
        }
    }

    @Test
    fun anAutomaticRunKeepsTheSmallBudgetInsteadOfWalkingTheWholeChain() = runBlocking {
        val fixture = RssFixture { "" }
        try {
            (1..8).forEach { index ->
                fixture.pageBodies[if (index == 1) FEED_URL else pageUrl(index)] =
                    pagedFeed(listOf((500 + index).toString()), next = if (index < 8) pageUrl(index + 1) else null)
            }
            val sourceId = rssSource(fixture)

            fixture.sync(sourceId, automatic = true)

            assertEquals(
                REMOTE_FEED_AUTOMATIC_PAGE_BUDGET,
                fixture.requestUrls.size,
                "a background run stops at the documented request budget: " + fixture.requestUrls,
            )
        } finally {
            fixture.close()
        }
    }

    @OptIn(InternalAPI::class)
    private class NeverReadByteChannel : ByteReadChannel {
        var readAttempted = false
        override val closedCause: Throwable? = null
        override val isClosedForRead: Boolean = false
        override val readBuffer: Source
            get() {
                readAttempted = true
                error("private response body must not be read")
            }

        override suspend fun awaitContent(min: Int): Boolean {
            readAttempted = true
            error("private response body must not be read")
        }

        override fun cancel(cause: Throwable?) = Unit
    }

    private class RssFixture(
        private val status: HttpStatusCode = HttpStatusCode.OK,
        private val extraHeaders: Map<String, String> = emptyMap(),
        private val contentChannel: ByteReadChannel? = null,
        private val body: () -> String,
    ) {
        val requestUrls = mutableListOf<String>()
        val authorizations = mutableListOf<String?>()
        /** Test-only gate: lets a test cancel deterministically around a specific request. */
        var beforeRespond: suspend (String) -> Unit = {}

        /** Per-address documents and statuses, for a subscription that declares its own pages. */
        val pageBodies = mutableMapOf<String, String>()
        val pageStatuses = mutableMapOf<String, HttpStatusCode>()
        var now = 1_700_000_000_000L
        val http = HttpClient(MockEngine { request ->
            requestUrls += request.url.toString()
            authorizations += request.headers[HttpHeaders.Authorization]
            val responseHeaders = Headers.build {
                append(HttpHeaders.ContentType, "application/rss+xml")
                extraHeaders.forEach { (name, value) -> append(name, value) }
            }
            val url = request.url.toString()
            beforeRespond(url)
            val status = pageStatuses[url] ?: status
            if (contentChannel != null) respond(contentChannel, status, responseHeaders)
            else respond(pageBodies[url] ?: body(), status, responseHeaders)
        }) {
            followRedirects = false
        }
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).also {
            it.execute(null, "PRAGMA foreign_keys=ON", 0)
            DailySatoriDatabase.Schema.create(it)
        }
        val db = DailySatoriDatabase(driver)
        val sources = ExternalFavoriteSourceRepository(db)
        val items = ExternalFavoriteItemRepository(db)
        val articles = ArticleRepository(db)
        val reader = XFavoritesRssReader(RemoteNewsService(http))
        val sourceLocks = FavoriteSourceLocks()
        val switchService = XFavoritesRssSourceService(
            sources, items, reader,
            sourceLocks = sourceLocks,
            nowMs = { now },
        )
        val syncService = FavoriteSyncService(
            sourceRepo = sources,
            itemRepo = items,
            registry = FavoriteConnectorRegistry(listOf(
                XBookmarksConnector(
                    client = http,
                    sourceRepository = sources,
                    rssReader = reader,
                    sourceLocks = sourceLocks,
                ),
            )),
            importer = ExternalFavoriteImporter(items, articles),
            sourceLocks = sourceLocks,
        )

        /** Uses the same repository primitive as XFavoritesRssSourceService's commit, while the caller holds the gate. */
        fun commitRss(sourceId: Long) {
            val latest = sources.getById(sourceId) ?: error("source disappeared")
            sources.switchToRssTransport(
                id = sourceId,
                authJson = xFavoritesRssAuthJson(latest.auth_json, FEED_URL, TOKEN),
                configJson = xFavoritesRssConfigJson(
                    latest.config_json,
                    xTransportGeneration(latest.config_json) + 1,
                ),
            )
        }

        fun saveSource(
            authJson: String = OAUTH_JSON,
            configJson: String = "",
            accountId: String = "acct-1",
        ): Long = sources.save(
            provider = ExternalFavoriteProvider.X.id,
            displayName = "X Favorites",
            accountId = accountId,
            accountName = "@daily",
            authJson = authJson,
            enabled = true,
            configJson = configJson,
        )

        suspend fun preview(sourceId: Long): XFavoritesRssPreviewResult.Success {
            val result = switchService.preview(sourceId, FEED_URL, TOKEN)
            return assertIs<XFavoritesRssPreviewResult.Success>(result, "preview failed: $result")
        }

        suspend fun previewNew(
            url: String = FEED_URL,
            token: String = TOKEN,
            limit: Int = X_RSS_MAX_ENTRIES,
        ): XFavoritesRssPreviewNewResult.Success {
            val result = switchService.previewNew(url, token, limit)
            return assertIs<XFavoritesRssPreviewNewResult.Success>(result, "new preview failed: $result")
        }

        suspend fun sync(sourceId: Long, automatic: Boolean = false) {
            syncService.syncSource(
                sourceId = sourceId,
                mode = FavoriteSyncMode.sync,
                automatic = automatic,
                deferOrganization = true,
            )
        }

        fun close() {
            driver.close()
        }
    }

    private companion object {
        const val FEED_URL = "https://private.example/feeds/x.xml?token=secret-token"
        const val TOKEN = "private-token"
        const val OAUTH_JSON = """{"access_token":"old-oauth"}"""

        fun feed(vararg items: String): String =
            """<?xml version="1.0" encoding="UTF-8"?><rss version="2.0"><channel><title>X Favorites</title>""" +
                items.joinToString(separator = "") +
                """</channel></rss>"""

        /** RFC 5005 paged document: the head declares the next (older) document, never a page number. */
        fun pagedFeed(statusIds: List<String>, next: String?): String {
            val head = next?.let { "<atom:link rel=\"next\" href=\"" + it + "\"/>" }.orEmpty()
            return """<?xml version="1.0" encoding="UTF-8"?><rss version="2.0" xmlns:atom="http://www.w3.org/2005/Atom">""" +
                "<channel><title>X Favorites</title>" + head +
                statusIds.joinToString(separator = "") { item(it) } +
                "</channel></rss>"
        }

        fun pageUrl(index: Int): String = FEED_URL + "&page=" + index

        fun item(
            statusId: String,
            description: String = "Body $statusId",
            guid: String = "guid-$statusId",
        ): String =
            """<item><title>Tweet $statusId</title><link>https://x.com/daily/status/$statusId</link><guid>$guid</guid><description><![CDATA[$description]]></description><pubDate>Tue, 12 Nov 2026 08:00:00 GMT</pubDate></item>"""

        fun unverifiedItem(): String =
            """<item><title>Not a post</title><link>https://example.com/article</link><guid>guid-other</guid><description>Other account activity</description></item>"""

        fun noLinkItem(): String =
            """<item><title>No link</title><guid>guid-no-link</guid><description>No usable link</description></item>"""

        fun draft(statusId: String, text: String): ExternalFavoriteItemDraft = ExternalFavoriteItemDraft(
            provider = ExternalFavoriteProvider.X.id,
            externalId = statusId,
            canonicalUrl = "https://x.com/daily/status/$statusId",
            title = "Title $statusId",
            text = text,
            authorName = "daily",
            sourceCreatedAt = 1_700_000_000_000,
            favoritedAt = 1_700_000_100_000,
            normalizedJson = """{"canonical_tweet_url":"https://x.com/daily/status/$statusId"}""",
            contentHash = "content-$statusId-1",
            aiInputHash = "ai-$statusId-1",
        )
    }
}
