package com.dailysatori.ui.feature.ledger

import androidx.lifecycle.viewModelScope
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import com.dailysatori.bookkeeping.LedgerState
import com.dailysatori.bookkeeping.LedgerPeriod
import com.dailysatori.data.repository.BookkeepingRepository
import com.dailysatori.data.repository.PhoneMessageRepository
import com.dailysatori.data.repository.ReminderRepository
import com.dailysatori.data.repository.SettingRepository
import com.dailysatori.data.repository.SmsSourceRepository
import com.dailysatori.service.bookkeeping.BookkeepingService
import com.dailysatori.service.phone.PhoneAssistantService
import com.dailysatori.service.sms.SmsAiResult
import com.dailysatori.service.sms.SmsReminderRemote
import com.dailysatori.service.sms.SmsReminderService
import com.dailysatori.shared.db.DailySatoriDatabase
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.datetime.Clock
import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.TimeZone
import kotlinx.datetime.atStartOfDayIn
import kotlinx.datetime.minus
import kotlinx.datetime.toLocalDateTime
import org.junit.After
import org.junit.Before
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class LedgerViewModelTest {
    private lateinit var driver: JdbcSqliteDriver
    private lateinit var repository: BookkeepingRepository
    private lateinit var service: BookkeepingService
    private lateinit var phone: PhoneAssistantService

    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        Class.forName("org.sqlite.JDBC")
        driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        DailySatoriDatabase.Schema.create(driver)
        val db = DailySatoriDatabase(driver)
        repository = BookkeepingRepository(db)
        val settings = SettingRepository(db)
        service = BookkeepingService(repository, settings)
        val smsSources = SmsSourceRepository(db)
        val sms = SmsReminderService(
            smsSources,
            ReminderRepository(db, TimeZone.UTC),
            settings,
            SmsReminderRemote { SmsAiResult(false, "other", "", "", "") },
        )
        phone = PhoneAssistantService(PhoneMessageRepository(db), smsSources, sms, repository, settings)
    }

    @After
    fun tearDown() {
        driver.close()
        Dispatchers.resetMain()
    }

    @Test
    fun sameTabRapidPeriodKeepsLoadedStateAndDropsStaleProjection() = runBlocking {
        val zone = TimeZone.currentSystemDefault()
        val today = Clock.System.now().toLocalDateTime(zone).date
        val todayMs = today.atStartOfDayIn(zone).toEpochMilliseconds() + 3_600_000
        val earlierMs = today.minus(3, DateTimeUnit.MONTH).atStartOfDayIn(zone).toEpochMilliseconds() + 3_600_000
        repository.ingest("bank", "today", "消费56元", todayMs)
        repository.ingest("bank", "earlier", "消费27元", earlierMs)
        val ledger = repository.cachedSnapshot()!!
        val expectedDay = projectLedger(LedgerSelection(anchor = today), ledger, zone)
        val expectedMonth = projectLedger(
            LedgerSelection(tab = LedgerTab.DETAIL, detail = LedgerPeriod.MONTH, anchor = today),
            ledger,
            zone,
        )
        val initialComputed = CompletableDeferred<Unit>()
        val weekEntered = CompletableDeferred<Unit>()
        val releaseWeek = CompletableDeferred<Unit>()
        val projector: suspend (LedgerSelection, LedgerState) -> LedgerProjection = { selection, state ->
            if (selection.tab == LedgerTab.DETAIL && selection.detail == LedgerPeriod.WEEK) {
                if (!weekEntered.isCompleted) weekEntered.complete(Unit)
                withContext(NonCancellable) { releaseWeek.await() }
            }
            projectLedger(selection, state, zone).also {
                if (selection.tab == LedgerTab.DETAIL && selection.detail == LedgerPeriod.DAY &&
                    !initialComputed.isCompleted) initialComputed.complete(Unit)
            }
        }
        val states = mutableListOf<LedgerUiState>()
        val viewModel = LedgerViewModel(
            repository, service, phone,
            computeDispatcher = Dispatchers.Unconfined,
            projector = projector,
        )
        val collector = launch(Dispatchers.Unconfined) { viewModel.state.collect { states += it } }
        try {
            withTimeout(3_000) { initialComputed.await() }
            val first = withTimeout(3_000) { viewModel.state.first { it.loaded && it.period == LedgerPeriod.DAY } }
            assertEquals(expectedDay.totals, first.totals)

            viewModel.selectPeriod(LedgerTab.DETAIL, LedgerPeriod.WEEK)
            withTimeout(3_000) { weekEntered.await() }
            assertEquals(LedgerPeriod.DAY, viewModel.state.value.detail,
                "rapid updates must keep the previous consistent state until the latest projection is ready")
            assertEquals(expectedDay.totals, viewModel.state.value.totals)
            viewModel.selectPeriod(LedgerTab.DETAIL, LedgerPeriod.MONTH)
            releaseWeek.complete(Unit)

            val applied = withTimeout(3_000) {
                viewModel.state.first { it.tab == LedgerTab.DETAIL && it.detail == LedgerPeriod.MONTH }
            }
            assertEquals(expectedMonth.totals, applied.totals)
            assertTrue(states.none { it.tab == LedgerTab.DETAIL && it.detail == LedgerPeriod.WEEK },
                "stale projection must never publish over the latest same-tab selection")
        } finally {
            collector.cancel()
            viewModel.viewModelScope.cancel()
        }
    }

    @Test
    fun blockedAnalysisIgnoresOldDetailEventsAndInvalidPeriods() = runBlocking {
        val zone = TimeZone.currentSystemDefault()
        val today = Clock.System.now().toLocalDateTime(zone).date
        val todayMs = today.atStartOfDayIn(zone).toEpochMilliseconds() + 3_600_000
        val earlierMs = today.minus(3, DateTimeUnit.MONTH).atStartOfDayIn(zone).toEpochMilliseconds() + 3_600_000
        repository.ingest("bank", "today", "消费56元", todayMs)
        repository.ingest("bank", "earlier", "消费27元", earlierMs)
        val ledger = repository.cachedSnapshot()!!
        val expectedDay = projectLedger(LedgerSelection(anchor = today), ledger, zone)
        val expectedAnalysisMonth = projectLedger(
            LedgerSelection(tab = LedgerTab.ANALYSIS, analysis = LedgerPeriod.MONTH, anchor = today),
            ledger,
            zone,
        )
        val expectedAnalysisQuarter = projectLedger(
            LedgerSelection(tab = LedgerTab.ANALYSIS, analysis = LedgerPeriod.QUARTER, anchor = today),
            ledger,
            zone,
        )
        val initialComputed = CompletableDeferred<Unit>()
        val analysisEntered = CompletableDeferred<Unit>()
        val releaseAnalysis = CompletableDeferred<Unit>()
        val projector: suspend (LedgerSelection, LedgerState) -> LedgerProjection = { selection, state ->
            if (selection.tab == LedgerTab.DETAIL) {
                projectLedger(selection, state, zone).also {
                    if (!initialComputed.isCompleted) initialComputed.complete(Unit)
                }
            } else {
                if (selection.analysis == LedgerPeriod.MONTH) {
                    if (!analysisEntered.isCompleted) analysisEntered.complete(Unit)
                    withContext(NonCancellable) { releaseAnalysis.await() }
                }
                projectLedger(selection, state, zone)
            }
        }
        val states = mutableListOf<LedgerUiState>()
        val viewModel = LedgerViewModel(
            repository, service, phone,
            computeDispatcher = Dispatchers.Unconfined,
            projector = projector,
        )
        val collector = launch(Dispatchers.Unconfined) { viewModel.state.collect { states += it } }
        try {
            withTimeout(3_000) { initialComputed.await() }
            val first = withTimeout(3_000) { viewModel.state.first { it.loaded && it.tab == LedgerTab.DETAIL } }
            val initialAnchor = first.anchor
            assertEquals(expectedDay.totals, first.totals)

            viewModel.selectTab(LedgerTab.ANALYSIS)
            withTimeout(3_000) { analysisEntered.await() }
            assertEquals(LedgerTab.DETAIL, viewModel.state.value.tab,
                "the old rendered tab stays visible while the new projection is blocked")
            // Events emitted from the still-rendered Detail bar must not mutate the pending Analysis target.
            viewModel.selectPeriod(LedgerTab.DETAIL, LedgerPeriod.WEEK)
            viewModel.selectPeriod(LedgerTab.DETAIL, LedgerPeriod.MONTH)
            viewModel.shift(LedgerTab.DETAIL, -1)
            // Invalid analysis periods are rejected even when the source tab matches the pending target.
            viewModel.selectPeriod(LedgerTab.ANALYSIS, LedgerPeriod.WEEK)
            releaseAnalysis.complete(Unit)

            val applied = withTimeout(3_000) {
                viewModel.state.first { it.tab == LedgerTab.ANALYSIS && it.loaded }
            }
            assertEquals(LedgerPeriod.MONTH, applied.analysis)
            assertEquals(LedgerPeriod.DAY, applied.detail)
            assertEquals(initialAnchor, applied.anchor)
            assertEquals(expectedAnalysisMonth.totals, applied.totals)
            assertTrue(states.none { it.tab == LedgerTab.ANALYSIS && it.analysis != LedgerPeriod.MONTH },
                "stale Detail events must not leak into the Analysis projection")

            viewModel.selectPeriod(LedgerTab.ANALYSIS, LedgerPeriod.QUARTER)
            val quarter = withTimeout(3_000) {
                viewModel.state.first { it.tab == LedgerTab.ANALYSIS && it.analysis == LedgerPeriod.QUARTER }
            }
            assertEquals(expectedAnalysisQuarter.totals, quarter.totals)
        } finally {
            collector.cancel()
            viewModel.viewModelScope.cancel()
        }
    }

    @Test
    fun ledgerPeriodBarCarriesItsRenderedTabWithEachEvent() {
        val screen = java.io.File("src/main/kotlin/com/dailysatori/ui/feature/ledger/LedgerScreen.kt").readText()

        assertTrue(screen.contains("onPeriod: (LedgerTab, LedgerPeriod) -> Unit"))
        assertTrue(screen.contains("onShift: (LedgerTab, Int) -> Unit"))
        assertTrue(screen.contains("onPeriod(state.tab, period)"))
        assertTrue(screen.contains("onShift(state.tab, -1)"))
        assertTrue(screen.contains("onShift(state.tab, 1)"))
    }

    @Test
    fun hotReentryUsesCachedProjectionOnFirstFrame() = runBlocking {
        val zone = TimeZone.currentSystemDefault()
        val today = Clock.System.now().toLocalDateTime(zone).date
        val todayMs = today.atStartOfDayIn(zone).toEpochMilliseconds() + 3_600_000
        repository.ingest("bank", "today", "消费56元", todayMs)
        val ledger = repository.cachedSnapshot()!!
        val expected = projectLedger(LedgerSelection(anchor = today), ledger, zone)
        val first = LedgerViewModel(
            repository, service, phone,
            computeDispatcher = Dispatchers.Unconfined,
            projector = { selection, state -> projectLedger(selection, state, zone) },
        )
        try {
            val loaded = withTimeout(3_000) { first.state.first { it.loaded } }
            assertEquals(expected.totals, loaded.totals)
        } finally {
            first.viewModelScope.cancel()
        }

        val queued = StandardTestDispatcher()
        val reentered = LedgerViewModel(
            repository, service, phone,
            computeDispatcher = queued,
            projector = { _, _ -> error("cached projection must serve the first frame") },
        )
        try {
            val instant = reentered.state.value
            assertTrue(instant.loaded)
            assertEquals(today, instant.anchor)
            assertEquals(expected.totals, instant.totals)
        } finally {
            reentered.viewModelScope.cancel()
        }
    }
}
