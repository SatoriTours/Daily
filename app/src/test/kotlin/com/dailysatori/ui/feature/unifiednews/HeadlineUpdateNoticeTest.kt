package com.dailysatori.ui.feature.unifiednews

import com.dailysatori.data.repository.HomeHeadlineSnapshot
import com.dailysatori.shared.db.Unified_news_source
import com.dailysatori.shared.db.Unified_news_summary
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toInstant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class HeadlineUpdateNoticeTest {
    private fun summary(
        id: Long = 1,
        content: String = "第一版正文",
        status: String = "success",
        updatedAt: Long = 100L,
        generatedAt: Long? = 100L,
    ) = Unified_news_summary(
        id, "2026-12-18", "daily", 0L, 9_999L, "标题", content,
        status, null, null, generatedAt, updatedAt, updatedAt,
    )

    private fun source(id: Long, ref: String, url: String = "https://example.test/$ref", summaryId: Long = 1) =
        Unified_news_source(id, summaryId, ref, "remote_article", 1, null, url, "来源$ref", "正文$ref", null)

    private fun snap(summary: Unified_news_summary?, sources: List<Unified_news_source> = emptyList()) =
        HomeHeadlineSnapshot(readable = summary, visible = summary, sources = sources)

    @Test fun firstLoadDuplicateAndDeletionAreDistinct() {
        val first = summary()
        val loaded = UnifiedNewsState(headlineReadingAwayFromTop = true)
            .withHomeHeadlineSnapshot(snap(first))
        assertEquals(first, loaded.displayedHeadline)
        assertNull(loaded.pendingHeadline)

        val duplicate = loaded.withHomeHeadlineSnapshot(snap(first.copy(updated_at = 200L, generated_at = 200L)))
        assertNull(duplicate.pendingHeadline)
        assertEquals(first.content, duplicate.displayedHeadline?.content)

        val sourceFailed = loaded.withHomeHeadlineSnapshot(
            HomeHeadlineSnapshot(readable = first.copy(content = "新正文 [R1]"), visible = first.copy(content = "新正文 [R1]"), sources = emptyList(), sourceUnavailable = true),
        )
        assertEquals(first, sourceFailed.displayedHeadline)
        assertNull(sourceFailed.pendingHeadline)
        assertTrue(sourceFailed.citationReadFailed)

        val deleted = loaded.withHomeHeadlineSnapshot(snap(null))
        assertNull(deleted.displayedHeadline)
        assertNull(deleted.pendingHeadline)
        assertEquals(emptyList(), deleted.displayedHeadlineSources)
    }

    @Test fun sameIdRewriteAndCitationReadinessUseMatchingSnapshotPair() {
        val old = summary(content = "旧正文 [R1]")
        val oldSource = source(1, "R1", "https://old.test/r1")
        val state = UnifiedNewsState(headlineReadingAwayFromTop = true, displayedHeadline = old,
            displayedHeadlineSources = listOf(oldSource), summaries = listOf(old), lastSuccessfulSummary = old)
        val newBody = summary(content = "新正文 [R1]", updatedAt = 200L, generatedAt = 200L)

        val bodyOnly = state.withHomeHeadlineSnapshot(snap(newBody, listOf(oldSource)))
        assertEquals(old, bodyOnly.displayedHeadline)
        assertEquals(listOf(oldSource), bodyOnly.displayedHeadlineSources)
        assertNull(bodyOnly.pendingHeadline)

        val newSource = source(2, "R1", "https://new.test/r1")
        val paired = bodyOnly.withHomeHeadlineSnapshot(snap(newBody, listOf(newSource)))
        assertEquals(old, paired.displayedHeadline)
        assertEquals(listOf(oldSource), paired.displayedHeadlineSources)
        assertEquals(newBody, paired.pendingHeadline)
        assertEquals(listOf(newSource), paired.pendingHeadlineSources)

        val adopted = paired.applyPendingHeadline()
        assertEquals(newBody, adopted.displayedHeadline)
        assertEquals(listOf(newSource), adopted.displayedHeadlineSources)
        assertEquals("https://new.test/r1", headlineCitationSource(adopted.displayedHeadlineSources, "R1")?.source_url)
        assertNull(adopted.pendingHeadline)
    }

    @Test fun sourcesFirstDoesNotReplaceOldBodySourcesAndIntentionalNoCitationsIsReady() {
        val old = summary(content = "旧正文 [R1]")
        val oldSource = source(1, "R1", "https://old.test/r1")
        val newSource = source(2, "R1", "https://new.test/r1")
        val state = UnifiedNewsState(headlineReadingAwayFromTop = true, displayedHeadline = old,
            displayedHeadlineSources = listOf(oldSource), summaries = listOf(old), lastSuccessfulSummary = old)
        val sourceFirst = state.withHomeHeadlineSnapshot(snap(old, listOf(newSource)))
        assertEquals(old, sourceFirst.displayedHeadline)
        assertEquals(listOf(oldSource), sourceFirst.displayedHeadlineSources)
        assertNull(sourceFirst.pendingHeadline)

        val plain = summary(content = "没有引用的正文", updatedAt = 300L, generatedAt = 300L)
        val intentional = state.withHomeHeadlineSnapshot(snap(plain, emptyList()))
        assertEquals(plain, intentional.pendingHeadline)
        assertEquals(emptyList(), intentional.pendingHeadlineSources)
    }

    @Test fun everyRequiredCitationRefKeyMustExistBeforeNewBodyIsReady() {
        val old = summary(content = "旧正文 [R1][R2]")
        val oldSources = listOf(source(1, "R1", "https://old.test/r1"), source(2, "R2", "https://old.test/r2"))
        val state = UnifiedNewsState(headlineReadingAwayFromTop = true, displayedHeadline = old,
            displayedHeadlineSources = oldSources, summaries = listOf(old), lastSuccessfulSummary = old)
        val newBody = summary(content = "新正文 [R1][R2]", updatedAt = 200L, generatedAt = 200L)
        val onlyR1 = listOf(source(3, "R1", "https://new.test/r1"))
        assertNull(state.withHomeHeadlineSnapshot(snap(newBody, onlyR1)).pendingHeadline)
        val both = onlyR1 + source(4, "R2", "https://new.test/r2")
        val ready = state.withHomeHeadlineSnapshot(snap(newBody, both))
        assertEquals(newBody, ready.pendingHeadline)
        assertEquals(both, ready.pendingHeadlineSources)
    }

    @Test fun consecutiveRewritesCoalesceAndSearchDoesNotConsumePending() {
        val old = summary(content = "旧正文 [R1]")
        val oldSource = source(1, "R1", "https://old.test/r1")
        val state = UnifiedNewsState(headlineReadingAwayFromTop = true, displayedHeadline = old,
            displayedHeadlineSources = listOf(oldSource), summaries = listOf(old), lastSuccessfulSummary = old)
        val second = summary(content = "第二版 [R1]", updatedAt = 200L, generatedAt = 200L)
        val third = summary(content = "第三版 [R1]", updatedAt = 300L, generatedAt = 300L)
        val updated = state
            .withHomeHeadlineSnapshot(snap(second, listOf(source(2, "R1", "https://v2.test/r1"))))
            .withHomeHeadlineSnapshot(snap(third, listOf(source(3, "R1", "https://v3.test/r3"))))
        assertEquals(old, updated.displayedHeadline)
        assertEquals(third, updated.pendingHeadline)
        assertEquals("https://v3.test/r3", updated.pendingHeadlineSources.single().source_url)

        val searched = updated.copy(searchQuery = "needle").withHeadlineReadingAwayFromTop(false)
        assertEquals(third, searched.pendingHeadline)
        assertEquals(old, searched.displayedHeadline)
        val backTop = updated.withHeadlineReadingAwayFromTop(false)
        assertEquals(third, backTop.displayedHeadline)
        assertNull(backTop.pendingHeadline)
    }

    @Test fun updatedTimeShowsTodayTimeAndCrossDayDateWithoutFabricatingMissingTimestamp() {
        val zone = TimeZone.UTC
        val now = LocalDateTime(2026, 12, 18, 14, 0).toInstant(zone).toEpochMilliseconds()
        val today = LocalDateTime(2026, 12, 18, 13, 32).toInstant(zone).toEpochMilliseconds()
        val previousDay = LocalDateTime(2026, 12, 17, 13, 32).toInstant(zone).toEpochMilliseconds()
        val same = assertNotNull(headlineUpdatedLabel(today, now, zone))
        assertTrue(same.sameDay)
        assertEquals("13:32", same.clock)
        val past = assertNotNull(headlineUpdatedLabel(previousDay, now, zone))
        assertFalse(past.sameDay)
        assertEquals("12-17 13:32", past.dateClock)
        assertNull(headlineUpdatedLabel(null, now, zone))
        assertNull(headlineUpdatedLabel(0L, now, zone))
    }
}
