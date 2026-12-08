package com.dailysatori.ui.feature.settings.taskcenter

import android.app.Application
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import com.dailysatori.service.asynctask.AsyncTaskListItem
import com.dailysatori.ui.theme.DailySatoriTheme
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * One real row renders the three user-visible places: status pill, body and next-round metadata.
 * A normal yield must read "waiting for the next round" everywhere; a real failure keeps retry wording.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class, qualifiers = "zh-rCN-w360dp-h800dp-xhdpi")
class TaskCenterTaskRowYieldTest {
    @get:Rule
    val compose = createComposeRule()

    private fun task(errorCode: String, errorMessage: String) = AsyncTaskListItem(
        id = 42,
        type = "article_ai",
        status = "retrying",
        progressCurrent = 0,
        progressTotal = 0,
        progressMessage = "",
        checkpointJson = "",
        createdAt = 1_700_000_000_000,
        startedAt = 1_700_000_000_000,
        finishedAt = null,
        updatedAt = 1_700_000_005_000,
        lastErrorMessage = errorMessage,
        runAfterMs = 1_700_000_060_000,
        attemptCount = 1,
        payloadJson = "{}",
        lastErrorCode = errorCode,
    )

    private fun show(item: AsyncTaskListItem) {
        compose.setContent {
            DailySatoriTheme(darkTheme = false) {
                TaskCenterTaskRow(task = item, title = "文章", onOpen = {})
            }
        }
    }

    @Test
    fun aNormalYieldSaysWaitingForTheNextRoundInPillBodyAndMeta() {
        show(task(errorCode = "", errorMessage = ""))
        compose.onNodeWithText("等待下一轮").assertIsDisplayed()
        compose.onNodeWithText("已让出调度，等待下一轮").assertIsDisplayed()
        compose.onNodeWithText("下一轮", substring = true).assertIsDisplayed()
        compose.onNodeWithText("预计最早重试", substring = true).assertDoesNotExist()
    }

    private fun showQueue(activity: com.dailysatori.data.repository.ArticleAiActivity) {
        compose.setContent {
            DailySatoriTheme(darkTheme = false) {
                TaskCenterArticleQueueCard(
                    item = ArticleQueueItem(activity, articleQueuePhase(activity, 1_700_000_000_000)),
                    onManage = {},
                )
            }
        }
    }

    @Test
    fun historyOnlyPauseKeepsOneItemWithoutAnExecutableRound() {
        showQueue(
            com.dailysatori.data.repository.ArticleAiActivity(
                retainedQueued = 2,
                schedulableQueued = 0,
                historyQueued = 2,
            ),
        )
        compose.onNodeWithText("历史队列已暂停").assertIsDisplayed()
        compose.onNodeWithText("保留 2 篇历史作业", substring = true).assertIsDisplayed()
        compose.onNodeWithText("历史补全已关闭", substring = true).assertIsDisplayed()
        compose.onNodeWithText("下一轮", substring = true).assertDoesNotExist()
    }

    @Test
    fun runnableNormalWorkIsNotMarkedPausedByParkedHistory() {
        showQueue(
            com.dailysatori.data.repository.ArticleAiActivity(
                retainedQueued = 3,
                schedulableQueued = 1,
                historyQueued = 2,
                nextAtMs = 1_700_000_060_000,
            ),
        )
        compose.onNodeWithText("可自动调度 1 篇", substring = true).assertIsDisplayed()
        compose.onNodeWithText("另有 2 篇历史已暂停", substring = true).assertIsDisplayed()
        compose.onNodeWithText("历史队列已暂停").assertDoesNotExist()
    }

    private fun showHistory(record: com.dailysatori.data.repository.ArticleAiHistoryRecord) {
        compose.setContent {
            DailySatoriTheme(darkTheme = false) {
                TaskCenterArticleHistoryRow(record = record, onOpen = {})
            }
        }
    }

    @Test
    fun articleHistoryRowShowsTheRealJobStateReasonAndTime() {
        showHistory(
            com.dailysatori.data.repository.ArticleAiHistoryRecord(
                jobId = 1,
                articleId = 100,
                articleTitle = "失败文章",
                state = "failed",
                code = "http_500",
                requests = 2,
                atMs = 1_700_000_000_000,
            ),
        )
        compose.onNodeWithText("失败文章").assertIsDisplayed()
        compose.onNodeWithText("文章 AI").assertIsDisplayed()
        compose.onNodeWithText("失败").assertIsDisplayed()
        compose.onNodeWithText("原因：AI 服务暂时不可用").assertIsDisplayed()
        compose.onNodeWithText("请求 2 次", substring = true).assertIsDisplayed()
    }

    @Test
    fun aSucceededArticleHistoryRowDoesNotClaimAFailureOrUseWakeOnlyState() {
        showHistory(
            com.dailysatori.data.repository.ArticleAiHistoryRecord(
                jobId = 2,
                articleId = 101,
                articleTitle = "完成文章",
                state = "succeeded",
                code = "",
                requests = 1,
                atMs = 1_700_000_000_000,
            ),
        )
        compose.onNodeWithText("完成文章").assertIsDisplayed()
        compose.onNodeWithText("已完成").assertIsDisplayed()
        compose.onNodeWithText("原因：", substring = true).assertDoesNotExist()
    }

    @Test
    fun aRealFailureStillShowsRetryWordingInAllThreePlaces() {
        show(task(errorCode = "timeout", errorMessage = "请求超时"))
        compose.onNodeWithText("等待重试").assertIsDisplayed()
        compose.onNodeWithText("上次执行中断，等待自动重试").assertIsDisplayed()
        compose.onNodeWithText("预计最早重试", substring = true).assertIsDisplayed()
        compose.onNodeWithText("下一轮", substring = true).assertDoesNotExist()
    }
}
