package com.dailysatori.ui.feature.settings.contentsources

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import com.dailysatori.data.repository.ExternalFavoriteItemRepository
import com.dailysatori.data.repository.ExternalFavoriteSourceRepository
import com.dailysatori.data.repository.RemoteNewsSourceRepository
import com.dailysatori.service.externalfavorites.ExternalFavoriteProvider
import com.dailysatori.service.externalfavorites.XFavoritesRssReader
import com.dailysatori.service.externalfavorites.XFavoritesRssSourceService
import com.dailysatori.service.externalfavorites.usesXRssTransport
import com.dailysatori.service.externalfavorites.xFavoritesRssSubscription
import com.dailysatori.service.remotenews.RemoteNewsService
import com.dailysatori.shared.db.DailySatoriDatabase
import com.dailysatori.shared.db.External_favorite_source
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
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import androidx.lifecycle.viewModelScope
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class XFavoritesRssCreateViewModelTest {
    private val secretUrl = "https://rss.example.test/private/new-x-bookmarks?token=new-secret-888"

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

    private fun sampleRss(vararg items: Pair<String, String>): String = buildString {
        append("""<?xml version="1.0" encoding="UTF-8"?><rss version="2.0"><channel><title>X</title>""")
        items.forEachIndexed { idx, (title, link) ->
            append("<item><guid>ng-$idx</guid><title>$title</title><link>$link</link><description>body-$idx</description></item>")
        }
        append("</channel></rss>")
    }

    private fun newService(
        sources: ExternalFavoriteSourceRepository,
        items: ExternalFavoriteItemRepository,
        nowMs: () -> Long,
        responder: suspend (String) -> Pair<HttpStatusCode, String>,
    ): XFavoritesRssSourceService {
        val client = HttpClient(MockEngine { request ->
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
    fun createNewSourceWorksWithNoExistingXSourceSchedulesPeriodicOnlyAndShowsInRssGroup() = runVmTest {
        val (driver, db) = newDb()
        driver.use {
            val sources = ExternalFavoriteSourceRepository(db)
            val items = ExternalFavoriteItemRepository(db)
            val remoteSources = RemoteNewsSourceRepository(db)
            var now = 2_000_000L
            val scheduledPeriodic = mutableListOf<External_favorite_source>()
            val service = newService(sources, items, { now }) {
                HttpStatusCode.OK to sampleRss(
                    "Post 1" to "https://x.com/alice/status/3001",
                    "Post 2" to "https://x.com/bob/status/3002",
                )
            }
            val vm = XFavoritesRssSettingsViewModel(
                sourceId = null,
                sourceRepo = sources,
                rssService = service,
                onSchedulePeriodicSync = { scheduledPeriodic += it },
                ioDispatcher = Dispatchers.Unconfined,
                nowMs = { now },
            )

            assertTrue(vm.state.value.isCreateMode)
            assertEquals("", vm.state.value.urlInput)
            assertFalse(vm.state.value.sourceMissing)
            assertEquals("测试订阅", xRssPrimaryActionLabel(vm.state.value))

            // 1. Read-only previewNew writes nothing to DB
            vm.updateUrl(secretUrl)
            vm.runPrimaryAction()
            vm.awaitSettled()

            assertTrue(vm.state.value.canConfirmSwitch, "Unexpected state: ${vm.state.value}")
            assertEquals(2, vm.state.value.previewSummary?.newItems)
            assertEquals("确认为收藏并保存", xRssPrimaryActionLabel(vm.state.value))
            assertTrue(sources.getAll().isEmpty())
            assertTrue(scheduledPeriodic.isEmpty())
            assertFalse(vm.state.value.toString().contains("new-secret-888"))

            // 2. Confirm createFromPreview -> creates one RSS source, schedules periodic sync only, never claims synced
            vm.runPrimaryAction()
            vm.awaitSettled()

            // Saving keeps the page on the saved account so the sync entry is right there, and nothing
            // claims a sync already happened.
            val saved = withTimeout(5_000L) { vm.state.first { it.sourceId != null && it.isSourceLoaded } }
            assertNull(saved.pendingCompletion)
            assertEquals(secretUrl, saved.urlInput)
            assertFalse(xFavoritesSyncStatusText(saved).contains("已同步"))
            assertFalse(xFavoritesSyncStatusText(saved).contains("new-secret-888"))
            assertFalse(xFavoritesSyncStatusText(saved).contains("rss.example.test"))

            val allSources = sources.getAll()
            assertEquals(1, allSources.size)
            val created = allSources.single()
            assertEquals(created.id, saved.sourceId)
            assertEquals(ExternalFavoriteProvider.X.id, created.provider)
            assertTrue(created.usesXRssTransport())
            assertEquals(secretUrl, xFavoritesRssSubscription(created.auth_json)?.url)
            assertEquals(1, scheduledPeriodic.size)
            assertEquals(created.id, scheduledPeriodic.single().id)
            // No items silently imported during save
            assertEquals(0L, items.countBySource(created.id))

            // 3. ContentSources list shows the created X source as one logical row, without leaking its
            // account id or private subscription address into the row text.
            val listVm = ContentSourcesSettingsViewModel(
                favoriteSourceRepo = sources,
                favoriteItemRepo = items,
                remoteNewsSourceRepo = remoteSources,
                remoteArticleRepo = com.dailysatori.data.repository.RemoteArticleSyncRepository(db),
                linkRepo = com.dailysatori.data.repository.ContentSourceLinkRepository(db),
                linkService = com.dailysatori.service.contentsource.ContentSourceLinkService(
                    com.dailysatori.data.repository.ContentSourceLinkRepository(db),
                ),
                removalService = com.dailysatori.service.contentsource.ContentSourceRemovalService(
                    db,
                    sources,
                    remoteSources,
                    com.dailysatori.data.repository.ContentSourceLinkRepository(db),
                ),
                historyRepo = com.dailysatori.data.repository.RemoteFeedHistoryRepository(db),
                ioDispatcher = Dispatchers.Unconfined,
            )
            listVm.load()
            val rssX = listVm.state.value.sources.single { it.externalSourceId == created.id }
            assertEquals(com.dailysatori.service.contentsource.ContentSourceKind.X_FAVORITES, rssX.kind)
            assertEquals("RSS", rssX.protocolLabel())
            assertFalse(rssX.accountLabel.contains("x-rss-local"))
            assertFalse(rssX.title.contains("new-secret-888"))
            assertEquals(1, listVm.state.value.sources.size)
        }
    }

    @Test
    fun duplicateUrlReturnsExistingWithoutMutatingOriginalSourceOrScheduling() = runVmTest {
        val (driver, db) = newDb()
        driver.use {
            val sources = ExternalFavoriteSourceRepository(db)
            val items = ExternalFavoriteItemRepository(db)
            val existingId = sources.save(
                provider = ExternalFavoriteProvider.X.id,
                displayName = "原 X 收藏",
                accountId = "orig-x-account",
                accountName = "@orig",
                authJson = """{"access_token":"keep-oauth"}""",
                enabled = false,
                syncIntervalMinutes = 1440,
                status = "paused",
                configJson = "",
            )
            sources.switchToRssTransport(
                id = existingId,
                authJson = """{"access_token":"keep-oauth","rss_url":"$secretUrl"}""",
                configJson = """{"transport":"rss","x_rss_scope":"current_window","x_transport_generation":1}""",
            )
            val beforeRow = sources.getById(existingId)!!
            val scheduledPeriodic = mutableListOf<External_favorite_source>()
            val service = newService(sources, items, { 2_000_000L }) {
                HttpStatusCode.OK to sampleRss("Post 1" to "https://x.com/alice/status/3001")
            }
            val vm = XFavoritesRssSettingsViewModel(
                sourceId = null,
                sourceRepo = sources,
                rssService = service,
                onSchedulePeriodicSync = { scheduledPeriodic += it },
                ioDispatcher = Dispatchers.Unconfined,
                nowMs = { 2_000_000L },
            )

            vm.updateUrl(secretUrl)
            vm.runPrimaryAction()
            vm.awaitSettled()
            assertEquals(existingId, vm.state.value.previewSummary?.existingSourceId)

            vm.runPrimaryAction()
            vm.awaitSettled()

            val saved = withTimeout(5_000L) { vm.state.first { it.sourceId == existingId && it.isSourceLoaded } }
            assertNull(saved.pendingCompletion)
            assertEquals(existingId, saved.sourceId)
            assertTrue(saved.statusMessage!!.contains("已存在"))
            assertFalse(xFavoritesSyncStatusText(saved).contains("new-secret-888"))
            assertEquals(1, sources.getAll().size)
            assertEquals(beforeRow, sources.getById(existingId))
            assertTrue(scheduledPeriodic.isEmpty())
        }
    }

    @Test
    fun createModeEditExpiryFailureAndClearSessionNeverWriteSource() = runVmTest {
        val (driver, db) = newDb()
        driver.use {
            val sources = ExternalFavoriteSourceRepository(db)
            val items = ExternalFavoriteItemRepository(db)
            var now = 2_000_000L
            var failNext = false
            val service = newService(sources, items, { now }) {
                if (failNext) {
                    HttpStatusCode.Unauthorized to "unauthorized"
                } else {
                    HttpStatusCode.OK to sampleRss("Post 1" to "https://x.com/alice/status/3001")
                }
            }
            val vm = XFavoritesRssSettingsViewModel(
                sourceId = null,
                sourceRepo = sources,
                rssService = service,
                ioDispatcher = Dispatchers.Unconfined,
                nowMs = { now },
            )

            // 1. Failure shows single safe message
            failNext = true
            vm.updateUrl(secretUrl)
            vm.runPrimaryAction()
            vm.awaitSettled()
            assertFalse(vm.state.value.canConfirmSwitch)
            assertNotNull(vm.state.value.errorMessage)
            assertFalse(vm.state.value.errorMessage!!.contains("new-secret-888"))

            // 2. Preview succeeds, then editing invalidates
            failNext = false
            vm.runPrimaryAction()
            vm.awaitSettled()
            assertTrue(vm.state.value.canConfirmSwitch)
            vm.updateUrl("$secretUrl&changed=1")
            assertFalse(vm.state.value.canConfirmSwitch)
            vm.confirmSwitch()
            vm.awaitSettled()
            assertTrue(sources.getAll().isEmpty())

            // 3. Preview succeeds, then expires -> blocked before create
            vm.runPrimaryAction()
            vm.awaitSettled()
            assertTrue(vm.state.value.canConfirmSwitch)
            now += 11 * 60 * 1000L
            vm.confirmSwitch()
            vm.awaitSettled()
            assertNotNull(vm.state.value.errorMessage)
            assertTrue(vm.state.value.errorMessage!!.contains("过期"))
            assertTrue(sources.getAll().isEmpty())

            // 4. Preview succeeds, then clearSession wipes URL and preview
            vm.runPrimaryAction()
            vm.awaitSettled()
            assertTrue(vm.state.value.canConfirmSwitch)
            vm.clearSession()
            assertEquals("", vm.state.value.urlInput)
            assertFalse(vm.state.value.canConfirmSwitch)
            assertNull(vm.state.value.previewSummary)
            assertTrue(sources.getAll().isEmpty())
        }
    }

    @Test
    fun preCommitCancellationCreatesNothingAndPostCommitPeriodicRegistrationSurvivesCancellation() = runVmTest {
        val (driver, db) = newDb()
        driver.use {
            val sources = ExternalFavoriteSourceRepository(db)
            val items = ExternalFavoriteItemRepository(db)
            val preCommitStarted = CompletableDeferred<Unit>()
            val preCommitGate = CompletableDeferred<Unit>()
            var requestIndex = 0
            val scheduledBefore = mutableListOf<External_favorite_source>()
            val serviceBefore = newService(sources, items, { 2_000_000L }) {
                requestIndex += 1
                if (requestIndex == 2) {
                    preCommitStarted.complete(Unit)
                    preCommitGate.await()
                }
                HttpStatusCode.OK to sampleRss("Post 1" to "https://x.com/alice/status/4001")
            }
            val vmBefore = XFavoritesRssSettingsViewModel(
                sourceId = null,
                sourceRepo = sources,
                rssService = serviceBefore,
                onSchedulePeriodicSync = { scheduledBefore += it },
                ioDispatcher = Dispatchers.IO,
                nowMs = { 2_000_000L },
            )

            // 1. Cancel BEFORE commit linearization point (while re-reading feed in createFromPreview):
            // nothing is saved and periodic sync is NOT registered.
            vmBefore.updateUrl(secretUrl)
            vmBefore.runPrimaryAction()
            vmBefore.awaitSettled()
            vmBefore.runPrimaryAction()
            withTimeout(5_000L) { preCommitStarted.await() }
            assertTrue(vmBefore.state.value.isBackBlocked)
            vmBefore.viewModelScope.cancel()
            preCommitGate.complete(Unit)
            withTimeout(5_000L) { vmBefore.viewModelScope.coroutineContext[Job]?.join() }
            assertTrue(sources.getAll().isEmpty())
            assertTrue(scheduledBefore.isEmpty())

            // 2. Once Created is committed, cancelling viewModelScope must NOT cancel the short local
            // periodic registration step.
            val scheduledAfter = mutableListOf<External_favorite_source>()
            val registrationEntered = CountDownLatch(1)
            val registrationRelease = CountDownLatch(1)
            val serviceAfter = newService(sources, items, { 2_000_000L }) {
                HttpStatusCode.OK to sampleRss("Post 1" to "https://x.com/alice/status/4001")
            }
            val vmAfter = XFavoritesRssSettingsViewModel(
                sourceId = null,
                sourceRepo = sources,
                rssService = serviceAfter,
                onSchedulePeriodicSync = { source ->
                    registrationEntered.countDown()
                    assertTrue(registrationRelease.await(5, TimeUnit.SECONDS))
                    scheduledAfter += source
                },
                ioDispatcher = Dispatchers.IO,
                nowMs = { 2_000_000L },
            )
            vmAfter.updateUrl(secretUrl)
            vmAfter.runPrimaryAction()
            vmAfter.awaitSettled()
            vmAfter.runPrimaryAction()
            assertTrue(registrationEntered.await(5, TimeUnit.SECONDS))
            vmAfter.viewModelScope.cancel()
            registrationRelease.countDown()
            withTimeout(5_000L) { vmAfter.viewModelScope.coroutineContext[Job]?.join() }

            assertEquals(1, sources.getAll().size)
            assertEquals(1, scheduledAfter.size)
            assertEquals(sources.getAll().single().id, scheduledAfter.single().id)
        }
    }

    @Test
    fun localPeriodicScheduleFailureAfterCreateStillCompletesSaveWithoutFalseError() = runVmTest {
        val (driver, db) = newDb()
        driver.use {
            val sources = ExternalFavoriteSourceRepository(db)
            val items = ExternalFavoriteItemRepository(db)
            var scheduleAttempts = 0
            val service = newService(sources, items, { 2_000_000L }) {
                HttpStatusCode.OK to sampleRss("Post 1" to "https://x.com/alice/status/4002")
            }
            val vm = XFavoritesRssSettingsViewModel(
                sourceId = null,
                sourceRepo = sources,
                rssService = service,
                onSchedulePeriodicSync = {
                    scheduleAttempts += 1
                    throw IllegalStateException("WorkManager temporarily unavailable")
                },
                ioDispatcher = Dispatchers.Unconfined,
                nowMs = { 2_000_000L },
            )

            vm.updateUrl(secretUrl)
            vm.runPrimaryAction()
            vm.awaitSettled()
            vm.runPrimaryAction()
            vm.awaitSettled()

            assertEquals(1, scheduleAttempts)
            assertEquals(1, sources.getAll().size)
            val saved = withTimeout(5_000L) { vm.state.first { it.sourceId != null && it.isSourceLoaded } }
            assertNull(saved.errorMessage)
            assertFalse(saved.isSwitching)
            assertNull(saved.pendingCompletion)
            assertFalse(saved.isBackBlocked)
            assertEquals(sources.getAll().single().id, saved.sourceId)
            assertEquals("已保存 X 收藏私有 RSS，可直接同步收藏", saved.statusMessage)
        }
    }
}
