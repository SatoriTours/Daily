package com.dailysatori.ui.feature.settings.remotenews

import com.dailysatori.service.remotenews.RemoteFeedHistoryState
import com.dailysatori.service.remotenews.RemoteFeedHistoryStatus
import com.dailysatori.service.remotenews.RemoteFeedHistoryStrategy
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class RemoteNewsHistorySettingsTest {
    @Test
    fun missingWalkNeverClaimsAFinishedRange() {
        val ui = remoteNewsHistoryUi(null)

        assertEquals(RemoteFeedHistoryStatus.OFF, ui.status)
        assertEquals("未补全历史", remoteNewsHistoryStatusText(ui))
        assertEquals("", remoteNewsHistoryProgressText(ui))
        assertNull(remoteNewsHistoryErrorText(ui))
    }

    @Test
    fun runningWalkShowsImportedCountAndPagesWithoutUnknownPercentage() {
        val ui = remoteNewsHistoryUi(
            RemoteFeedHistoryState(
                strategy = RemoteFeedHistoryStrategy.ALL_HISTORY,
                status = RemoteFeedHistoryStatus.RUNNING,
                importedCount = 1234,
                targetCount = 0,
                pagesRead = 12,
            ),
        )

        assertEquals("补全中", remoteNewsHistoryStatusText(ui))
        assertEquals("累计已新增 1234 篇 · 已读 12 页 · 历史未补全", remoteNewsHistoryProgressText(ui))
        assertTrue(!remoteNewsHistoryProgressText(ui).contains("%"))
    }

    @Test
    fun windowedWalkNeverClaimsFullHistory() {
        val windowed = remoteNewsHistoryUi(
            RemoteFeedHistoryState(
                strategy = RemoteFeedHistoryStrategy.ALL_HISTORY,
                status = RemoteFeedHistoryStatus.COMPLETE_WINDOW,
                importedCount = 30,
                pagesRead = 1,
            ),
        )
        val full = remoteNewsHistoryUi(
            RemoteFeedHistoryState(
                strategy = RemoteFeedHistoryStrategy.ALL_HISTORY,
                status = RemoteFeedHistoryStatus.COMPLETE,
                importedCount = 812,
                pagesRead = 20,
            ),
        )
        val window = remoteNewsHistoryUi(
            RemoteFeedHistoryState(
                strategy = RemoteFeedHistoryStrategy.LATEST_500,
                status = RemoteFeedHistoryStatus.COMPLETE,
                importedCount = 500,
                targetCount = 500,
                pagesRead = 11,
            ),
        )

        assertEquals("仅近期窗口", remoteNewsHistoryStatusText(windowed))
        assertEquals("全部历史已导入", remoteNewsHistoryStatusText(full))
        assertEquals("最近 500 条已导入", remoteNewsHistoryStatusText(window))
        assertEquals("累计已新增 500/500 篇 · 已读 11 页", remoteNewsHistoryProgressText(window),
            "a finished walk must not claim missing history")
    }

    @Test
    fun failureAndBlockedReasonsAreShown() {
        val failed = remoteNewsHistoryUi(
            RemoteFeedHistoryState(
                status = RemoteFeedHistoryStatus.RUNNING,
                importedCount = 42,
                pagesRead = 3,
                lastError = "读取失败：HTTP 503",
            ),
        )
        val blocked = remoteNewsHistoryUi(
            RemoteFeedHistoryState(
                status = RemoteFeedHistoryStatus.BLOCKED,
                blockedReason = "历史分页出现循环，已停止",
            ),
        )

        assertEquals("读取失败：HTTP 503", remoteNewsHistoryErrorText(failed))
        assertEquals("补全受阻", remoteNewsHistoryStatusText(blocked))
        assertEquals("历史分页出现循环，已停止", remoteNewsHistoryErrorText(blocked))
        assertEquals(RemoteNewsHistoryAction.RESUME, remoteNewsHistoryAction(blocked, sourceEnabled = true))
    }

    @Test
    fun actionsFollowWalkLifecycle() {
        assertEquals(RemoteNewsHistoryAction.START, remoteNewsHistoryAction(null, sourceEnabled = true))
        assertEquals(
            RemoteNewsHistoryAction.PAUSE,
            remoteNewsHistoryAction(remoteNewsHistoryUi(RemoteFeedHistoryState(status = RemoteFeedHistoryStatus.RUNNING)), true),
        )
        assertEquals(
            RemoteNewsHistoryAction.PAUSE,
            remoteNewsHistoryAction(remoteNewsHistoryUi(RemoteFeedHistoryState(status = RemoteFeedHistoryStatus.PENDING)), true),
        )
        assertEquals(
            RemoteNewsHistoryAction.RESUME,
            remoteNewsHistoryAction(remoteNewsHistoryUi(RemoteFeedHistoryState(status = RemoteFeedHistoryStatus.PAUSED)), true),
        )
        assertEquals(
            RemoteNewsHistoryAction.START,
            remoteNewsHistoryAction(
                remoteNewsHistoryUi(
                    RemoteFeedHistoryState(
                        status = RemoteFeedHistoryStatus.COMPLETE,
                        strategy = RemoteFeedHistoryStrategy.LATEST_500,
                    ),
                ),
                sourceEnabled = true,
            ),
        )
        // A disabled subscription offers no new download, but an open walk must still be pausable.
        assertEquals(RemoteNewsHistoryAction.NONE, remoteNewsHistoryAction(null, sourceEnabled = false))
        assertEquals(
            RemoteNewsHistoryAction.PAUSE,
            remoteNewsHistoryAction(remoteNewsHistoryUi(RemoteFeedHistoryState(status = RemoteFeedHistoryStatus.RUNNING)), false),
        )

        assertEquals("补全历史", remoteNewsHistoryActionLabel(RemoteNewsHistoryAction.START, null))
        assertEquals(
            "重新补全历史",
            remoteNewsHistoryActionLabel(
                RemoteNewsHistoryAction.START,
                remoteNewsHistoryUi(RemoteFeedHistoryState(status = RemoteFeedHistoryStatus.COMPLETE)),
            ),
        )
        assertEquals("暂停补全", remoteNewsHistoryActionLabel(RemoteNewsHistoryAction.PAUSE, null))
        assertEquals("继续补全历史", remoteNewsHistoryActionLabel(RemoteNewsHistoryAction.RESUME, null))
        assertEquals("", remoteNewsHistoryActionLabel(RemoteNewsHistoryAction.NONE, null))
        // New articles and older history are two different actions, and never share a label.
        assertEquals("同步最新", remoteNewsSyncActionLabel(null))
        assertEquals("暂停补全", remoteNewsHistoryActionLabel(RemoteNewsHistoryAction.PAUSE, null))
    }

    @Test
    fun aStoppedWalkSaysWhatIsSavedAndWhatIsStillMissing() {
        val blocked = remoteNewsHistoryUi(
            RemoteFeedHistoryState(
                status = RemoteFeedHistoryStatus.BLOCKED,
                importedCount = 197,
                pagesRead = 4,
                blockedReason = "链结束仍未到达已确认边界",
            ),
        )
        val oversize = remoteNewsHistoryUi(
            RemoteFeedHistoryState(
                status = RemoteFeedHistoryStatus.OVERSIZE,
                importedCount = 40,
                pagesRead = 1,
                blockedReason = "该文档超过单页读取上限（3500 字节），无法继续补全",
            ),
        )

        assertEquals("累计已新增 197 篇 · 已读 4 页 · 历史未补全", remoteNewsHistoryProgressText(blocked))
        assertEquals("补全受阻", remoteNewsHistoryStatusText(blocked))
        // A document above the ceiling can never load, so no continuation is offered for it.
        assertEquals(RemoteNewsHistoryAction.NONE, remoteNewsHistoryAction(oversize, sourceEnabled = true))
        assertEquals("单页超出上限", remoteNewsHistoryStatusText(oversize))
        assertEquals("该文档超过单页读取上限（3500 字节），无法继续补全", remoteNewsHistoryErrorText(oversize))
        // A blocked walk that can still make progress keeps its explicit continuation.
        assertEquals(RemoteNewsHistoryAction.RESUME, remoteNewsHistoryAction(blocked, sourceEnabled = true))
    }

    @Test
    fun theCardKeepsItsCountsAndFoldsTheTechnicalReason() {
        val screen = settingsScreenSource()

        assertTrue(screen.contains("RemoteNewsHistoryLine(historyUi)"), "counts stay on the card")
        assertTrue(screen.contains("RemoteNewsHistoryDetails(reason)"), "the reason moves into a details block")
        assertTrue(screen.contains("\"技术详情\""), "the folded label is visible")
        assertTrue(screen.contains("remoteNewsSyncActionLabel(syncWork)"), "one primary sync action remains")
        assertFalse(screen.contains("\"同步状态\" to"), "the status pill is not repeated as a detail row")
    }

    @Test
    fun firstImportRangeIsExplicitForNewSourcesOnly() {
        assertEquals("全部历史", remoteNewsHistoryRangeText(RemoteFeedHistoryStrategy.ALL_HISTORY))
        assertEquals("最近 500 条", remoteNewsHistoryRangeText(RemoteFeedHistoryStrategy.LATEST_500))
        assertEquals(RemoteFeedHistoryStrategy.ALL_HISTORY, RemoteNewsSettingsState().editor.historyStrategy)
        assertEquals(RemoteFeedHistoryStrategy.ALL_HISTORY, RemoteNewsDraft().historyStrategy)

        val viewModel = settingsViewModelSource()
        // The first-import range is written with the new subscription, never re-applied on edit.
        assertTrue(viewModel.contains("sourceRepo.saveModeChecked("))
        assertTrue(viewModel.contains("historyRepo.start(id, RemoteFeedHistoryStrategy.ALL_HISTORY"))
        assertTrue(viewModel.contains("historyRepo.pause(id, nowMillis())"))
        assertTrue(viewModel.contains("historyRepo.resume(id, nowMillis())"))
    }

    @Test
    fun screenWiresHistoryStateAndActionsIntoExistingCards() {
        val screen = settingsScreenSource()

        assertTrue(screen.contains("historyUi = sync.historyBySourceId[source.id]"))
        assertTrue(screen.contains("onStartHistory = { viewModel.startHistory(source.id) }"))
        assertTrue(screen.contains("onPauseHistory = { viewModel.pauseHistory(source.id) }"))
        assertTrue(screen.contains("onResumeHistory = { viewModel.resumeHistory(source.id) }"))
        assertTrue(screen.contains("RemoteNewsHistoryLine(historyUi)"))
        assertTrue(screen.contains("remoteNewsHistoryStatusText(ui)"))
        assertTrue(screen.contains("remoteNewsHistoryErrorText(historyUi)"))
        assertTrue(screen.contains("viewModel.updateHistoryStrategy(strategy)"))
    }

    private fun settingsViewModelSource(): String =
        File("src/main/kotlin/com/dailysatori/ui/feature/settings/remotenews/RemoteNewsSettingsViewModel.kt").readText()

    private fun settingsScreenSource(): String =
        File("src/main/kotlin/com/dailysatori/ui/feature/settings/remotenews/RemoteNewsSettingsScreen.kt").readText()
}
