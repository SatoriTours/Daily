package com.dailysatori.ui.feature.settings.contentsources

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import com.dailysatori.core.worker.ExternalFavoriteManualSync
import com.dailysatori.core.worker.externalFavoriteSyncUniqueKey
import com.dailysatori.data.repository.AsyncTaskRepository
import com.dailysatori.data.repository.ExternalFavoriteItemRepository
import com.dailysatori.data.repository.ExternalFavoriteSourceRepository
import com.dailysatori.core.task.externalFavoriteSyncCheckpointJson
import com.dailysatori.service.externalfavorites.FavoriteSyncMode
import com.dailysatori.service.externalfavorites.FavoriteSyncProgress
import com.dailysatori.service.externalfavorites.XFavoritesRssCreateResult
import com.dailysatori.service.externalfavorites.XFavoritesRssErrorCode
import com.dailysatori.service.externalfavorites.XFavoritesRssPreviewNewResult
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
import java.security.MessageDigest
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The X favorites page consumes one source-level snapshot of the account's queue and turns it into safe,
 * trusted Chinese. The two real counterexamples are reproduced against the real queue rows.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class XFavoritesRssSyncViewModelTest {
    private val secretUrl = "https://rss.example.test/private/x-favorites?token=secret-777"
    private val replacementUrl = "https://rss.example.test/private/replaced?token=secret-999"

    private fun runVmTest(block: suspend () -> Unit) = runBlocking {
        Dispatchers.setMain(Dispatchers.Unconfined)
        try {
            block()
        } finally {
            Dispatchers.resetMain()
        }
    }

    private fun newDb(): Pair<JdbcSqliteDriver, DailySatoriDatabase> {
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        DailySatoriDatabase.Schema.create(driver)
        return driver to DailySatoriDatabase(driver)
    }

    private fun sampleRss(): String = buildString {
        append("""<?xml version="1.0" encoding="UTF-8"?><rss version="2.0"><channel><title>X</title>""")
        append("<item><guid>ng-0</guid><title>Post 1</title><link>https://x.com/alice/status/3001</link><description>body</description></item>")
        append("</channel></rss>")
    }

    private fun newService(
        sources: ExternalFavoriteSourceRepository,
        items: ExternalFavoriteItemRepository,
        respond: suspend () -> Pair<HttpStatusCode, String> = { HttpStatusCode.OK to sampleRss() },
    ): XFavoritesRssSourceService {
        val client = HttpClient(MockEngine {
            val (status, body) = respond()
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
            nowMs = { 2_000_000L },
        )
    }

    private suspend fun seedRssSource(service: XFavoritesRssSourceService, url: String = secretUrl): Long {
        val preview = service.previewNew(url = url, token = "", limit = 200)
        assertTrue(preview is XFavoritesRssPreviewNewResult.Success, "Unexpected preview: $preview")
        val created = service.createFromPreview(
            previewToken = preview.confirmationToken,
            url = url,
            token = "",
            confirmed = true,
            displayName = "X 收藏",
            limit = 200,
        )
        assertTrue(created is XFavoritesRssCreateResult.Created, "Unexpected create: $created")
        return created.sourceId
    }

    /** The page's manual-sync entry, held open or failing on demand. */
    private class FakeManualSync : ExternalFavoriteManualSync {
        val enqueued = mutableListOf<Long>()
        val cancelled = mutableListOf<Long>()
        var enqueueGate: CompletableDeferred<Unit>? = null
        var cancelThrows = false
        var nextTaskId: Long = 41L

        override suspend fun enqueue(sourceId: Long): Long? {
            enqueued += sourceId
            enqueueGate?.await()
            return nextTaskId
        }

        override suspend fun cancel(sourceId: Long) {
            cancelled += sourceId
            if (cancelThrows) throw IllegalStateException("queue unavailable")
        }
    }

    /** Source-level snapshot seam, publishable from the test. */
    private class FakeStatuses : XFavoritesSyncStatuses {
        private val state = MutableStateFlow<XFavoritesSyncSnapshot?>(null)
        val observedSourceIds = mutableListOf<Long>()

        override fun observe(sourceId: Long): Flow<XFavoritesSyncSnapshot?> {
            synchronized(observedSourceIds) {
                if (!observedSourceIds.contains(sourceId)) observedSourceIds += sourceId
            }
            return state
        }

        fun emit(snapshot: XFavoritesSyncSnapshot?) {
            state.value = snapshot
        }
    }

    private fun snapshot(
        taskId: Long,
        status: XFavoritesSyncStatus,
        createdAt: Long = 1_000L,
        finishedAt: Long? = null,
        phase: String = "latest",
        pagesSeen: Int = 1,
        itemsSeen: Int = 0,
        addedItems: Int = 0,
        existingItems: Int = 0,
        latestComplete: Boolean = false,
        historyComplete: Boolean = false,
        failureCode: String = "",
    ): XFavoritesSyncSnapshot = XFavoritesSyncSnapshot(
        taskId = taskId,
        createdAt = createdAt,
        finishedAt = finishedAt,
        status = status,
        phase = phase,
        pagesSeen = pagesSeen,
        maxPages = 10,
        pagesUnbounded = false,
        itemsSeen = itemsSeen,
        addedItems = addedItems,
        existingItems = existingItems,
        historyComplete = historyComplete,
        latestComplete = latestComplete,
        failureCode = failureCode,
    )

    private fun enqueueSyncTask(
        tasks: AsyncTaskRepository,
        sourceId: Long,
        automatic: Boolean,
        mode: FavoriteSyncMode = FavoriteSyncMode.sync,
    ): Long = tasks.enqueue(
        type = "external_favorite_sync",
        payloadJson = """{"sourceId":$sourceId,"mode":"${mode.name}","automatic":$automatic}""",
        uniqueKey = externalFavoriteSyncUniqueKey(sourceId, mode.name, automatic),
    )

    private fun newQueueVm(
        sources: ExternalFavoriteSourceRepository,
        service: XFavoritesRssSourceService,
        sourceId: Long,
        tasks: AsyncTaskRepository,
        sync: ExternalFavoriteManualSync = FakeManualSync(),
    ) = XFavoritesRssSettingsViewModel(
        sourceId = sourceId,
        sourceRepo = sources,
        rssService = service,
        manualSync = sync,
        syncStatuses = AsyncTaskXFavoritesSyncStatuses(tasks),
        ioDispatcher = Dispatchers.Unconfined,
        nowMs = { 2_000_000L },
    )

    private suspend fun XFavoritesRssSettingsViewModel.awaitState(
        predicate: (XFavoritesRssSettingsState) -> Boolean,
    ): XFavoritesRssSettingsState = withTimeout(5_000L) { state.first(predicate) }

    private suspend fun XFavoritesRssSettingsViewModel.awaitLoaded(
        sourceId: Long,
    ): XFavoritesRssSettingsState = awaitState { it.isSourceLoaded && it.sourceId == sourceId }

    private suspend fun XFavoritesRssSettingsViewModel.awaitSettled() {
        withTimeout(5_000L) { state.first { !it.isTesting && !it.isSwitching } }
    }

    @Test
    fun savedAccountStaysOnPageWithADirectSyncEntryInsteadOfLeaving() = runVmTest {
        val (driver, db) = newDb()
        driver.use {
            val sources = ExternalFavoriteSourceRepository(db)
            val items = ExternalFavoriteItemRepository(db)
            val service = newService(sources, items)
            val vm = XFavoritesRssSettingsViewModel(
                sourceId = null,
                sourceRepo = sources,
                rssService = service,
                manualSync = FakeManualSync(),
                syncStatuses = FakeStatuses(),
                ioDispatcher = Dispatchers.Unconfined,
                nowMs = { 2_000_000L },
            )

            vm.updateUrl(secretUrl)
            vm.runPrimaryAction()
            vm.awaitSettled()
            assertTrue(vm.state.value.canConfirmSwitch)
            assertFalse(vm.state.value.canSync, "Nothing is saved yet, so there is nothing to sync")

            vm.runPrimaryAction()
            val saved = vm.awaitState { it.sourceId != null && it.isSourceLoaded && !it.isSwitching }

            assertNull(saved.pendingCompletion, "Saving must not bounce the user off the saved account")
            assertNull(saved.errorMessage)
            assertEquals(sources.getAll().single().id, saved.sourceId)
            assertTrue(saved.isAlreadyRss)
            assertTrue(saved.canSync)
            assertEquals("已保存 X 收藏私有 RSS，可直接同步收藏", xFavoritesSyncStatusText(saved))
            assertFalse(saved.toString().contains("secret-777"))
        }
    }

    @Test
    fun submissionIsNotCancellableAndTheSnapshotDrivesProgressAndResult() = runVmTest {
        val (driver, db) = newDb()
        driver.use {
            val sources = ExternalFavoriteSourceRepository(db)
            val items = ExternalFavoriteItemRepository(db)
            val service = newService(sources, items)
            val sourceId = seedRssSource(service)
            val sync = FakeManualSync().apply { enqueueGate = CompletableDeferred() }
            val statuses = FakeStatuses()
            val vm = XFavoritesRssSettingsViewModel(
                sourceId = sourceId,
                sourceRepo = sources,
                rssService = service,
                manualSync = sync,
                syncStatuses = statuses,
                ioDispatcher = Dispatchers.IO,
                nowMs = { 2_000_000L },
            )
            vm.awaitLoaded(sourceId)
            assertEquals(secretUrl, vm.state.value.urlInput)

            vm.syncNow()
            val submitting = vm.awaitState { it.isSubmittingSync }

            // 1. Cancelling while the queue has not handed back a task id would race the submission.
            assertFalse(submitting.canCancelSync)
            vm.cancelSync()
            val refused = vm.awaitState { it.syncErrorMessage != null }
            assertEquals("同步任务正在提交，请稍后再取消", refused.syncErrorMessage)
            assertTrue(sync.cancelled.isEmpty(), "No cancel may reach the queue during submission")

            // 2. Release the submission: the queue snapshot is the only progress source.
            sync.enqueueGate?.complete(Unit)
            vm.awaitState { !it.isSubmittingSync }
            assertEquals(listOf(sourceId), sync.enqueued)

            statuses.emit(snapshot(41L, XFavoritesSyncStatus.RUNNING))
            val running = vm.awaitState { it.syncWork?.status == XFavoritesSyncStatus.RUNNING }
            assertTrue(running.isSyncActive)
            assertFalse(running.canSync, "A running sync must not accept a second tap")
            vm.syncNow()
            assertEquals(listOf(sourceId), sync.enqueued, "A second tap must not enqueue another run")
            assertTrue(xFavoritesSyncStatusText(vm.state.value).contains("正在同步最新收藏"))

            statuses.emit(snapshot(41L, XFavoritesSyncStatus.RUNNING, phase = "import", itemsSeen = 30))
            val progressed = vm.awaitState { it.syncWork?.itemsSeen == 30 }
            assertTrue(xFavoritesSyncStatusText(progressed).contains("30 条"))

            statuses.emit(
                snapshot(
                    41L,
                    XFavoritesSyncStatus.SUCCEEDED,
                    latestComplete = true,
                    addedItems = 2,
                    existingItems = 0,
                ),
            )
            val finished = vm.awaitState { it.syncWork?.status == XFavoritesSyncStatus.SUCCEEDED }
            assertEquals("最新收藏已检查 · 新增 2 条 · 已存在 0 条", xFavoritesSyncStatusText(finished))
            assertTrue(finished.canSync, "A finished run leaves the account ready for the next sync")
        }
    }

    @Test
    fun inFlightManualRunOutranksANewerAutomaticResultUntilItEnds() = runVmTest {
        val (driver, db) = newDb()
        driver.use {
            val sources = ExternalFavoriteSourceRepository(db)
            val items = ExternalFavoriteItemRepository(db)
            val service = newService(sources, items)
            val sourceId = seedRssSource(service)
            val tasks = AsyncTaskRepository(db)

            // Older manual run is retrying (in flight); a newer automatic run already succeeded.
            val manualId = enqueueSyncTask(tasks, sourceId, automatic = false)
            assertTrue(tasks.claimForRun(manualId, "test-owner", 9_000_000_000_000L))
            // Due to retry, so it is genuinely in flight for the queue.
            tasks.markRetry(manualId, "sync_failed", "读取失败：$secretUrl", 0L)
            val automaticId = enqueueSyncTask(tasks, sourceId, automatic = true)
            assertTrue(tasks.claimForRun(automaticId, "test-owner", 9_000_000_000_000L))
            tasks.finishSuccess(automaticId, "{}")

            val vm = newQueueVm(sources, service, sourceId, tasks)
            val inFlight = vm.awaitState { it.isSourceLoaded && it.syncWork != null }

            assertTrue(
                inFlight.isSyncActive,
                "A retrying manual run is the account's real state, not the newer finished one: $inFlight",
            )
            assertEquals(manualId, inFlight.syncWork?.taskId)
            assertTrue(xFavoritesSyncStatusText(inFlight).contains("等待重试"))
            assertFalse(xFavoritesSyncStatusText(inFlight).contains(secretUrl))

            // Ending the manual run restores a terminal result: its own newest outcome, still sanitized.
            assertTrue(tasks.claimForRun(manualId, "test-owner", 9_000_000_000_000L))
            tasks.finishFailure(manualId, "sync_failed", "读取失败：$secretUrl")
            val ended = vm.awaitState { !it.isSyncActive }

            val text = xFavoritesSyncStatusText(ended)
            assertEquals("同步失败，请稍后重试", text)
            assertFalse(text.contains(secretUrl))
            assertFalse(text.contains("读取失败"))
        }
    }

    @Test
    fun cancelledRunShowsCancellationInsteadOfTheRetainedPrivateError() = runVmTest {
        val (driver, db) = newDb()
        driver.use {
            val sources = ExternalFavoriteSourceRepository(db)
            val items = ExternalFavoriteItemRepository(db)
            val service = newService(sources, items)
            val sourceId = seedRssSource(service)
            val tasks = AsyncTaskRepository(db)

            // The queue keeps the old error text (with the private address) after a cancel.
            val taskId = enqueueSyncTask(tasks, sourceId, automatic = false)
            assertTrue(tasks.claimForRun(taskId, "test-owner", 9_000_000_000_000L))
            tasks.markRetry(taskId, "sync_failed", "读取失败：$secretUrl", 9_000_000_000_000L)
            tasks.cancel(taskId)

            val vm = newQueueVm(sources, service, sourceId, tasks)
            val state = vm.awaitState { it.isSourceLoaded && it.syncWork != null }

            assertEquals(XFavoritesSyncStatus.CANCELLED, state.syncWork?.status)
            assertEquals("已取消本次同步，已同步的内容已保留", xFavoritesSyncStatusText(state))
            assertNull(state.syncErrorMessage)
            assertFalse(state.isSyncActive)
            assertFalse(state.toString().contains(secretUrl))
        }
    }

    @Test
    fun failedRunShowsATrustedChineseMessageInsteadOfTheStoredPrivateText() = runVmTest {
        val (driver, db) = newDb()
        driver.use {
            val sources = ExternalFavoriteSourceRepository(db)
            val items = ExternalFavoriteItemRepository(db)
            val service = newService(sources, items)
            val sourceId = seedRssSource(service)
            val tasks = AsyncTaskRepository(db)
            setLegacyRssAuthFailure(sources, sourceId, pendingUrl = "https://rss.example.test/private/page")

            val taskId = enqueueSyncTask(tasks, sourceId, automatic = false)
            assertTrue(tasks.claimForRun(taskId, "test-owner", 9_000_000_000_000L))
            tasks.finishFailure(
                taskId,
                "auth_failed",
                "token expired for $secretUrl (bearer secret-token-abc)",
            )

            val vm = newQueueVm(sources, service, sourceId, tasks)
            val state = vm.awaitState { it.isSourceLoaded && it.syncWork != null }

            val text = xFavoritesSyncStatusText(state)
            assertEquals("同步失败，请稍后重试", text)
            assertFalse(text.contains(secretUrl))
            assertFalse(text.contains("secret-token-abc"))
            assertFalse(text.contains("bearer"))
            assertFalse(state.toString().contains(secretUrl))
        }
    }

    @Test
    fun legacyEntryDenialUsesTheStoredSourceDiagnosisInTheDetail() = runVmTest {
        val (driver, db) = newDb()
        driver.use {
            val sources = ExternalFavoriteSourceRepository(db)
            val service = newService(sources, ExternalFavoriteItemRepository(db))
            val sourceId = seedRssSource(service)
            val tasks = AsyncTaskRepository(db)
            setLegacyRssAuthFailure(sources, sourceId, pendingUrl = secretUrl)
            val taskId = enqueueSyncTask(tasks, sourceId, automatic = false)
            assertTrue(tasks.claimForRun(taskId, "test-owner", 9_000_000_000_000L))
            tasks.finishFailure(taskId, "auth_failed", "private response for $secretUrl")

            val vm = newQueueVm(sources, service, sourceId, tasks)
            val state = vm.awaitState { it.isSourceLoaded && it.syncWork?.taskId == taskId }

            assertTrue(state.rssEntryNeedsCredentials)
            assertTrue(xFavoritesSyncStatusText(state).contains("检查地址"))
            assertFalse(xFavoritesSyncStatusText(state).contains(secretUrl))
            assertEquals("content_sources.x_rss_entry_access_denied", xFavoritesSyncStatusText(state) { it })
            assertEquals("content_sources.x_rss_entry_access_denied", xFavoritesSyncStatusText(state.copy(syncWork = null)) { it })
        }
    }

    private fun setLegacyRssAuthFailure(sources: ExternalFavoriteSourceRepository, sourceId: Long, pendingUrl: String) {
        fun fingerprint(url: String): String = MessageDigest.getInstance("SHA-256").digest(url.encodeToByteArray())
            .joinToString("") { "%02x".format(it) }
        sources.updateConfigJson(
            sourceId,
            """{"rss_walk":{"entry":"${fingerprint(secretUrl)}","document":"${fingerprint(pendingUrl)}"}}""",
        )
        sources.markSyncFailed(sourceId, "auth_failed", "legacy RSS access denied", "auth_required")
    }

    @Test
    fun unknownFailureCodeStillGetsAUsableSentenceWithoutStoredText() = runVmTest {
        val (driver, db) = newDb()
        driver.use {
            val sources = ExternalFavoriteSourceRepository(db)
            val items = ExternalFavoriteItemRepository(db)
            val service = newService(sources, items)
            val sourceId = seedRssSource(service)
            val tasks = AsyncTaskRepository(db)

            val taskId = enqueueSyncTask(tasks, sourceId, automatic = false)
            assertTrue(tasks.claimForRun(taskId, "test-owner", 9_000_000_000_000L))
            tasks.finishFailure(taskId, "something_new", "boom $secretUrl")

            val vm = newQueueVm(sources, service, sourceId, tasks)
            val state = vm.awaitState { it.isSourceLoaded && it.syncWork != null }

            assertEquals("同步失败，请稍后重试", xFavoritesSyncStatusText(state))
            assertFalse(xFavoritesSyncStatusText(state).contains(secretUrl))
        }
    }

    @Test
    fun disabledSourceIsStoppedAtTheButtonAndAtTheEnqueueEntry() = runVmTest {
        val (driver, db) = newDb()
        driver.use {
            val sources = ExternalFavoriteSourceRepository(db)
            val items = ExternalFavoriteItemRepository(db)
            val service = newService(sources, items)
            val sourceId = seedRssSource(service)
            val stored = sources.getById(sourceId)!!
            sources.save(
                id = stored.id,
                provider = stored.provider,
                displayName = stored.display_name,
                accountId = stored.account_id,
                accountName = stored.account_name,
                authJson = stored.auth_json,
                enabled = false,
                syncIntervalMinutes = stored.sync_interval_minutes,
                status = "paused",
                configJson = stored.config_json,
                capabilitiesJson = stored.capabilities_json,
            )
            val sync = FakeManualSync()
            val vm = XFavoritesRssSettingsViewModel(
                sourceId = sourceId,
                sourceRepo = sources,
                rssService = service,
                manualSync = sync,
                syncStatuses = FakeStatuses(),
                ioDispatcher = Dispatchers.Unconfined,
                nowMs = { 2_000_000L },
            )
            val state = vm.awaitLoaded(sourceId)

            assertFalse(state.isSourceEnabled)
            assertFalse(state.canSync)
            assertEquals(X_SOURCE_DISABLED_SYNC_REASON, xFavoritesSyncStatusText(state))

            vm.syncNow()
            assertTrue(sync.enqueued.isEmpty(), "A disabled source must not reach the queue")
            assertEquals(X_SOURCE_DISABLED_SYNC_REASON, vm.state.value.syncErrorMessage)
        }
    }

    @Test
    fun reentrySeesARunningHistoryRunOfTheSameAccountAndDoesNotStartAnother() = runVmTest {
        val (driver, db) = newDb()
        driver.use {
            val sources = ExternalFavoriteSourceRepository(db)
            val items = ExternalFavoriteItemRepository(db)
            val service = newService(sources, items)
            val sourceId = seedRssSource(service)
            val tasks = AsyncTaskRepository(db)

            // A history batch of the same account is already running when the page is opened again.
            val historyId = enqueueSyncTask(tasks, sourceId, automatic = false, mode = FavoriteSyncMode.history)
            assertTrue(tasks.claimForRun(historyId, "test-owner", 9_000_000_000_000L))
            tasks.updateProgress(
                id = historyId,
                current = 2,
                total = 10,
                message = "untrusted text must not show",
                checkpointJson = """{"phase":"backfill","pagesSeen":2,"itemsSeen":12}""",
            )

            val sync = FakeManualSync()
            val vm = newQueueVm(sources, service, sourceId, tasks, sync)
            val state = vm.awaitState { it.isSourceLoaded && it.syncWork?.taskId == historyId }

            assertEquals(secretUrl, state.urlInput)
            assertTrue(state.isSyncActive)
            assertFalse(state.canSync)
            val text = xFavoritesSyncStatusText(state)
            assertTrue(text.contains("正在补全较早收藏"))
            assertFalse(text.contains("untrusted text"), "Stored progress text must never be shown")

            vm.syncNow()
            assertTrue(sync.enqueued.isEmpty(), "The same account is already syncing, so nothing new is queued")
            assertTrue(vm.state.value.isSyncActive, "The running history batch still owns the account state")
        }
    }

    @Test
    fun replacingTheAddressStaysOnTheAccountPageAndRefreshes() = runVmTest {
        val (driver, db) = newDb()
        driver.use {
            val sources = ExternalFavoriteSourceRepository(db)
            val items = ExternalFavoriteItemRepository(db)
            val service = newService(sources, items)
            val sourceId = seedRssSource(service)
            val vm = XFavoritesRssSettingsViewModel(
                sourceId = sourceId,
                sourceRepo = sources,
                rssService = service,
                manualSync = FakeManualSync(),
                syncStatuses = FakeStatuses(),
                ioDispatcher = Dispatchers.Unconfined,
                nowMs = { 2_000_000L },
            )
            vm.awaitLoaded(sourceId)

            vm.updateUrl(replacementUrl)
            vm.runPrimaryAction()
            vm.awaitSettled()
            assertTrue(vm.state.value.canConfirmSwitch)

            vm.runPrimaryAction()
            val replaced = vm.awaitState { it.statusMessage != null && !it.isSwitching && it.isSourceLoaded }

            assertNull(replaced.pendingCompletion, "Replacing the address must not navigate away")
            assertEquals(sourceId, replaced.sourceId)
            assertTrue(replaced.isAlreadyRss)
            assertEquals(replacementUrl, replaced.urlInput)
            assertNull(replaced.errorMessage)
            assertEquals("已更新 X 收藏私有 RSS，可直接同步收藏", replaced.statusMessage)
            assertEquals(replacementUrl, xFavoritesRssSubscription(sources.getById(sourceId)!!.auth_json)?.url)
        }
    }

    @Test
    fun transportFailuresBecomeSafeChineseWithoutServerTextOrAddress() = runVmTest {
        val (driver, db) = newDb()
        driver.use {
            val sources = ExternalFavoriteSourceRepository(db)
            val items = ExternalFavoriteItemRepository(db)
            val leakingMessage = "upstream said 500 at $secretUrl with bearer token secret-token-abc"
            val service = newService(sources, items) { HttpStatusCode.InternalServerError to leakingMessage }
            val vm = XFavoritesRssSettingsViewModel(
                sourceId = null,
                sourceRepo = sources,
                rssService = service,
                manualSync = FakeManualSync(),
                syncStatuses = FakeStatuses(),
                ioDispatcher = Dispatchers.Unconfined,
                nowMs = { 2_000_000L },
            )

            vm.updateUrl("https://rss.example.test/private/broken?token=secret-888")
            vm.runPrimaryAction()
            vm.awaitSettled()
            val message = vm.state.value.errorMessage

            assertTrue(message != null && message.isNotBlank())
            assertFalse(message!!.contains("http"), "Server text must not leak the address: $message")
            assertFalse(message.contains("secret"), "Server text must not leak credentials: $message")
            assertFalse(message.contains("500"))
            assertFalse(message.contains("upstream"))
        }
    }

    @Test
    fun everyFailureCodeHasAnActionableSafeMessage() {
        XFavoritesRssErrorCode.entries.forEach { code ->
            val message = actionableErrorMessage(code)
            assertTrue(message.isNotBlank(), "Missing message for $code")
            assertFalse(message.contains("http"), "$code leaks a URL: $message")
            assertFalse(message.contains("/status/"), "$code leaks a link: $message")
            assertFalse(message.contains("token", ignoreCase = true), "$code leaks a credential: $message")
            assertFalse(message.contains("Bearer", ignoreCase = true), "$code leaks a header: $message")
        }
    }

    @Test
    fun producerCheckpointFromSqliteRendersTrustedBackfillProgressAndCounts() = runVmTest {
        val (driver, db) = newDb()
        driver.use {
            val sources = ExternalFavoriteSourceRepository(db)
            val items = ExternalFavoriteItemRepository(db)
            val service = newService(sources, items)
            val sourceId = seedRssSource(service)
            val tasks = AsyncTaskRepository(db)

            val taskId = enqueueSyncTask(tasks, sourceId, automatic = false)
            assertTrue(tasks.claimForRun(taskId, "test-owner", 9_000_000_000_000L))
            // The handler's own checkpoint builder, fed with a real progress object, written through the
            // same repository call the production reporter uses.
            val progress = FavoriteSyncProgress(
                phase = "backfill",
                pagesSeen = 3,
                maxPages = 12,
                itemsSeen = 12,
                historyComplete = false,
                addedItems = 4,
                existingItems = 40,
                latestComplete = true,
            )
            val checkpoint = externalFavoriteSyncCheckpointJson(progress)
            // The row sample this test writes: the handler's own JSON, no hand-built field list.
            assertEquals(
                """{"phase":"backfill","pagesSeen":3,"itemsSeen":12,"historyComplete":false,""" +
                    """"addedItems":4,"existingItems":40,"latestComplete":true,"unbounded":false}""",
                checkpoint,
            )
            tasks.updateProgress(
                id = taskId,
                current = 3,
                total = 12,
                message = "生产消息：正在补全历史收藏",
                checkpointJson = checkpoint,
            )

            val vm = newQueueVm(sources, service, sourceId, tasks)
            val state = vm.awaitState { it.isSourceLoaded && it.syncWork?.taskId == taskId }

            val text = xFavoritesSyncStatusText(state)
            assertEquals("正在补全较早收藏 · 本次已读取 3 页，上限 12 页", text)
            assertEquals("backfill", state.syncWork?.phase)
            assertEquals(12, state.syncWork?.itemsSeen)
            assertEquals(4, state.syncWork?.addedItems)
            assertEquals(40, state.syncWork?.existingItems)
            assertTrue(state.syncWork?.latestComplete == true)
            assertFalse(text.contains("生产消息"), "The stored progress message must never be rendered")

            // The queue keeps the last checkpoint on finish, so the finished run still reports its counts.
            tasks.finishSuccess(taskId, "{}")
            val finished = vm.awaitState { it.syncWork?.status == XFavoritesSyncStatus.SUCCEEDED }
            assertEquals("最新收藏已检查 · 新增 4 条 · 已存在 40 条", xFavoritesSyncStatusText(finished))
            assertEquals(4, finished.syncWork?.addedItems)
        }
    }

    @Test
    fun checkpointWithoutCountsNeverInventsTrustedZero() = runVmTest {
        val (driver, db) = newDb()
        driver.use {
            val sources = ExternalFavoriteSourceRepository(db)
            val items = ExternalFavoriteItemRepository(db)
            val service = newService(sources, items)
            val sourceId = seedRssSource(service)
            val tasks = AsyncTaskRepository(db)

            val taskId = enqueueSyncTask(tasks, sourceId, automatic = false)
            assertTrue(tasks.claimForRun(taskId, "test-owner", 9_000_000_000_000L))
            // The handler's first report carries only the phase; counts are simply not known yet.
            tasks.updateProgress(
                id = taskId,
                current = 0,
                total = 12,
                message = "准备同步外部收藏",
                checkpointJson = """{"phase":"queued"}""",
            )

            val vm = newQueueVm(sources, service, sourceId, tasks)
            val state = vm.awaitState { it.isSourceLoaded && it.syncWork?.taskId == taskId }

            assertNull(state.syncWork?.pagesSeen)
            assertNull(state.syncWork?.itemsSeen)
            assertNull(state.syncWork?.addedItems)
            assertNull(state.syncWork?.existingItems)
            val text = xFavoritesSyncStatusText(state)
            assertFalse(text.contains("新增"))
            assertFalse(text.contains("已存在"))
            assertFalse(text.contains("读取 0 页"))
        }
    }

    @Test
    fun snapshotSelectionPrefersAnyInFlightRowAndBreaksTiesByTaskId() {
        val olderManualRetrying = snapshot(
            taskId = 41L,
            status = XFavoritesSyncStatus.RETRYING,
            createdAt = 1_000L,
        )
        val newerAutomaticSuccess = snapshot(
            taskId = 42L,
            status = XFavoritesSyncStatus.SUCCEEDED,
            createdAt = 2_000L,
            finishedAt = 2_500L,
            latestComplete = true,
        )
        assertEquals(
            olderManualRetrying,
            xFavoritesSyncSelectSnapshot(listOf(olderManualRetrying, newerAutomaticSuccess)),
            "An in-flight row outranks every terminal row, however new that terminal row is",
        )

        // Nothing in flight: the most recently finished outcome wins, ties by task id.
        val olderFinished = newerAutomaticSuccess.copy(finishedAt = 1_500L)
        assertEquals(
            newerAutomaticSuccess,
            xFavoritesSyncSelectSnapshot(listOf(olderFinished, newerAutomaticSuccess)),
        )
        val sameTimeEarlier = snapshot(taskId = 43L, status = XFavoritesSyncStatus.SUCCEEDED, createdAt = 3_000L, finishedAt = 3_500L)
        val sameTimeLater = snapshot(taskId = 44L, status = XFavoritesSyncStatus.SUCCEEDED, createdAt = 3_000L, finishedAt = 3_500L)
        assertEquals(sameTimeLater, xFavoritesSyncSelectSnapshot(listOf(sameTimeLater, sameTimeEarlier)))

        assertNull(xFavoritesSyncSelectSnapshot(emptyList()))
    }

    @Test
    fun syncIsUnavailableRatherThanPretendedWhenNoQueueWasWiredIn() = runVmTest {
        val (driver, db) = newDb()
        driver.use {
            val sources = ExternalFavoriteSourceRepository(db)
            val items = ExternalFavoriteItemRepository(db)
            val service = newService(sources, items)
            val sourceId = seedRssSource(service)
            val vm = XFavoritesRssSettingsViewModel(
                sourceId = sourceId,
                sourceRepo = sources,
                rssService = service,
                ioDispatcher = Dispatchers.Unconfined,
                nowMs = { 2_000_000L },
            )
            val state = vm.awaitLoaded(sourceId)

            assertFalse(state.canSync)
            vm.syncNow()
            assertNull(vm.state.value.syncErrorMessage)
            assertNull(vm.state.value.syncWork)
        }
    }
}
