package com.dailysatori.service.articleai

import kotlin.test.*

private val READABLE_PREVIEW = """
Introducing kido, a sub-second macOS micro-VM runtime that runs unmodified Linux binaries on Apple silicon. Each machine boots in well under a second and stays isolated from the host.

kido talks to Apple's Virtualization framework directly instead of shipping a custom hypervisor. A small CLI starts, pauses and snapshots machines, and everything runs locally.

The project is open source, with API documentation and examples at https://github.com/example/kido.
""".trimIndent()

class ArticleAiPolicyTest {
    @Test fun readingPlanUsesBodyLengthAndOnlyRequestsMissingResults() {
        assertNull(analyzeArticleBody("图".repeat(300)).automatic(false))
        assertEquals(ArticleAiMode.SUMMARY, analyzeArticleBody("图".repeat(301)).automatic(false))
        assertEquals(ArticleAiMode.TRANSLATION, analyzeArticleBody("book ".repeat(150)).automatic(false))
        assertEquals(ArticleAiMode.BOTH, analyzeArticleBody("book ".repeat(151)).automatic(false))
        assertEquals(ArticleAiMode.TRANSLATION, analyzeArticleBody("book ".repeat(151)).automatic(true))
    }

    @Test fun charactersAndWordsExcludeMarkupAndCode() {
        val text = "汉".repeat(98) + "，[新闻](https://example.com)！ `a b c`"
        assertEquals(100, analyzeArticleBody(text).units)
        assertNull(analyzeArticleBody(text).automatic(false))
        assertEquals(ArticleAiMode.SUMMARY, analyzeArticleBody(text + "新".repeat(201)).automatic(false))
    }

    @Test fun mixedJapaneseAndShortForeign() {
        assertEquals(ArticleLanguage.CHINESE, analyzeArticleBody("腾讯发布新的AI项目，使用 Go 和 React。").language)
        assertEquals(ArticleLanguage.FOREIGN, analyzeArticleBody("東京大学が新研究を発表しました。").language)
        assertEquals(ArticleLanguage.UNCERTAIN, analyzeArticleBody("国際交通情報").language)
        assertEquals(ArticleAiMode.TRANSLATION, analyzeArticleBody("Hello world!").automatic(false))
        assertEquals(ArticleAiMode.TRANSLATION, analyzeArticleBody("Café ouvert.").automatic(true))
        assertEquals(ArticleLanguage.UNCERTAIN, analyzeArticleBody("2026 🤔").language)
    }

    @Test fun recognizableKanjiOnlyJapaneseAndNonLatinScriptsAreNotChinese() {
        assertEquals(ArticleLanguage.FOREIGN, analyzeArticleBody("東京駅運転情報").language)
        assertEquals(ArticleLanguage.FOREIGN, analyzeArticleBody("한국의 최신 소식입니다.").language)
        assertEquals(ArticleLanguage.FOREIGN, analyzeArticleBody("هذه أخبار اليوم.").language)
        assertEquals(ArticleLanguage.UNCERTAIN, analyzeArticleBody("国際交通情報").language)
    }

    @Test fun declinesPreviewSummaryAndAccessError() {
        assertEquals(ArticleBodyKind.PREVIEW, analyzeArticleBody("New findings…", ArticleBodyKind.PREVIEW).kind)
        assertEquals(ArticleBodyKind.SOURCE_SUMMARY, analyzeArticleBody("一些消息", ArticleBodyKind.SOURCE_SUMMARY).kind)
        assertEquals(ArticleBodyKind.ERROR_PAGE, analyzeArticleBody("# Access denied\nPlease verify you are human").kind)
        assertEquals(ArticleBodyKind.MISSING, analyzeArticleBody(null).kind)
    }

    @Test fun requestedProcessingKeepsIncompleteKindButDerivesVersionData() {
        val preview = analyzeArticleBody("A short preview paragraph in English.", ArticleBodyKind.PREVIEW,
            analyzeIncomplete = true)
        assertEquals(ArticleBodyKind.PREVIEW, preview.kind)
        assertEquals(ArticleLanguage.FOREIGN, preview.language)
        assertTrue(preview.hash.isNotBlank() && preview.units > 0)
        assertTrue(preview.manualProcessable())
        assertNull(preview.automatic(hasSummary = false))
        assertFalse(analyzeArticleBody(" ", ArticleBodyKind.PREVIEW, analyzeIncomplete = true).manualProcessable())
    }

