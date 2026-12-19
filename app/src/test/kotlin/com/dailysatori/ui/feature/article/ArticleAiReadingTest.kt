package com.dailysatori.ui.feature.article

import com.dailysatori.data.repository.ArticleAiView
import com.dailysatori.service.articleai.ArticleAiMode
import com.dailysatori.service.articleai.ArticleBodyKind
import com.dailysatori.service.articleai.ArticleLanguage
import kotlin.test.*

class ArticleAiReadingTest {
    @Test fun markdownAnchorsDoNotCutCompoundBlocksOrLoseReferences() {
        val paragraphs = listOf(
            "a hard break  \nfollowed by a soft\nline break",
            "~~~kotlin\nval a = 1\n\nval b = 2\n~~~",
            "3. first item\n\n   second paragraph of the same item\n4. next item",
            "> first quote paragraph\n>\n> second quote paragraph",
            "| A | B |\n| --- | --- |\n| C | D |",
            "![Garden](https://example.invalid/garden.png)",
            "[Source][report]\n\n[report]: https://example.invalid/report",
        )
        val markdown = paragraphs.joinToString("\n\n")
        val blocks = articleReaderBlocks(markdown)
        assertEquals(markdown, blocks.parts.joinToString(""))
        assertEquals(paragraphs, blocks.parts.map(String::trimEnd))
        assertEquals("[report]: https://example.invalid/report\n\n", blocks.references)
    }

    @Test fun pauseReasonsAreActionableAndUnexpectedCodesUseANeutralLabel() {
        assertEquals("paused_configuration", articleAiPauseKey("configuration"))
        assertEquals("paused_auth", articleAiPauseKey("http_401"))
        assertEquals("paused_auth", articleAiPauseKey("http_403"))
        assertEquals("paused_billing", articleAiPauseKey("http_402"))
        assertEquals("paused_rate", articleAiPauseKey("http_429"))
        assertEquals("queue_paused", articleAiPauseKey("unknown"))
    }

    @Test fun retryUsesSavedBodyAndOnlyForRecoverableFailures() {
        val events = mutableListOf<String>()
        val process: () -> Unit = { events += "fill missing" }
        val retranslate: () -> Unit = { events += "replace translation" }
        assertNotNull(savedReadingRetry("retry_saved_summary", process, retranslate)).invoke()
        assertNotNull(savedReadingRetry("retranslation_failed", process, retranslate)).invoke()
        for (key in listOf("paused_auth", "paused_rate", "fetch_failed")) {
            assertNull(savedReadingRetry(key, process, retranslate))
        }
        assertNull(savedReadingRetry("retry_saved_translation", null, null))
        // A local article paused for missing configuration retries from its saved body after a restart.
        assertNotNull(savedReadingRetry("paused_configuration", process, retranslate)).invoke()
        assertEquals(listOf("fill missing", "replace translation", "fill missing"), events)

    }

    @Test fun introductionTranslationDoesNotStandInForFullBodyTranslation() {
        val introduction = ArticleAiView(ArticleBodyKind.MISSING, ArticleLanguage.UNCERTAIN, 0, null, null,
            false, false, false, "succeeded", ArticleAiMode.TRANSLATION, null, "", excerptTranslation = "中文简介")
        assertEquals("中文简介", introduction.sheetTranslation())
        assertNull(introduction.copy(kind = ArticleBodyKind.BODY).sheetTranslation())
    }

    @Test fun missingTranslatedTitleUsesTheCurrentTranslateButton() {
        val translated = ArticleAiView(ArticleBodyKind.BODY, ArticleLanguage.FOREIGN, 20, null, "译文",
            false, false, false, "succeeded", ArticleAiMode.TRANSLATION, null, "", shortBody = true)
        assertFalse(translated.canRequestReading())
        assertTrue(translated.copy(titleMissing = true).canRequestReading())
        val sourceSummary = translated.copy(kind = ArticleBodyKind.SOURCE_SUMMARY, translation = null,
            titleMissing = false)
        assertTrue(sourceSummary.canRequestReading(), "来源摘要仍需手动处理入口")
    }

    @Test fun bodyAndSummaryRetainTheirOwnReadingNotes() {
        val loading = ArticleAiView(ArticleBodyKind.BODY, ArticleLanguage.FOREIGN, 20, null, null,
            false, false, false, "running", null, null, "")
        val completed = loading.copy(summary = "摘要", translation = "译文", translationPartial = true, jobState = "succeeded")
        assertTrue(loading.canRequestReading())
        assertEquals(emptyList(), articleReadingNotes(completed, ArticleReadMode.ORIGINAL))
        assertEquals(listOf("ai_translation", "partial"), articleReadingNotes(completed, ArticleReadMode.TRANSLATION))
        assertEquals(listOf("source_summary"), articleReadingNotes(completed.copy(sourceSummary = true), ArticleReadMode.SUMMARY))
    }
}
