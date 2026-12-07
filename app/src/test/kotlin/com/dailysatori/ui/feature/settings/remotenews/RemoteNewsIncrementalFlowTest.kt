package com.dailysatori.ui.feature.settings.remotenews

import com.dailysatori.core.task.remoteArticleSyncOutcome
import com.dailysatori.service.asynctask.AsyncTaskExecutionResult
import com.dailysatori.service.remotenews.RemoteFeedPagingMode
import com.dailysatori.service.remotenews.RemoteFeedSyncState
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The incremental catch-up is a different fact from the first-import walk: its stored state decides
 * whether the detail offers "continue", says it is blocked, and how a task run ends.
 */
class RemoteNewsIncrementalFlowTest {
    @Test
    fun anOpenGapCanContinueAndAStoredBlockCannot() {
        val open = remoteNewsIncrementalUi(
            RemoteFeedSyncState(mode = RemoteFeedPagingMode.PAGED, gapOpen = true, scanPages = 3),
        )
        val blocked = remoteNewsIncrementalUi(
            RemoteFeedSyncState(
                mode = RemoteFeedPagingMode.PAGED,
                gapOpen = true,
                blocked = true,
                scanPages = 2,
                blockedReason = "订阅文档超过本轮可读取的大小上限，已停止",
            ),
        )
        val idle = remoteNewsIncrementalUi(RemoteFeedSyncState())
        val absent = remoteNewsIncrementalUi(null)

        assertTrue(open.pending)
        assertFalse(open.blocked)
        assertEquals(3, open.pagesRead)
        assertTrue(open.visible)

        assertFalse(blocked.pending, "a blocked gap never advertises a continuation")
        assertTrue(blocked.blocked)
        assertTrue(blocked.reason.isNotBlank())
        assertTrue(blocked.visible)

        assertFalse(idle.visible, "no stored gap is not an unfinished catch-up")
        assertFalse(absent.visible)
    }

    @Test
    fun aRunThatCanContinueIsNotReportedAsAFailure() {
        val result = remoteArticleSyncOutcome(
            successfulSources = 1,
            failures = emptyList(),
            resultJson = "{}",
            retryable = false,
            permanentSources = 0,
        )

        assertEquals(AsyncTaskExecutionResult.Success("{}"), result)
    }

    @Test
    fun aStoredBlockEndsTheRunAsAFailureWithItsReason() {
        val result = remoteArticleSyncOutcome(
            successfulSources = 1,
            failures = listOf("示例: 订阅文档超过单页读取上限（4000000 字节），无法继续补全"),
            resultJson = "{}",
            retryable = false,
            permanentSources = 1,
        )

        assertTrue(result is AsyncTaskExecutionResult.PermanentFailure, "a partial run is never a clean success")
        val message = (result as AsyncTaskExecutionResult.PermanentFailure).message
        assertTrue(message.contains("超过单页读取上限"), "the task keeps the real reason: " + message)
        assertTrue(message.contains("已停止自动继续"))
    }

    @Test
    fun aTransientHistoryFailureKeepsItsBoundedRetry() {
        val result = remoteArticleSyncOutcome(
            successfulSources = 0,
            failures = listOf("示例: 读取订阅超时"),
            resultJson = "{}",
            retryable = true,
            forceRetry = true,
            permanentSources = 0,
        )

        assertTrue(result is AsyncTaskExecutionResult.RetryableFailure, "a timeout is retried, not blocked")
    }
}