    @Test fun ignoresLayoutButNotLinkTargetsInFingerprint() {
        assertEquals(analyzeArticleBody("新闻  正文\n\n测试").hash, analyzeArticleBody("新闻 正文 测试").hash)
        assertNotEquals(analyzeArticleBody("[正文](https://a.com)").hash, analyzeArticleBody("[正文](https://b.com)").hash)
    }

    @Test fun readableForeignPreviewIsAutoTranslatableSeparatelyFromTheSummaryLengthThreshold() {
        // 真实样本量级：约 60 词、三段、末尾 URL，按正文阈值仍算短文。
        val preview = analyzeArticleBody(READABLE_PREVIEW, ArticleBodyKind.PREVIEW, analyzeIncomplete = true)
        assertEquals(ArticleBodyKind.PREVIEW, preview.kind)
        assertTrue(preview.isShort)
        assertEquals(ArticleAiMode.TRANSLATION, preview.automatic(hasSummary = false))
        val teaser = analyzeArticleBody("A short preview paragraph in English.", ArticleBodyKind.PREVIEW,
            analyzeIncomplete = true)
        assertNull(teaser.automatic(hasSummary = false))
        assertNull(analyzeArticleBody("A release note with two sentences. Still far too little prose.",
            ArticleBodyKind.PREVIEW, analyzeIncomplete = true).automatic(false))
        assertNull(analyzeArticleBody(READABLE_PREVIEW, ArticleBodyKind.UNVERIFIED, analyzeIncomplete = true)
            .automatic(false))
        assertNull(analyzeArticleBody("中文预览。".repeat(60), ArticleBodyKind.PREVIEW, analyzeIncomplete = true)
            .automatic(false))
        assertNull(analyzeArticleBody("# Access denied\nPlease verify you are human",
            ArticleBodyKind.PREVIEW, analyzeIncomplete = true).automatic(false))
    }

    @Test fun titleIdentitySeparatesDifferentTitlesAndIgnoresBrandNames() {
        assertEquals(articleTitleKey("Library Reopens Today"), articleTitleKey("  Library   Reopens Today "))
        assertNotEquals(articleTitleKey("Library Reopens Today"), articleTitleKey("Library Reopens Tomorrow"))
        assertEquals("", articleTitleKey("GPT-5"))
        assertEquals("", articleTitleKey(null))
    }

    @Test fun onlyForeignTitlesNeedTranslatedTitles() {
        assertTrue(articleTitleNeedsTranslation("Introducing kido, a sub-second macOS micro-VM runtime"))
        assertTrue(articleTitleNeedsTranslation("Library Reopens Today"))
        assertTrue(articleTitleNeedsTranslation("Seoul Biosys"))
        assertTrue(articleTitleNeedsTranslation("東京大学が新研究を発表"))
        assertFalse(articleTitleNeedsTranslation("英伟达发布 Blackwell 新平台"))
        assertFalse(articleTitleNeedsTranslation("GPT-5"))
        assertFalse(articleTitleNeedsTranslation("Kindo"))
        assertFalse(articleTitleNeedsTranslation("macOS 26"))
        assertFalse(articleTitleNeedsTranslation(""))
        assertFalse(articleTitleNeedsTranslation(null))
    }

    @Test fun budgetUsesCompletePrefix() {
        val body = ("这是完整句子。".repeat(100) + "\n\n").repeat(40)
        val input = articleAiInput(body, ArticleAiMode.BOTH, ArticleModelLimits(32_768, 8_192))!!
        assertTrue(input.partial && input.body.endsWith("。"))
        assertTrue(input.estimatedTokens <= 12_000 && body.startsWith(input.body))
        assertNull(articleAiInput("甲".repeat(5000), ArticleAiMode.BOTH, ArticleModelLimits(8_192, 4_096)))
    }
}
