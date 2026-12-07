package com.dailysatori.ui.feature.settings.remotenews

import com.dailysatori.core.task.RemoteArticleSyncFollowUp
import com.dailysatori.core.task.remoteArticleSyncFollowUp
import com.dailysatori.service.asynctask.AsyncTaskExecutionResult
import com.dailysatori.service.remotenews.RemoteFeedPagingMode
import com.dailysatori.service.remotenews.RemoteFeedSyncState
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Continuation belongs to one source: a disabled or non-pulling source offers nothing, and one blocked
 * source never stops another source's next bounded round.
 */
class RemoteNewsPerSourceContinuationTest {
    @Test
    fun aDisabledSourceKeepsItsStoredCursorButOffersNoAction() {
        val stored = RemoteFeedSyncState(
            mode = RemoteFeedPagingMode.PAGED,
            gapOpen = true,
            scanPages = 3,
            cursorUrl = "https://feed.test/page3",
        )

        val ui = remoteNewsIncrementalUi(stored)

        assertTrue(ui.pending, "the stored cursor is still there")
        assertEquals(3, ui.pagesRead)
        assertEquals(
            false,
            remoteNewsIncrementalContinuable(ui, sourceEnabled = false, currentSide = true),
            "a disabled source must not offer a continue action",
        )
        assertFalse(remoteNewsIncrementalContinuable(ui, sourceEnabled = false, currentSide = false))
        assertTrue(remoteNewsIncrementalContinuable(ui, sourceEnabled = true, currentSide = true))
        assertFalse(
            remoteNewsIncrementalContinuable(RemoteNewsIncrementalUi(blocked = true), true, true),
            "a terminated source is not continuable",
        )
    }

    @Test
    fun oneBlockedSourceNeverStopsAnotherSourcesNextRound() {
        val followUp = remoteArticleSyncFollowUp(
            mode = "batch",
            sourceId = null,
            continuations = listOf(7L, 9L),
            outcome = AsyncTaskExecutionResult.PermanentFailure("remote_article_sync_partial", "source 7 blocked"),
            delayMillis = 2_000L,
        )

        assertEquals(RemoteArticleSyncFollowUp.Enqueue(listOf(7L, 9L)), followUp)

        assertEquals(
            RemoteArticleSyncFollowUp.None,
            remoteArticleSyncFollowUp(
                mode = "history",
                sourceId = 7L,
                continuations = emptyList(),
                outcome = AsyncTaskExecutionResult.PermanentFailure("remote_article_sync_partial", "blocked"),
                delayMillis = 2_000L,
            ),
            "a terminated walk is not yielded again",
        )
        assertEquals(
            RemoteArticleSyncFollowUp.Yield(2_000L),
            remoteArticleSyncFollowUp(
                mode = "history",
                sourceId = 9L,
                continuations = listOf(9L),
                outcome = AsyncTaskExecutionResult.Success("{}"),
                delayMillis = 2_000L,
            ),
        )
    }
}
