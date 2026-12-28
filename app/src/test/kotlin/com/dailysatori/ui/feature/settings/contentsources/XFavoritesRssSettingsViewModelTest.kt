package com.dailysatori.ui.feature.settings.contentsources

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import com.dailysatori.data.repository.ExternalFavoriteItemRepository
import com.dailysatori.data.repository.ExternalFavoriteSourceRepository
import com.dailysatori.service.externalfavorites.ExternalFavoriteProvider
import com.dailysatori.service.externalfavorites.XFavoritesRssReader
import com.dailysatori.service.externalfavorites.XFavoritesRssSourceService
import com.dailysatori.service.externalfavorites.usesXRssTransport
import com.dailysatori.service.externalfavorites.xFavoritesRssSubscription
import com.dailysatori.service.remotenews.RemoteNewsService
import com.dailysatori.shared.db.DailySatoriDatabase
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class XFavoritesRssSettingsViewModelTest {
    private val secretUrl = "https://rss.example.test/private/x-bookmarks?token=super-secret-999"

    private fun runVmTest(block: suspend () -> Unit) = runBlocking {
        Dispatchers.setMain(Dispatchers.Unconfined)
        try {
            block()
        } finally {
            Dispatchers.resetMain()
        }
    }

    private suspend fun XFavoritesRssSettingsViewModel.awaitSettled() {
        withTimeout(5_000L) {
            state.first { !it.isTesting && !it.isSwitching }
        }
    }

    private fun newDb(): Pair<JdbcSqliteDriver, DailySatoriDatabase> {
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        DailySatoriDatabase.Schema.create(driver)
        return driver to DailySatoriDatabase(driver)
    }

    private fun seedXSource(sources: ExternalFavoriteSourceRepository): Long =
        sources.save(
            provider = ExternalFavoriteProvider.X.id,
            displayName = "X 收藏",
            accountId = "x-user-42",
            accountName = "@tester",
            authJson = """{"access_token":"old-oauth-token","refresh_token":"old-refresh"}""",
            configJson = """{"history_complete":true,"x_latest_cursor":"cur-1"}""",
        )

    private fun sampleRss(vararg items: Pair<String, String>): String = buildString {
        append("""<?xml version="1.0" encoding="UTF-8"?><rss version="2.0"><channel><title>X</title>""")
        items.forEachIndexed { idx, (title, link) ->
            append("<item><guid>g-$idx</guid><title>$title</title><link>$link</link><description>body-$idx</description></item>")
        }
        append("</channel></rss>")
    }

    private fun newService(
        sources: ExternalFavoriteSourceRepository,
        items: ExternalFavoriteItemRepository,
        nowMs: () -> Long,
        onAuthorization: (String?) -> Unit = {},
        responder: suspend (String) -> Pair<HttpStatusCode, String>,
    ): XFavoritesRssSourceService {
        val client = HttpClient(MockEngine { request ->
            onAuthorization(request.headers[HttpHeaders.Authorization])
            val (status, body) = responder(request.url.toString())
            respond(
                content = body,
                status = status,
                headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Xml.toString()),
            )
        }) {
            followRedirects = false
        }
        return XFavoritesRssSourceService(
            sources = sources,
            items = items,
            reader = XFavoritesRssReader(RemoteNewsService(client)),
            nowMs = nowMs,
        )
    }

    @Test
    fun previewIsReadOnlyAndSwitchUpdatesSameSourceWithoutLeakingUrl() = runVmTest {
        val (driver, db) = newDb()
        driver.use {
            val sources = ExternalFavoriteSourceRepository(db)
            val items = ExternalFavoriteItemRepository(db)
            val sourceId = seedXSource(sources)
            var now = 1_000_000L
            val scheduled = mutableListOf<Long>()
            val service = newService(sources, items, { now }) {
                HttpStatusCode.OK to sampleRss(
                    "Post 1" to "https://x.com/alice/status/1001",
                    "Post 2" to "https://x.com/bob/status/1002",
                )
            }
            val vm = XFavoritesRssSettingsViewModel(
                sourceId = sourceId,
                sourceRepo = sources,
                rssService = service,
                ioDispatcher = Dispatchers.Unconfined,
                nowMs = { now },
                onSchedulePeriodicSync = { scheduled += it.id },
            )

            // Initial input is blank and never leaks stored credentials
            assertEquals("", vm.state.value.urlInput)
            assertFalse(vm.state.value.canConfirmSwitch)

            vm.updateUrl(secretUrl)
            vm.runPrimaryAction()
            vm.awaitSettled()

            // Preview succeeded, still read-only in DB
            val afterPreview = vm.state.value
            assertTrue(afterPreview.canConfirmSwitch, "Unexpected state: $afterPreview")
            assertEquals(2, afterPreview.previewSummary?.newItems)
            assertEquals("current_window", afterPreview.previewSummary?.scope)
            assertNull(afterPreview.errorMessage)
            assertFalse(sources.getById(sourceId)!!.usesXRssTransport())
            assertFalse(afterPreview.toString().contains("super-secret-999"))
            assertTrue(scheduled.isEmpty())
            assertEquals("确认为收藏并切换", xRssPrimaryActionLabel(afterPreview))

            // Confirm switch
            vm.runPrimaryAction()
            vm.awaitSettled()

            val afterSwitch = vm.state.value
            assertEquals(listOf(sourceId), scheduled)
            // A transport change keeps the user on this account page instead of navigating away.
            assertNull(afterSwitch.pendingCompletion, "Unexpected switch state: $afterSwitch")
            assertEquals(sourceId, afterSwitch.sourceId)
            assertEquals(1, sources.getAll().size)
            val updated = sources.getById(sourceId)!!
            assertTrue(updated.usesXRssTransport())
            assertEquals(secretUrl, xFavoritesRssSubscription(updated.auth_json)?.url)
            assertEquals(secretUrl, afterSwitch.urlInput)
            assertFalse(afterSwitch.canConfirmSwitch)
            assertEquals("已切换为私有 RSS，可直接同步收藏", afterSwitch.statusMessage)
            assertFalse(afterSwitch.statusMessage!!.contains("super-secret-999"))
            assertFalse(afterSwitch.statusMessage!!.contains("rss.example.test"))
            assertFalse(afterSwitch.isBackBlocked)
        }
    }

    @Test
    fun editingUrlInvalidatesPreviewAndPreventsSwitch() = runVmTest {
        val (driver, db) = newDb()
        driver.use {
            val sources = ExternalFavoriteSourceRepository(db)
            val items = ExternalFavoriteItemRepository(db)
            val sourceId = seedXSource(sources)
            var now = 1_000_000L
            val service = newService(sources, items, { now }) {
                HttpStatusCode.OK to sampleRss("Post 1" to "https://x.com/alice/status/1001")
            }
            val vm = XFavoritesRssSettingsViewModel(
                sourceId = sourceId,
                sourceRepo = sources,
                rssService = service,
                ioDispatcher = Dispatchers.Unconfined,
                nowMs = { now },
            )

            vm.updateUrl(secretUrl)
            vm.runPrimaryAction()
            vm.awaitSettled()
            assertTrue(vm.state.value.canConfirmSwitch)

            // Edit any character -> preview immediately invalidated
            vm.updateUrl("$secretUrl&v=2")
            assertFalse(vm.state.value.canConfirmSwitch)
            assertNull(vm.state.value.previewSummary)

            // Calling confirmSwitch directly cannot save
            vm.confirmSwitch()
            vm.awaitSettled()
            assertFalse(sources.getById(sourceId)!!.usesXRssTransport())
            assertNull(vm.state.value.pendingCompletion)
        }
    }

    @Test
    fun expiredPreviewCannotBeSavedAndRequiresRetest() = runVmTest {
        val (driver, db) = newDb()
        driver.use {
            val sources = ExternalFavoriteSourceRepository(db)
            val items = ExternalFavoriteItemRepository(db)
            val sourceId = seedXSource(sources)
            var now = 1_000_000L
            var requests = 0
            val service = newService(sources, items, { now }) {
                requests += 1
                HttpStatusCode.OK to sampleRss("Post 1" to "https://x.com/alice/status/1001")
            }
            val vm = XFavoritesRssSettingsViewModel(
                sourceId = sourceId,
                sourceRepo = sources,
                rssService = service,
                ioDispatcher = Dispatchers.Unconfined,
                nowMs = { now },
            )

            vm.updateUrl(secretUrl)
            vm.runPrimaryAction()
            vm.awaitSettled()
            assertTrue(vm.state.value.canConfirmSwitch)
            assertEquals(1, requests)

            // Advance clock past 10-minute TTL
            now += 11 * 60 * 1000L

            // Attempting to confirm switch is blocked before calling switchToRss
            vm.confirmSwitch()
            vm.awaitSettled()

            assertEquals(1, requests)
            assertFalse(vm.state.value.canConfirmSwitch)
            assertNull(vm.state.value.previewSummary)
            assertNotNull(vm.state.value.errorMessage)
            assertTrue(vm.state.value.errorMessage!!.contains("过期"))
            assertFalse(sources.getById(sourceId)!!.usesXRssTransport())
        }
    }

    @Test
    fun staleInFlightPreviewResponseIsDiscardedAfterEdit() = runVmTest {
        val (driver, db) = newDb()
        driver.use {
            val sources = ExternalFavoriteSourceRepository(db)
            val items = ExternalFavoriteItemRepository(db)
            val sourceId = seedXSource(sources)
            val started = CompletableDeferred<Unit>()
            val gate = CompletableDeferred<Unit>()
            val service = newService(sources, items, { 1_000_000L }) {
                started.complete(Unit)
                gate.await()
                HttpStatusCode.OK to sampleRss("Post 1" to "https://x.com/alice/status/1001")
            }
            val vm = XFavoritesRssSettingsViewModel(
                sourceId = sourceId,
                sourceRepo = sources,
                rssService = service,
                ioDispatcher = Dispatchers.IO,
                nowMs = { 1_000_000L },
            )

            vm.updateUrl(secretUrl)
            vm.testPreview()
            withTimeout(5_000L) { started.await() }

            // User edits URL while preview is in flight
            vm.updateUrl("https://rss.example.test/private/changed")
            gate.complete(Unit)
            vm.awaitSettled()

            // Stale response must NOT activate switch
            assertFalse(vm.state.value.canConfirmSwitch)
            assertNull(vm.state.value.previewSummary)
            assertFalse(vm.state.value.isTesting)
        }
    }

    @Test
    fun unverifiedEntriesBlockSwitchWithActionableError() = runVmTest {
        val (driver, db) = newDb()
        driver.use {
            val sources = ExternalFavoriteSourceRepository(db)
            val items = ExternalFavoriteItemRepository(db)
            val sourceId = seedXSource(sources)
            val service = newService(sources, items, { 1_000_000L }) {
                HttpStatusCode.OK to sampleRss(
                    "Post 1" to "https://x.com/alice/status/1001",
                    "Not X" to "https://example.com/blog/post",
                )
            }
            val vm = XFavoritesRssSettingsViewModel(
                sourceId = sourceId,
                sourceRepo = sources,
                rssService = service,
                ioDispatcher = Dispatchers.Unconfined,
                nowMs = { 1_000_000L },
            )

            vm.updateUrl(secretUrl)
            vm.runPrimaryAction()
            vm.awaitSettled()

            assertFalse(vm.state.value.canConfirmSwitch)
            assertNull(vm.state.value.previewSummary)
            assertNotNull(vm.state.value.errorMessage)
            assertFalse(vm.state.value.errorMessage!!.contains("super-secret-999"))
            assertFalse(sources.getById(sourceId)!!.usesXRssTransport())
        }
    }

    @Test
    fun leavingScreenClearsInMemoryPreviewToken() = runVmTest {
        val (driver, db) = newDb()
        driver.use {
            val sources = ExternalFavoriteSourceRepository(db)
            val items = ExternalFavoriteItemRepository(db)
            val sourceId = seedXSource(sources)
            val service = newService(sources, items, { 1_000_000L }) {
                HttpStatusCode.OK to sampleRss("Post 1" to "https://x.com/alice/status/1001")
            }
            val vm = XFavoritesRssSettingsViewModel(
                sourceId = sourceId,
                sourceRepo = sources,
                rssService = service,
                ioDispatcher = Dispatchers.Unconfined,
                nowMs = { 1_000_000L },
            )

            vm.updateUrl(secretUrl)
            vm.runPrimaryAction()
            vm.awaitSettled()
            assertTrue(vm.state.value.canConfirmSwitch)

            vm.clearSession()
            assertFalse(vm.state.value.canConfirmSwitch)
            assertNull(vm.state.value.previewSummary)

            vm.confirmSwitch()
            vm.awaitSettled()
            assertFalse(sources.getById(sourceId)!!.usesXRssTransport())
        }
    }

    @Test
    fun switchFailureClearsPreviewRequiresRetestAndNeverAutoSaves() = runVmTest {
        val (driver, db) = newDb()
        driver.use {
            val sources = ExternalFavoriteSourceRepository(db)
            val items = ExternalFavoriteItemRepository(db)
            val sourceId = seedXSource(sources)
            var callCount = 0
            val service = newService(sources, items, { 1_000_000L }) {
                callCount += 1
                if (callCount == 1) {
                    HttpStatusCode.OK to sampleRss("Post 1" to "https://x.com/alice/status/1001")
                } else {
                    // Feed changed between preview and switch
                    HttpStatusCode.OK to sampleRss("Post 2" to "https://x.com/bob/status/2002")
                }
            }
            val vm = XFavoritesRssSettingsViewModel(
                sourceId = sourceId,
                sourceRepo = sources,
                rssService = service,
                ioDispatcher = Dispatchers.Unconfined,
                nowMs = { 1_000_000L },
            )

            vm.updateUrl(secretUrl)
            vm.runPrimaryAction()
            vm.awaitSettled()
            assertTrue(vm.state.value.canConfirmSwitch)

            vm.runPrimaryAction()
            vm.awaitSettled()

            assertNull(vm.state.value.pendingCompletion)
            assertFalse(vm.state.value.canConfirmSwitch)
            assertNull(vm.state.value.previewSummary)
            assertNotNull(vm.state.value.errorMessage)
            assertFalse(sources.getById(sourceId)!!.usesXRssTransport())
        }
    }

    @Test
    fun reopeningShowsOnlyThisAccountsSavedAddressAndReloadKeepsEdits() = runVmTest {
        val (driver, db) = newDb()
        driver.use {
            val sources = ExternalFavoriteSourceRepository(db)
            val items = ExternalFavoriteItemRepository(db)
            val sourceId = seedXSource(sources)
            val otherId = sources.save(
                provider = "x", accountId = "other", accountName = "@other", displayName = "另一账号",
                authJson = """{"rss_url":"https://other.example.test/feed"}""",
                configJson = """{"transport":"rss"}""",
            )
            sources.switchToRssTransport(
                id = sourceId,
                authJson = """{"rss_url":"$secretUrl","rss_token":"tok-123"}""",
                configJson = """{"transport":"rss","x_rss_scope":"current_window","x_transport_generation":1}""",
            )
            val service = newService(sources, items, { 1_000_000L }) {
                HttpStatusCode.OK to sampleRss("Post 1" to "https://x.com/alice/status/1001")
            }
            val vm = XFavoritesRssSettingsViewModel(
                sourceId = sourceId,
                sourceRepo = sources,
                rssService = service,
                ioDispatcher = Dispatchers.Unconfined,
                nowMs = { 1_000_000L },
            )

            val state = vm.state.value
            assertTrue(state.isAlreadyRss)
            assertEquals(secretUrl, state.urlInput)
            assertFalse(state.toString().contains("super-secret-999"))
            assertFalse(state.toString().contains("tok-123"))
            assertFalse(state.toString().contains("rss.example.test"))

            vm.updateUrl("")
            vm.loadSource()
            assertEquals("", vm.state.value.urlInput)
            vm.updateUrl("https://draft.example.test/feed")
            vm.loadSource()
            assertEquals("https://draft.example.test/feed", vm.state.value.urlInput)

            val other = XFavoritesRssSettingsViewModel(otherId, sources, service, ioDispatcher = Dispatchers.Unconfined)
            assertEquals("https://other.example.test/feed", other.state.value.urlInput)
            vm.clearSession()
            assertEquals(secretUrl, vm.state.value.urlInput)
            assertEquals("tok-123", xFavoritesRssSubscription(sources.getById(sourceId)!!.auth_json)?.token)

            val delayedIo = StandardTestDispatcher()
            val delayed = XFavoritesRssSettingsViewModel(sourceId, sources, service, ioDispatcher = delayedIo)
            delayed.updateUrl("https://draft.example.test/before-load")
            delayedIo.scheduler.runCurrent()
            assertTrue(delayed.state.value.isSourceLoaded)
            assertTrue(delayed.state.value.isUrlDraft)
            assertEquals("https://draft.example.test/before-load", delayed.state.value.urlInput)
        }
    }

    @Test
    fun retestingSavedAddressKeepsItsTokenButEditingAddressDoesNotSendItElsewhere() = runVmTest {
        val (driver, db) = newDb()
        driver.use {
            val sources = ExternalFavoriteSourceRepository(db)
            val sourceId = seedXSource(sources)
            sources.switchToRssTransport(
                sourceId, """{"rss_url":"$secretUrl","rss_token":"fixture-token"}""",
                """{"transport":"rss","x_transport_generation":1}""",
            )
            val authorizations = mutableListOf<String?>()
            val service = newService(sources, ExternalFavoriteItemRepository(db), { 1_000_000L }, { authorizations += it }) {
                HttpStatusCode.OK to sampleRss("Post 1" to "https://x.com/alice/status/1001")
            }
            val vm = XFavoritesRssSettingsViewModel(
                sourceId, sources, service, ioDispatcher = Dispatchers.Unconfined, nowMs = { 1_000_000L },
            )

            vm.runPrimaryAction()
            vm.awaitSettled()
            vm.runPrimaryAction()
            vm.awaitSettled()
            assertEquals(secretUrl, vm.state.value.urlInput)
            assertEquals("fixture-token", xFavoritesRssSubscription(sources.getById(sourceId)!!.auth_json)?.token)

            vm.updateUrl("https://other.example.test/replacement")
            vm.runPrimaryAction()
            vm.awaitSettled()
            assertEquals(listOf("Bearer fixture-token", "Bearer fixture-token", null), authorizations)
        }
    }

    @Test
    fun duplicateConfirmWhileSwitchingIsIgnoredAndNeverSubmitsTwice() = runVmTest {
        val (driver, db) = newDb()
        driver.use {
            val sources = ExternalFavoriteSourceRepository(db)
            val items = ExternalFavoriteItemRepository(db)
            val sourceId = seedXSource(sources)
            var callCount = 0
            val switchStarted = CompletableDeferred<Unit>()
            val switchGate = CompletableDeferred<Unit>()
            val service = newService(sources, items, { 1_000_000L }) {
                callCount += 1
                if (callCount == 2) {
                    switchStarted.complete(Unit)
                    switchGate.await()
                }
                HttpStatusCode.OK to sampleRss("Post 1" to "https://x.com/alice/status/1001")
            }
            val vm = XFavoritesRssSettingsViewModel(
                sourceId = sourceId,
                sourceRepo = sources,
                rssService = service,
                ioDispatcher = Dispatchers.IO,
                nowMs = { 1_000_000L },
            )

            vm.updateUrl(secretUrl)
            vm.runPrimaryAction()
            vm.awaitSettled()
            assertEquals("确认为收藏并切换", xRssPrimaryActionLabel(vm.state.value))

            // Start switch and immediately attempt duplicate submission
            vm.runPrimaryAction()
            withTimeout(5_000L) { switchStarted.await() }
            assertTrue(vm.state.value.isSwitching)
            vm.runPrimaryAction()
            vm.confirmSwitch()

            switchGate.complete(Unit)
            vm.awaitSettled()

            // Exactly 1 preview + 1 switch request, and the page refreshes in place
            assertEquals(2, callCount)
            assertNull(vm.state.value.pendingCompletion)
            assertEquals("已切换为私有 RSS，可直接同步收藏", vm.state.value.statusMessage)
        }
    }

    @Test
    fun nonHttpsUrlFailsReadOnlyWithoutSaving() = runVmTest {
        val (driver, db) = newDb()
        driver.use {
            val sources = ExternalFavoriteSourceRepository(db)
            val items = ExternalFavoriteItemRepository(db)
            val sourceId = seedXSource(sources)
            var requests = 0
            val service = newService(sources, items, { 1_000_000L }) {
                requests += 1
                HttpStatusCode.OK to sampleRss("Post 1" to "https://x.com/alice/status/1001")
            }
            val vm = XFavoritesRssSettingsViewModel(
                sourceId = sourceId,
                sourceRepo = sources,
                rssService = service,
                ioDispatcher = Dispatchers.Unconfined,
                nowMs = { 1_000_000L },
            )

            vm.updateUrl("http://insecure.example.test/x.xml")
            vm.runPrimaryAction()
            vm.awaitSettled()

            assertEquals(0, requests)
            assertFalse(vm.state.value.canConfirmSwitch)
            assertNotNull(vm.state.value.errorMessage)
            assertTrue(vm.state.value.errorMessage!!.contains("HTTPS"))
            assertFalse(sources.getById(sourceId)!!.usesXRssTransport())
        }
    }

    @Test
    fun completionIsOneShotAndDoesNotAutoPopOrLockAfterConsumption() = runVmTest {
        val (driver, db) = newDb()
        driver.use {
            val sources = ExternalFavoriteSourceRepository(db)
            val items = ExternalFavoriteItemRepository(db)
            val sourceId = seedXSource(sources)
            val service = newService(sources, items, { 1_000_000L }) {
                HttpStatusCode.OK to sampleRss("Post 1" to "https://x.com/alice/status/1001")
            }
            val vm = XFavoritesRssSettingsViewModel(
                sourceId = sourceId,
                sourceRepo = sources,
                rssService = service,
                ioDispatcher = Dispatchers.Unconfined,
                nowMs = { 1_000_000L },
            )

            vm.updateUrl(secretUrl)
            vm.runPrimaryAction()
            vm.awaitSettled()
            vm.runPrimaryAction()
            vm.awaitSettled()

            // Replacement refreshes this same account in place; no pop event is produced.
            val switched = vm.state.value
            assertNull(switched.pendingCompletion)
            assertEquals(sourceId, switched.sourceId)
            assertEquals("已切换为私有 RSS，可直接同步收藏", switched.statusMessage)
            assertFalse(switched.statusMessage!!.contains("super-secret-999"))
            assertFalse(switched.toString().contains("super-secret-999"))
            // The page is not locked after refreshing: another address can be tested again right away.
            vm.updateUrl("https://rss.example.test/private/x-bookmarks-v2")
            assertTrue(vm.state.value.primaryActionEnabled)
        }
    }

    @Test
    fun clearSessionClearsUncommittedDraftUrlAndPreviewWithoutDroppingInFlightSwitch() = runVmTest {
        val (driver, db) = newDb()
        driver.use {
            val sources = ExternalFavoriteSourceRepository(db)
            val items = ExternalFavoriteItemRepository(db)
            val sourceId = seedXSource(sources)
            var callCount = 0
            val switchStarted = CompletableDeferred<Unit>()
            val switchGate = CompletableDeferred<Unit>()
            val service = newService(sources, items, { 1_000_000L }) {
                callCount += 1
                if (callCount == 2) {
                    switchStarted.complete(Unit)
                    switchGate.await()
                }
                HttpStatusCode.OK to sampleRss("Post 1" to "https://x.com/alice/status/1001")
            }
            val vm = XFavoritesRssSettingsViewModel(
                sourceId = sourceId,
                sourceRepo = sources,
                rssService = service,
                ioDispatcher = Dispatchers.IO,
                nowMs = { 1_000_000L },
            )

            // 1. Uncommitted draft + preview are wiped cleanly on clearSession
            vm.updateUrl(secretUrl)
            vm.runPrimaryAction()
            vm.awaitSettled()
            assertTrue(vm.state.value.canConfirmSwitch)
            vm.clearSession()
            assertEquals("", vm.state.value.urlInput)
            assertFalse(vm.state.value.canConfirmSwitch)
            assertNull(vm.state.value.previewSummary)

            // 2. Re-preview and start confirmed switch; clearSession while in flight must NOT swallow completion
            callCount = 0
            vm.updateUrl(secretUrl)
            vm.runPrimaryAction()
            vm.awaitSettled()
            vm.runPrimaryAction()
            withTimeout(5_000L) { switchStarted.await() }
            assertTrue(vm.state.value.isSwitching)

            vm.clearSession()
            switchGate.complete(Unit)
            vm.awaitSettled()

            // Clearing the draft mid-flight still lets the confirmed switch finish and refresh in place.
            assertNull(vm.state.value.pendingCompletion)
            assertEquals("已切换为私有 RSS，可直接同步收藏", vm.state.value.statusMessage)
            assertTrue(sources.getById(sourceId)!!.usesXRssTransport())
        }
    }
}
