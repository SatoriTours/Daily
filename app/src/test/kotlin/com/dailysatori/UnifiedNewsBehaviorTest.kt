package com.dailysatori

import com.dailysatori.core.worker.UnifiedNewsWorkerMode
import com.dailysatori.core.worker.UnifiedNewsWorker
import com.dailysatori.core.worker.buildUnifiedNewsBackfillWorkRequest
import com.dailysatori.core.worker.buildUnifiedNewsNextWorkRequest
import com.dailysatori.core.worker.shouldRetryUnifiedNews
import com.dailysatori.core.worker.unifiedNewsWorkerMode
import com.dailysatori.service.crayfishnews.decodeCrayfishNewsListResponse
import com.dailysatori.service.unifiednews.UnifiedNewsGenerationResult
import com.dailysatori.service.unifiednews.UnifiedNewsSourceItem
import com.dailysatori.service.unifiednews.UnifiedNewsSourceType
import com.dailysatori.service.unifiednews.UnifiedNewsSummaryStatus
import com.dailysatori.service.unifiednews.UnifiedNewsWindowKey
import com.dailysatori.service.unifiednews.UnifiedNewsWindow
import com.dailysatori.service.unifiednews.backfillUnifiedNewsWindows
import com.dailysatori.service.unifiednews.buildUnifiedNewsPrompt
import com.dailysatori.service.unifiednews.budgetUnifiedNewsSources
import com.dailysatori.service.unifiednews.citationTokens
import com.dailysatori.service.unifiednews.dailyUnifiedNewsWindowFor
import com.dailysatori.service.unifiednews.dueUnifiedNewsWindows
import com.dailysatori.service.unifiednews.hasValidCitationTokens
import com.dailysatori.service.unifiednews.invalidCitationTokens
import com.dailysatori.service.unifiednews.isRecentUnifiedNewsSnapshot
import com.dailysatori.service.unifiednews.nextUnifiedNewsWindow
import com.dailysatori.service.unifiednews.prepareUnifiedNewsSources
import com.dailysatori.service.unifiednews.removeInvalidCitationTokens
import com.dailysatori.service.unifiednews.remoteDigestArticlesToUnifiedSources
import com.dailysatori.service.unifiednews.sanitizeGeneratedUnifiedNewsContent
import com.dailysatori.service.unifiednews.unifiedNewsWindowFor
import com.dailysatori.service.remotenews.RemoteArticle
import com.dailysatori.service.remotenews.RemoteDigest
import com.dailysatori.service.remotenews.RemoteNewsConfigValues
import com.dailysatori.service.remotenews.RemoteNewsResult
import com.dailysatori.service.remotenews.RemoteNewsService
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.runBlocking
import com.dailysatori.ui.feature.remotenews.remoteArticleDetailPageContent
import com.dailysatori.ui.feature.settings.SettingsPage
import com.dailysatori.ui.feature.settings.groupPages
import com.dailysatori.ui.feature.settings.searchSettings
import com.dailysatori.ui.feature.settings.settingsHomeEntries
import com.dailysatori.ui.feature.unifiednews.displayUnifiedNewsMarkdown
import com.dailysatori.ui.feature.unifiednews.primaryCitationInUnifiedNewsLine
import com.dailysatori.ui.feature.unifiednews.manualRefreshWindowForEnvironment
import com.dailysatori.ui.feature.unifiednews.unifiedNewsCitationUrl
import com.dailysatori.ui.feature.unifiednews.unifiedNewsMarkdownWithCitationLinks
import com.dailysatori.ui.feature.unifiednews.visibleUnifiedNewsTextWithoutCitation
import kotlinx.datetime.Instant
import kotlinx.datetime.TimeZone
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class UnifiedNewsBehaviorTest {
    private val zone = TimeZone.of("Asia/Shanghai")

    @Test
    fun dailyUnifiedNewsWindowUsesPhoneLocalDateAndDailyKey() {
        val window = dailyUnifiedNewsWindowFor(
            now = Instant.parse("2026-05-16T18:30:00Z"),
            timeZone = TimeZone.of("Asia/Shanghai"),
        )

        assertEquals("2026-05-17", window.summaryDate)
        assertEquals("daily", window.key.value)
        assertEquals(Instant.parse("2026-05-16T16:00:00Z").toEpochMilliseconds(), window.startMs)
        assertEquals(Instant.parse("2026-05-17T15:59:59.999Z").toEpochMilliseconds(), window.endMs)
    }

    @Test
    fun finalWindowAtMidnightTargetsPreviousNaturalDay() {
        val window = unifiedNewsWindowFor(
            key = UnifiedNewsWindowKey.FINAL,
            dueAt = Instant.parse("2026-05-16T16:00:00Z"),
            timeZone = zone,
        )

        assertEquals("2026-05-16", window.summaryDate)
        assertEquals("final", window.key.value)
        assertEquals(Instant.parse("2026-05-15T16:00:00Z").toEpochMilliseconds(), window.startMs)
        assertEquals(Instant.parse("2026-05-16T15:59:59.999Z").toEpochMilliseconds(), window.endMs)
    }

    @Test
    fun delayedRunKeepsNamedWindowEnd() {
        val window = unifiedNewsWindowFor(
            key = UnifiedNewsWindowKey.W1330,
            dueAt = Instant.parse("2026-05-16T06:10:00Z"),
            timeZone = zone,
        )

        assertEquals("2026-05-16", window.summaryDate)
        assertEquals(Instant.parse("2026-05-15T16:00:00Z").toEpochMilliseconds(), window.startMs)
        assertEquals(Instant.parse("2026-05-16T05:30:00Z").toEpochMilliseconds(), window.endMs)
    }

    @Test
    fun delayedRunAfterMidnightTargetsPreviousNamedWindow() {
        val window = unifiedNewsWindowFor(
            key = UnifiedNewsWindowKey.W2100,
            dueAt = Instant.parse("2026-05-15T16:10:00Z"),
            timeZone = zone,
        )

        assertEquals("2026-05-15", window.summaryDate)
        assertEquals(Instant.parse("2026-05-14T16:00:00Z").toEpochMilliseconds(), window.startMs)
        assertEquals(Instant.parse("2026-05-15T13:00:00Z").toEpochMilliseconds(), window.endMs)
    }

    @Test
    fun nextWindowAfterMorningIsLunchWindow() {
        val next = nextUnifiedNewsWindow(
            now = Instant.parse("2026-05-16T01:00:00Z"),
            timeZone = zone,
        )

        assertEquals(UnifiedNewsWindowKey.W1330, next.key)
        assertEquals(Instant.parse("2026-05-16T05:30:00Z"), next.dueAt)
    }

    @Test
    fun dueWindowsAtMorningIncludePreviousFinalAndMorningOnly() {
        val due = dueUnifiedNewsWindows(
            now = Instant.parse("2026-05-16T01:00:00Z"),
            timeZone = zone,
        )

        assertEquals(listOf(UnifiedNewsWindowKey.FINAL, UnifiedNewsWindowKey.W0800), due.map { it.key })
        assertEquals("2026-05-15", due.first().summaryDate)
        assertEquals("2026-05-16", due.last().summaryDate)
    }

    @Test
    fun backfillWindowsIncludeRecentMissedWindowsWithoutFutureCurrentWindows() {
        val backfill = backfillUnifiedNewsWindows(
            now = Instant.parse("2026-05-16T06:00:00Z"),
            timeZone = zone,
        )
        val currentDayKeys = backfill.filter { it.summaryDate == "2026-05-16" }.map { it.key }

        assertTrue(backfill.any { it.summaryDate == "2026-05-14" && it.key == UnifiedNewsWindowKey.FINAL })
        assertTrue(backfill.any { it.summaryDate == "2026-05-15" && it.key == UnifiedNewsWindowKey.FINAL })
        assertTrue(UnifiedNewsWindowKey.W0800 in currentDayKeys)
        assertTrue(UnifiedNewsWindowKey.W1330 in currentDayKeys)
        assertFalse(UnifiedNewsWindowKey.W1800 in currentDayKeys)
        assertFalse(UnifiedNewsWindowKey.W2100 in currentDayKeys)
    }

    @Test
    fun citationValidationRejectsUnknownTokens() {
        val sources = listOf(
            UnifiedNewsSourceItem(refKey = "R1", sourceType = UnifiedNewsSourceType.REMOTE_ARTICLE, title = "远程", summary = "摘要"),
            UnifiedNewsSourceItem(refKey = "F1", sourceType = UnifiedNewsSourceType.LOCAL_FAVORITE, title = "收藏", summary = "摘要"),
        )
        val content = "AI 相关趋势升温。[R1][F2]\n本地收藏补充了背景。[F1]"

        assertEquals(listOf("R1", "F2", "F1"), citationTokens(content))
        assertEquals(listOf("F2"), invalidCitationTokens(content, sources))
    }

    @Test
    fun citationValidationRejectsMalformedAndUnsupportedTokens() {
        val sources = listOf(
            UnifiedNewsSourceItem(refKey = "R1", sourceType = UnifiedNewsSourceType.REMOTE_ARTICLE, title = "远程", summary = "摘要"),
            UnifiedNewsSourceItem(refKey = "F1", sourceType = UnifiedNewsSourceType.LOCAL_FAVORITE, title = "收藏", summary = "摘要"),
        )
        val content = "有效来源。[R1]\n unsupported prefix。[X1]\n missing number。[R] [F]\n malformed prefix。[RC1]"

        assertEquals(listOf("R1"), citationTokens(content))
        assertEquals(listOf("X1", "R", "F", "RC1"), invalidCitationTokens(content, sources))
    }

    @Test
    fun citationValidationIgnoresMarkdownLabels() {
        val sources = listOf(
            UnifiedNewsSourceItem(refKey = "R1", sourceType = UnifiedNewsSourceType.REMOTE_ARTICLE, title = "远程", summary = "摘要"),
        )
        val content = "有效来源。[R1]\n[原文](https://example.com)\n[参考资料]"

        assertEquals(emptyList(), invalidCitationTokens(content, sources))
    }

    @Test
    fun citationValidationIgnoresCitationShapedMarkdownInlineLinkLabels() {
        val sources = listOf(
            UnifiedNewsSourceItem(refKey = "R1", sourceType = UnifiedNewsSourceType.REMOTE_ARTICLE, title = "远程", summary = "摘要"),
        )
        val content = "有效来源。[R1]\n[X1](https://example.com)\n[R](https://example.com)"

        assertEquals(emptyList(), invalidCitationTokens(content, sources))
    }

    @Test
    fun citationValidationIgnoresCitationShapedMarkdownReferenceLabels() {
        val sources = listOf(
            UnifiedNewsSourceItem(refKey = "R1", sourceType = UnifiedNewsSourceType.REMOTE_ARTICLE, title = "远程", summary = "摘要"),
        )
        val content = "有效来源。[R1]\n[X1]: https://example.com\n[F]: https://example.com"

        assertEquals(emptyList(), invalidCitationTokens(content, sources))
    }

    @Test
    fun citationValidationIgnoresCitationShapedMarkdownReferenceLinkLabels() {
        val sources = listOf(
            UnifiedNewsSourceItem(refKey = "R1", sourceType = UnifiedNewsSourceType.REMOTE_ARTICLE, title = "远程", summary = "摘要"),
        )
        val content = "有效来源。[R1]\n[X1][source]\n[RC1][source]"

        assertEquals(emptyList(), invalidCitationTokens(content, sources))
    }

    @Test
    fun citationValidationIgnoresCitationShapedMarkdownCollapsedReferenceLinkLabels() {
        val sources = listOf(
            UnifiedNewsSourceItem(refKey = "R1", sourceType = UnifiedNewsSourceType.REMOTE_ARTICLE, title = "远程", summary = "摘要"),
        )
        val content = "有效来源。[R1]\n[X1][]"

        assertEquals(emptyList(), invalidCitationTokens(content, sources))
    }

    @Test
    fun citationValidationRejectsStandaloneUnknownCitationLikeTokens() {
        val sources = listOf(
            UnifiedNewsSourceItem(refKey = "R1", sourceType = UnifiedNewsSourceType.REMOTE_ARTICLE, title = "远程", summary = "摘要"),
        )
        val content = "未知来源 [X1]"

        assertEquals(listOf("X1"), invalidCitationTokens(content, sources))
    }

    @Test
    fun citationValidationTreatsAdjacentCitationTokensAsCitations() {
        val sources = listOf(
            UnifiedNewsSourceItem(refKey = "R1", sourceType = UnifiedNewsSourceType.REMOTE_ARTICLE, title = "远程", summary = "摘要"),
            UnifiedNewsSourceItem(refKey = "F1", sourceType = UnifiedNewsSourceType.LOCAL_FAVORITE, title = "收藏", summary = "摘要"),
        )

        assertEquals(listOf("R99"), invalidCitationTokens("事实 [R99][R1]", sources))
        assertEquals(emptyList(), invalidCitationTokens("事实 [R1][F1]", sources))
    }

    @Test
    fun citationGroundingRequiresAtLeastOneValidToken() {
        val sources = listOf(
            UnifiedNewsSourceItem(refKey = "R1", sourceType = UnifiedNewsSourceType.REMOTE_ARTICLE, title = "远程", summary = "摘要"),
        )

        assertTrue(hasValidCitationTokens("有效事实 [R1]", sources))
        assertFalse(hasValidCitationTokens("没有引用的事实", sources))
        assertFalse(hasValidCitationTokens("无效事实 [R99]", sources))
    }

    @Test
    fun unifiedNewsKeepsRemoteArticlesRemoteBeforeUserFavoritesThem() {
        val source = java.io.File(
            "../shared/src/commonMain/kotlin/com/dailysatori/service/unifiednews/UnifiedNewsSummaryService.kt",
        ).readText()
        val collectionBody = source
            .substringAfter("private fun collectConfiguredRemoteArticles")
            .substringBefore("private fun addSources")

        assertFalse(source.contains("cacheRemoteArticleSource"))
        assertFalse(collectionBody.contains("articleRepo.cacheRemoteArticle"))
        assertTrue(collectionBody.contains("toUnifiedRemoteSource"))
        assertTrue(collectionBody.contains("remoteArticleSyncRepo.getMappingsBySourceDate"))
        assertFalse(collectionBody.contains("sourceType = UnifiedNewsSourceType.LOCAL_FAVORITE"))
    }

    @Test
    fun unifiedRemoteSourceListOpensArticleFromLoadedPayloadWithoutDetailApi() {
        val viewModel = java.io.File("src/main/kotlin/com/dailysatori/ui/feature/unifiednews/UnifiedNewsViewModel.kt").readText()
        val screen = unifiedNewsRemoteSourceContentSource()
        val openSourceArticleBody = viewModel.substringAfter("fun openSourceArticle(").substringBefore("fun toggleSelectedRemoteArticleFavorite")

        assertTrue(viewModel.contains("fun openSourceArticle(article: RemoteArticle)"))
        assertTrue(openSourceArticleBody.contains("remoteArticleSyncService.readLocalArticle"))
        assertFalse(openSourceArticleBody.contains("openCitationSource"))
        assertTrue(screen.contains("viewModel.openLocalArticle(article.id)"))
        assertFalse(screen.contains("viewModel.openSourceArticle(selection.id, article.id)"))
    }

    @Test
    fun unifiedSourceArticlePersistsBeforeOpeningLocalDetail() {
        val viewModel = java.io.File("src/main/kotlin/com/dailysatori/ui/feature/unifiednews/UnifiedNewsViewModel.kt").readText()
        val openBody = viewModel.substringAfter("fun openSourceArticle(article: RemoteArticle)").substringBefore("fun toggleSelectedRemoteArticleFavorite")

        assertTrue(openBody.contains("remoteArticleSyncService.readLocalArticle"))
        assertTrue(openBody.contains("UnifiedNewsNavigationTarget.LocalArticle(local.id)"))
        assertTrue(openBody.contains("ifLatestDetailRequest(token)"))
        assertFalse(openBody.contains("selectedRemoteArticle = article"))
    }

    @Test
    fun unifiedNewsRefreshSelectedSourceRoutesByCurrentSelectionOnly() {
        val viewModel = java.io.File("src/main/kotlin/com/dailysatori/ui/feature/unifiednews/UnifiedNewsViewModel.kt").readText()
        val refreshBody = viewModel.substringAfter("fun refreshSelectedSource()").substringBefore("private fun incrementLocalArticleRefreshRequest")

        assertTrue(refreshBody.contains("UnifiedNewsSourceSelection.Summary -> regenerateCurrentWindow()"))
        assertTrue(refreshBody.contains("is UnifiedNewsSourceSelection.RemoteSource -> refreshSelectedRemoteSource()"))
        assertTrue(refreshBody.contains("UnifiedNewsSourceSelection.LocalArticles -> incrementLocalArticleRefreshRequest()"))
        assertFalse(refreshBody.contains("generateDaily"))
        assertFalse(refreshBody.contains("fetchSourceArticles"))
    }

    @Test
    fun unifiedRemoteSourceRefreshIgnoresDuplicateRequestForSameSource() {
        val viewModel = java.io.File("src/main/kotlin/com/dailysatori/ui/feature/unifiednews/UnifiedNewsViewModel.kt").readText()
        val fetchBody = viewModel.substringAfter("private fun fetchSourceArticles(sourceId: Long, force: Boolean)").substringBefore("private fun parseRemoteNewsSourceRouteKey")

        assertTrue(fetchBody.contains("sourceArticlesLoadingSourceId == sourceId"))
        assertTrue(fetchBody.contains("return"))
        assertTrue(fetchBody.contains("fetchSourceArticles"))
    }

    @Test
    fun unifiedRemoteSourceSwitchInvalidatesLateSourceResponses() {
        val viewModel = java.io.File("src/main/kotlin/com/dailysatori/ui/feature/unifiednews/UnifiedNewsViewModel.kt").readText()
        val selectBody = viewModel.substringAfter("fun selectRemoteSource").substringBefore("fun selectLocalArticlesSource")
        val requestHelpers = viewModel.substringAfter("private fun ifLatestSourceArticleRequest").substringBefore("private fun remoteConfigOrSetError")

        assertTrue(selectBody.contains("invalidateSourceArticleRequest()"))
        assertTrue(requestHelpers.contains("sourceArticleRequestToken.incrementAndGet()"))
        assertTrue(requestHelpers.contains("if (token == sourceArticleRequestToken.get())"))
    }

    @Test
    fun unifiedRemoteSourceLoadFailureUsesScopedSourceError() {
        val viewModel = java.io.File("src/main/kotlin/com/dailysatori/ui/feature/unifiednews/UnifiedNewsViewModel.kt").readText()
        val loadBody = viewModel.substringAfter("private fun loadSourceArticles(sourceId: Long, append: Boolean = false)").substringBefore("private fun parseRemoteNewsSourceRouteKey")

        assertTrue(loadBody.contains("ifLatestSourceArticleRequest(token) { state ->"))
        assertTrue(loadBody.contains("state.withUnifiedNewsSourceArticlesFailure(\"远程新闻源不存在或已删除\")"))
        assertTrue(loadBody.contains("state.withUnifiedNewsSourceArticlesFailure(\"来源文章加载失败，请稍后重试\")"))
        assertFalse(loadBody.contains("error = "))
        assertFalse(loadBody.contains("remoteNewsService"))
    }

    @Test
    fun unifiedRemoteSourceRefreshFailureKeepsCachedArticlesVisible() {
        val screen = unifiedNewsRemoteSourceContentSource()
        val contentBody = screen.substringAfter("internal fun UnifiedNewsSourceArticleContent").substringBefore("private fun UnifiedNewsSourceArticleList")
        val listBody = screen.substringAfter("private fun UnifiedNewsSourceArticleList").substringBefore("private fun UnifiedNewsSourceArticleMessage")

        assertTrue(contentBody.contains("state.sourceArticlesError != null && sourceArticles.isEmpty()"))
        assertTrue(listBody.contains("刷新失败，正在显示已同步文章"))
        assertTrue(listBody.contains("sourceArticlesError"))
    }

    @Test
    fun unifiedRemoteArticleDetailHandlesSystemBackBeforeLeavingParentRoute() {
        val screen = java.io.File("src/main/kotlin/com/dailysatori/ui/feature/unifiednews/UnifiedNewsScreen.kt").readText()
        val detailBody = screen.substringAfter("private fun UnifiedNewsDetailRoute").substringBefore("private fun UnifiedNewsMainPageRoute")

        assertTrue(detailBody.contains("BackHandler(onBack = viewModel::closeSourceDetail)"))
    }

    @Test
    fun unifiedRemoteSourceContentOffersPerSourceSyncAction() {
        val screen = unifiedNewsRemoteSourceContentSource()
        val contentBody = screen.substringAfter("internal fun UnifiedNewsSourceArticleContent").substringBefore("private fun UnifiedNewsSourceArticleList")

        assertTrue(contentBody.contains("viewModel.syncRemoteSource(selection.id)"))
        assertTrue(screen.contains("actionLabel = \"同步\""))
    }

    @Test
    fun unifiedSummaryRegenerationAlwaysStopsGeneratingState() {
        val viewModel = java.io.File("src/main/kotlin/com/dailysatori/ui/feature/unifiednews/UnifiedNewsViewModel.kt").readText()
        val regenerateBody = viewModel.substringAfter("fun regenerateCurrentWindow()").substringBefore("fun clearManualRefreshNotice()")

        assertTrue(regenerateBody.contains("isRegenerating = true"))
        assertTrue(regenerateBody.contains("isRegenerating = false"))
        assertTrue(regenerateBody.contains("regeneratingSummaryDate = null"))
        assertTrue(regenerateBody.contains("it.withManualNewsRefreshFinished(completed, summary)"))
        assertTrue(regenerateBody.contains("catch (e: CancellationException)"))
        assertTrue(regenerateBody.contains("throw e"))
        assertTrue(regenerateBody.contains("新闻汇总重新生成失败，请稍后重试"))
    }

    @Test
    fun unifiedCitationRemoteArticleDownloadsOnlyThroughLocalReader() {
        val viewModel = java.io.File("src/main/kotlin/com/dailysatori/ui/feature/unifiednews/UnifiedNewsViewModel.kt").readText()
        val openRemoteArticleBody = viewModel.substringAfter("private fun openRemoteArticle").substringBefore("private fun loadSourceArticles")

        // RSS sources have no JSON detail endpoint: a missing local copy is recovered from the feed.
        assertFalse(openRemoteArticleBody.contains("remoteNewsService.fetchArticle"))
        assertTrue(openRemoteArticleBody.contains("remoteNewsService.fetchSourceArticles"))
        assertTrue(openRemoteArticleBody.contains("recoverRemoteArticleFromFeed"))
        assertTrue(openRemoteArticleBody.contains("remoteArticleSyncService.readLocalArticle"))
        assertFalse(openRemoteArticleBody.contains("articleRepo.cacheRemoteArticle"))
        assertTrue(openRemoteArticleBody.contains("文章内容不可用"))
    }

    @Test
    fun unifiedDigestReferencedArticleOpensLoadedPayloadDirectly() {
        val screen = unifiedNewsFeatureUiSource()
        val digestRoute = screen.substringAfter("if (remoteDigest != null)").substringBefore("if (state.navigationTarget != null && state.isLoading)")

        assertTrue(digestRoute.contains("onArticleClick = viewModel::openSourceArticle"))
        assertFalse(digestRoute.contains("openCitationSource(\"remote_article\", article.id, null)"))
    }

    @Test
    fun unifiedExternalFavoriteArticlesUseSameLocalArticleDetailRoute() {
        val screen = unifiedNewsFeatureUiSource()
        val externalFavoriteBranch = screen
            .substringAfter("is UnifiedNewsSourceSelection.ExternalFavoriteSource -> ArticleListScreen")
            .substringBefore("UnifiedNewsSourceSelection.LocalArticles -> ArticleListScreen")
        val viewModel = java.io.File("src/main/kotlin/com/dailysatori/ui/feature/unifiednews/UnifiedNewsViewModel.kt").readText()

        assertTrue(externalFavoriteBranch.contains("onArticleClick = onArticleClick"))
        assertFalse(externalFavoriteBranch.contains("onArticleClick = viewModel::openExternalFavoriteArticle"))
        assertFalse(viewModel.contains("fun openExternalFavoriteArticle(articleId: Long)"))
        assertFalse(viewModel.contains("private fun Article.toExternalFavoriteRemoteArticle(): RemoteArticle"))
    }

    @Test
    fun unifiedLegacyRemoteArticleCitationUsesLocalDetailAndKeepsSourceIdentity() {
        val viewModel = java.io.File("src/main/kotlin/com/dailysatori/ui/feature/unifiednews/UnifiedNewsViewModel.kt").readText()
        val openRemoteArticleBody = viewModel.substringAfter("private fun openRemoteArticle").substringBefore("private fun loadSourceArticles")

        assertTrue(viewModel.contains("fun openCitation(source: Unified_news_source)"))
        assertTrue(openRemoteArticleBody.contains("source.source_url"))
        assertTrue(openRemoteArticleBody.contains("parseRemoteNewsSourceRouteKey(source.source_filename)"))
        assertTrue(openRemoteArticleBody.contains("UnifiedNewsNavigationTarget.LocalArticle(local.id)"))
        assertFalse(openRemoteArticleBody.contains("selectedRemoteArticle ="))
        assertFalse(openRemoteArticleBody.contains("articleRepo.cacheRemoteArticle"))
        assertFalse(openRemoteArticleBody.contains("toRemoteArticleForLocalCache"))
    }

    @Test
    fun citationGroundingIgnoresMarkdownInlineAndReferenceLabels() {
        val sources = listOf(
            UnifiedNewsSourceItem(refKey = "R1", sourceType = UnifiedNewsSourceType.REMOTE_ARTICLE, title = "远程", summary = "摘要"),
        )

        assertFalse(hasValidCitationTokens("[R1](https://example.com)", sources))
        assertFalse(hasValidCitationTokens("[R1]: https://example.com", sources))
        assertTrue(hasValidCitationTokens("事实 [R1]", sources))
    }

    @Test
    fun removeInvalidCitationTokensDropsOnlyMissingSourceReferences() {
        val sources = listOf(
            UnifiedNewsSourceItem(refKey = "R1", sourceType = UnifiedNewsSourceType.REMOTE_ARTICLE, title = "远程", summary = "摘要"),
            UnifiedNewsSourceItem(refKey = "F1", sourceType = UnifiedNewsSourceType.LOCAL_FAVORITE, title = "收藏", summary = "摘要"),
        )
        val content = "有效事实 [R1][R99]\n收藏背景 [F1][X2]\n[原文](https://example.com)"

        val sanitized = removeInvalidCitationTokens(content, sources)

        assertTrue(sanitized.contains("[R1]"))
        assertTrue(sanitized.contains("[F1]"))
        assertFalse(sanitized.contains("[R99]"))
        assertFalse(sanitized.contains("[X2]"))
        assertTrue(sanitized.contains("[原文](https://example.com)"))
    }

    @Test
    fun removeInvalidCitationTokensPreservesMarkdownReferenceLinkLabels() {
        val sources = listOf(
            UnifiedNewsSourceItem(refKey = "R1", sourceType = UnifiedNewsSourceType.REMOTE_ARTICLE, title = "远程", summary = "摘要"),
        )
        val content = "[Article][R99]\n[R99][]\n[R99]: https://example.com\n事实 [R99]"

        val sanitized = removeInvalidCitationTokens(content, sources)

        assertTrue(sanitized.contains("[Article][R99]"))
        assertTrue(sanitized.contains("[R99][]"))
        assertTrue(sanitized.contains("[R99]: https://example.com"))
        assertTrue(sanitized.contains("事实 "))
        assertFalse(sanitized.contains("事实 [R99]"))
    }

    @Test
    fun removeInvalidCitationTokensDropsInvalidAdjacentCitations() {
        val sources = listOf(
            UnifiedNewsSourceItem(refKey = "R1", sourceType = UnifiedNewsSourceType.REMOTE_ARTICLE, title = "远程", summary = "摘要"),
        )

        val sanitized = removeInvalidCitationTokens("事实 [R99][R1]", sources)

        assertEquals("事实 [R1]", sanitized)
    }

    @Test
    fun sanitizeGeneratedUnifiedNewsContentDropsMixedInvalidCitedBulletsWithoutGrounding() {
        val sources = listOf(
            UnifiedNewsSourceItem(refKey = "R1", sourceType = UnifiedNewsSourceType.REMOTE_ARTICLE, title = "远程", summary = "摘要"),
        )
        val content = "- Verified fact [R1]\n- Fabricated fact [X99]"

        val sanitized = sanitizeGeneratedUnifiedNewsContent(content, sources)

        assertTrue(sanitized.contains("- Verified fact [R1]"))
        assertFalse(sanitized.contains("Fabricated fact"))
    }

    @Test
    fun sanitizeGeneratedUnifiedNewsContentDropsUncitedBulletWithOtherValidBullet() {
        val sources = listOf(
            UnifiedNewsSourceItem(refKey = "R1", sourceType = UnifiedNewsSourceType.REMOTE_ARTICLE, title = "远程", summary = "摘要"),
        )
        val content = "- Verified fact [R1]\n- Fabricated fact"

        val sanitized = sanitizeGeneratedUnifiedNewsContent(content, sources)

        assertTrue(sanitized.contains("- Verified fact [R1]"))
        assertFalse(sanitized.contains("Fabricated fact"))
    }

    @Test
    fun sanitizeGeneratedUnifiedNewsContentDropsUncitedParagraphWithOtherValidLine() {
        val sources = listOf(
            UnifiedNewsSourceItem(refKey = "R1", sourceType = UnifiedNewsSourceType.REMOTE_ARTICLE, title = "远程", summary = "摘要"),
        )
        val content = "Verified fact [R1]\nFabricated paragraph"

        val sanitized = sanitizeGeneratedUnifiedNewsContent(content, sources)

        assertTrue(sanitized.contains("Verified fact [R1]"))
        assertFalse(sanitized.contains("Fabricated paragraph"))
    }

    @Test
    fun sanitizeGeneratedUnifiedNewsContentKeepsValidCitedLine() {
        val sources = listOf(
            UnifiedNewsSourceItem(refKey = "R1", sourceType = UnifiedNewsSourceType.REMOTE_ARTICLE, title = "远程", summary = "摘要"),
        )

        val sanitized = sanitizeGeneratedUnifiedNewsContent("- Valid fact [R1]", sources)

        assertEquals("- Valid fact [R1]", sanitized)
    }

    @Test
    fun sanitizeGeneratedUnifiedNewsContentPreservesStructuralBlankLines() {
        val sources = listOf(
            UnifiedNewsSourceItem(refKey = "R1", sourceType = UnifiedNewsSourceType.REMOTE_ARTICLE, title = "远程", summary = "摘要"),
        )
        val content = "## 今日要点\n\n- 有效事实 [R1]"

        val sanitized = sanitizeGeneratedUnifiedNewsContent(content, sources)

        assertTrue(sanitized.contains("## 今日要点\n\n- 有效事实 [R1]"))
    }

    @Test
    fun sanitizeGeneratedUnifiedNewsContentPreservesHeadingBlankLineAndValidBullet() {
        val sources = listOf(
            UnifiedNewsSourceItem(refKey = "R1", sourceType = UnifiedNewsSourceType.REMOTE_ARTICLE, title = "远程", summary = "摘要"),
        )
        val content = "## heading\n\n- item [R1]"

        val sanitized = sanitizeGeneratedUnifiedNewsContent(content, sources)

        assertEquals("## heading\n\n- item [R1]", sanitized)
    }

    @Test
    fun sanitizeGeneratedUnifiedNewsContentRemovesInvalidCitationFromMixedCitedBullet() {
        val sources = listOf(
            UnifiedNewsSourceItem(refKey = "R1", sourceType = UnifiedNewsSourceType.REMOTE_ARTICLE, title = "远程", summary = "摘要"),
        )

        val sanitized = sanitizeGeneratedUnifiedNewsContent("- 有效事实 [R1][X99]", sources)

        assertTrue(sanitized.contains("[R1]"))
        assertFalse(sanitized.contains("[X99]"))
    }

    @Test
    fun sanitizeGeneratedUnifiedNewsContentRemovesLineWithOnlyInvalidCitation() {
        val sources = listOf(
            UnifiedNewsSourceItem(refKey = "R1", sourceType = UnifiedNewsSourceType.REMOTE_ARTICLE, title = "远程", summary = "摘要"),
        )

        val sanitized = sanitizeGeneratedUnifiedNewsContent("- Fabricated fact [X99]", sources)

        assertEquals("", sanitized)
    }

    @Test
    fun sanitizeGeneratedUnifiedNewsContentRemovesInvalidHeadingCitationButKeepsHeading() {
        val sources = listOf(
            UnifiedNewsSourceItem(refKey = "R1", sourceType = UnifiedNewsSourceType.REMOTE_ARTICLE, title = "远程", summary = "摘要"),
        )
        val content = "## 今日要点 [X99]\n- Valid [R1]"

        val sanitized = sanitizeGeneratedUnifiedNewsContent(content, sources)

        assertTrue(sanitized.contains("## 今日要点"))
        assertTrue(sanitized.contains("- Valid [R1]"))
        assertFalse(sanitized.contains("[X99]"))
    }

    @Test
    fun unifiedNewsPromptRequestsDailyBriefingStructure() {
        val prompt = buildUnifiedNewsPrompt(
            window = UnifiedNewsWindow(
                key = UnifiedNewsWindowKey.DAILY,
                summaryDate = "2026-05-18",
                startMs = 0,
                endMs = 1,
            ),
            sources = listOf(
                UnifiedNewsSourceItem(
                    refKey = "R1",
                    sourceType = UnifiedNewsSourceType.REMOTE_ARTICLE,
                    title = "OpenAI 发布更新",
                    summary = "OpenAI 发布产品更新",
                    content = "OpenAI 发布产品更新，影响开发者工具链。",
                ),
            ),
        )

        assertTrue(prompt.contains("今日要点"))
        assertTrue(prompt.contains("重要变化"))
        assertTrue(prompt.contains("值得关注"))
        assertTrue(prompt.contains("不要编造事实"))
        assertTrue(prompt.contains("每个关键判断都必须带引用"))
        assertTrue(prompt.contains("- 标题：1-3 句完整总结"))
    }

    @Test
    fun sourceTypePrefixesAreStable() {
        assertTrue(UnifiedNewsSourceType.REMOTE_ARTICLE.prefix == "R")
        assertTrue(UnifiedNewsSourceType.LOCAL_FAVORITE.prefix == "F")
    }

    @Test
    fun unifiedNewsCollectsConfiguredRemoteArticlesNotRemoteDigestSources() {
        val source = java.io.File("../shared/src/commonMain/kotlin/com/dailysatori/service/unifiednews/UnifiedNewsSummaryService.kt").readText()

        assertTrue(source.contains("collectConfiguredRemoteArticles"))
        assertTrue(source.contains("getMappingsBySourceDate"))
        assertFalse(source.contains("collectRemoteArticles(window"))
        assertFalse(source.contains("REMOTE_DIGEST"))
        assertTrue(source.contains("UnifiedNewsSourceType.REMOTE_ARTICLE"))
    }

    @Test
    fun unifiedNewsWorkerWritesDailySummaryRows() {
        val handler = java.io.File("src/main/kotlin/com/dailysatori/core/task/UnifiedNewsGenerateTaskHandler.kt").readText()
        // Whitespace-normalised so wrapping the forwarding call across lines cannot break the contract check.
        val normalized = handler.replace(Regex("\\s+"), " ")
        val forwardedCall = normalized.substringAfter(".generateDaily(").substringBefore(")")

        assertTrue(forwardedCall.isNotBlank(), "the daily entry point is still called: " + forwardedCall)
        listOf(
            "force = force",
            "ignoreSourceTimeFilter = ignoreSourceTimeFilter",
            "persistGuard = persistGuard",
            "onStage = onStage",
        ).forEach { argument ->
            assertTrue(forwardedCall.contains(argument), "generateDaily must forward " + argument + " in: " + forwardedCall)
        }
        assertFalse(handler.contains("generate(window"), "the window entry point is not what the task calls")
    }

    @Test
    fun unifiedNewsWorkerUsesForcedDailyGenerationOnlyForDueMode() {
        val worker = java.io.File("src/main/kotlin/com/dailysatori/core/worker/UnifiedNewsWorker.kt").readText()
        val handler = java.io.File("src/main/kotlin/com/dailysatori/core/task/UnifiedNewsGenerateTaskHandler.kt").readText()

        assertTrue(worker.contains("UnifiedNewsWorkerMode.DUE -> runDueTick(tick)"))
        assertTrue(worker.contains("mode = UnifiedNewsWorkerMode.BACKFILL, force = false, tickDueAtMs = null"))
        assertTrue(handler.contains("generateDaily(payload.force, payload.ignoreSourceTimeFilter, persistGuard)"))
        // Due generation is forced only after the execution-time tick guard allows it.
        assertTrue(worker.contains("mode = UnifiedNewsWorkerMode.DUE, force = true, tickDueAtMs = tick ?: latestDue"))
    }

    @Test
    fun unifiedNewsWorkerSchedulesNextBeforeRunningDueChain() {
        val worker = java.io.File("src/main/kotlin/com/dailysatori/core/worker/UnifiedNewsWorker.kt").readText()
        val scheduleNext = worker.indexOf("scheduler.scheduleNext(Clock.System.now())")
        val cancellation = worker.indexOf("catch (cancelled: CancellationException)")

        assertTrue(scheduleNext >= 0)
        // Arming happens for both the normal and the retry path, never from a cancelled run, and the
        // per-window name keeps the currently running work untouched (no REPLACE of its own name).
        assertTrue(cancellation > 0)
        assertTrue(worker.substring(cancellation).contains("throw cancelled"))
        assertFalse(worker.contains("runCatching { UnifiedNewsScheduler"))
        assertEquals(1, Regex("scheduler\\.scheduleNext\\(Clock\\.System\\.now\\(\\)\\)").findAll(worker).count())
        // Both the arming failure and an exception go through the finite-budget exit.
        assertEquals(2, Regex("unifiedNewsFailureResult\\(runAttemptCount").findAll(worker).count())
        assertTrue(worker.contains("enqueueUnifiedNewsRefresh("))
    }

    @Test
    fun unifiedNewsStartupEnsureKeepsRunningDueWork() {
        val worker = java.io.File("src/main/kotlin/com/dailysatori/core/worker/UnifiedNewsWorker.kt").readText()

        assertTrue(worker.contains("ExistingWorkPolicy.KEEP"))
        assertFalse(worker.contains("ExistingWorkPolicy.REPLACE"))
        assertTrue(worker.contains("fun scheduleNext(now: Instant = Clock.System.now())"))
        assertTrue(worker.contains("fun unifiedNewsWindowWorkName("))
    }

    @Test
    fun unifiedNewsSchemaAndRepositoryExposeRequiredOperations() {
        val schema = java.io.File("../shared/src/commonMain/sqldelight/com/dailysatori/shared/db/DailySatori.sq").readText()
        val repo = java.io.File("../shared/src/commonMain/kotlin/com/dailysatori/data/repository/UnifiedNewsSummaryRepository.kt").readText()
        val articleRepo = java.io.File("../shared/src/commonMain/kotlin/com/dailysatori/data/repository/ArticleRepository.kt").readText()
        val migration = java.io.File("../shared/src/commonMain/kotlin/com/dailysatori/service/migration/DatabaseMigration.kt").readText()
        val config = java.io.File("../shared/src/commonMain/kotlin/com/dailysatori/config/Config.kt").readText()

        assertTrue(schema.contains("CREATE TABLE unified_news_summary"))
        assertTrue(schema.contains("CREATE TABLE unified_news_source"))
        assertTrue(schema.contains("selectUnifiedNewsSummaries"))
        assertTrue(schema.contains("selectFavoriteArticlesByDateRange"))
        assertTrue(schema.contains("insertUnifiedNewsSummary"))
        assertTrue(schema.contains("updateUnifiedNewsSummary"))
        assertTrue(!schema.contains("ON CONFLICT(summary_date, window_key) DO UPDATE"))
        assertTrue(repo.contains("class UnifiedNewsSummaryRepository"))
        assertTrue(repo.contains("fun saveSummaryWithSources"))
        assertTrue(repo.contains("q.transaction"))
        assertFalse(repo.contains("fun replaceSources"))
        assertTrue(articleRepo.contains("fun getFavoritesByDateRangeSync"))
        assertTrue(migration.contains("migrateV6ToV7"))
        assertTrue(config.contains("currentSchemaVersion ="))
    }

    @Test
    fun remoteNewsSourcesHaveDedicatedTableAndMigration() {
        val schema = java.io.File("../shared/src/commonMain/sqldelight/com/dailysatori/shared/db/DailySatori.sq").readText()
        val config = java.io.File("../shared/src/commonMain/kotlin/com/dailysatori/config/Config.kt").readText()
        val migration = java.io.File("../shared/src/commonMain/kotlin/com/dailysatori/service/migration/DatabaseMigration.kt").readText()

        assertTrue(schema.contains("CREATE TABLE remote_news_source"))
        assertTrue(schema.contains("id INTEGER PRIMARY KEY AUTOINCREMENT"))
        assertTrue(schema.contains("name TEXT NOT NULL"))
        assertTrue(schema.contains("base_url TEXT NOT NULL"))
        assertTrue(schema.contains("api_token TEXT NOT NULL"))
        assertTrue(schema.contains("enabled INTEGER NOT NULL DEFAULT 1"))
        assertTrue(schema.contains("created_at INTEGER NOT NULL"))
        assertTrue(schema.contains("updated_at INTEGER NOT NULL"))
        assertTrue(schema.contains("selectRemoteNewsSources"))
        assertTrue(schema.contains("SELECT * FROM remote_news_source ORDER BY created_at ASC;"))
        assertTrue(schema.contains("selectEnabledRemoteNewsSources"))
        assertTrue(schema.contains("SELECT * FROM remote_news_source WHERE enabled = 1 ORDER BY created_at ASC;"))
        assertTrue(schema.contains("selectRemoteNewsSourceById"))
        assertTrue(schema.contains("insertRemoteNewsSource"))
        assertTrue(schema.contains("updateRemoteNewsSource"))
        assertTrue(schema.contains("upsertRemoteNewsSource"))
        assertTrue(schema.contains("deleteRemoteNewsSource"))
        assertTrue(config.contains("currentSchemaVersion ="))
        assertTrue(migration.contains("if (currentVersion < 8)"))
        assertTrue(migration.contains("migrateV7ToV8()"))
        assertTrue(migration.contains("CREATE TABLE IF NOT EXISTS remote_news_source"))
        assertTrue(migration.contains("SettingKeys.remoteNewsBaseUrl"))
        assertTrue(migration.contains("SettingKeys.remoteNewsApiToken"))
        assertTrue(migration.contains("INSERT INTO remote_news_source (name, base_url, api_token, enabled, created_at, updated_at)"))
        assertTrue(migration.contains("VALUES ('远程新闻'"))
        assertTrue(migration.contains("normalizeTopArticlesTodayUrl(rawBaseUrl)"))
        assertTrue(migration.contains("${'$'}{baseUrl.sqlEscaped()}"))
        assertTrue(migration.contains("${'$'}{apiToken.sqlEscaped()}"))
        assertTrue(migration.contains("1,"))
    }

    @Test
    fun remoteNewsSourceRepositoryProvidesCrudMethods() {
        val repoFile = java.io.File("../shared/src/commonMain/kotlin/com/dailysatori/data/repository/RemoteNewsSourceRepository.kt")
        val diModule = java.io.File("../shared/src/commonMain/kotlin/com/dailysatori/di/SharedModule.kt").readText()

        assertTrue(repoFile.exists())
        val repo = repoFile.readText()
        assertTrue(repo.contains("class RemoteNewsSourceRepository"))
        assertTrue(repo.contains("fun getAll()"))
        assertTrue(repo.contains("fun getEnabled()"))
        assertTrue(repo.contains("fun save("))
        assertTrue(repo.contains("fun delete("))
        assertTrue(diModule.contains("RemoteNewsSourceRepository"))
    }

    @Test
    fun remoteNewsSettingsSupportMultipleSources() {
        val viewModel = java.io.File("src/main/kotlin/com/dailysatori/ui/feature/settings/remotenews/RemoteNewsSettingsViewModel.kt").readText()
        val screen = java.io.File("src/main/kotlin/com/dailysatori/ui/feature/settings/remotenews/RemoteNewsSettingsScreen.kt").readText()

        assertTrue(viewModel.contains("RemoteNewsSourceRepository"))
        assertTrue(viewModel.contains("RemoteNewsService"))
        assertTrue(viewModel.contains("sources: List<Remote_news_source>"))
        assertTrue(viewModel.contains("isEditing: Boolean"))
        assertTrue(viewModel.contains("editingId"))
        assertTrue(viewModel.contains("name: String"))
        assertTrue(viewModel.contains("baseUrl: String"))
        assertTrue(viewModel.contains("legacyApiToken: String"))
        assertTrue(viewModel.contains("enabled: Boolean"))
        assertTrue(viewModel.contains("isSaving: Boolean"))
        assertTrue(viewModel.contains("isTesting: Boolean"))
        assertTrue(viewModel.contains("message: String?"))
        assertTrue(viewModel.contains("updateName"))
        assertTrue(viewModel.contains("updateBaseUrl"))
        assertFalse(viewModel.contains("updateToken"))
        assertTrue(viewModel.contains("updateEnabled"))
        assertTrue(viewModel.contains("openAdd"))
        assertTrue(viewModel.contains("openEdit"))
        assertTrue(viewModel.contains("closeEditor"))
        assertTrue(viewModel.contains("fun load()"))
        assertTrue(viewModel.contains("fun save()"))
        assertTrue(viewModel.contains("deleteSource"))
        assertTrue(viewModel.contains("fun testConnection()"))
        assertTrue(viewModel.contains("sourceRepo.save"))
        assertTrue(viewModel.contains("sourceRepo.delete"))
        assertTrue(viewModel.contains("legacyApiToken = source.api_token"))
        assertTrue(viewModel.contains("sourceRepo.save(editingId, name, baseUrl, legacyApiToken, enabled, form.historyStrategy.dbValue)"))
        assertTrue(viewModel.contains("remoteNewsService.probeSourceFeed(config.value)"))
        assertTrue(viewModel.contains("result.value.message to false"))
        assertFalse(viewModel.contains("syncSourceArticles("), "the test link never starts a sync")
        assertTrue(viewModel.contains("if (baseUrl.isBlank())"))
        assertTrue(viewModel.contains("try"))
        assertTrue(viewModel.contains("catch"))
        assertTrue(viewModel.contains("startsWith(\"http://\")"))
        assertTrue(viewModel.contains("startsWith(\"https://\")"))
        val saveBody = viewModel.substringAfter("fun save()").substringBefore("fun deleteSource")
        val testConnectionBody = viewModel.substringAfter("fun testConnection()")
        val savingStateIndex = saveBody.indexOf("it.copy(isSaving = true,")
        val testingStateIndex = testConnectionBody.indexOf("it.copy(isTesting = true,")
        assertTrue(savingStateIndex >= 0 && savingStateIndex < saveBody.indexOf("viewModelScope.launch(Dispatchers.IO)"))
        assertTrue(testingStateIndex >= 0 && testingStateIndex < testConnectionBody.indexOf("viewModelScope.launch(Dispatchers.IO)"))
        assertTrue(screen.contains("viewModel::updateName"))
        assertTrue(screen.contains("完整 URL"))
        assertFalse(screen.contains("Token（可选）"))
        assertTrue(screen.contains("新增远程新闻"))
        assertTrue(screen.contains("onClick = viewModel::openAdd"))
        assertTrue(screen.contains("RemoteNewsSourceListPage"))
        assertTrue(screen.contains("RemoteNewsSourceEditorPage"))
        assertTrue(screen.contains("RemoteNewsStatusPill"))
        assertTrue(screen.contains("RemoteNewsSyncProgressBox"))
        assertTrue(screen.contains("onSync = { viewModel.syncSource(source.id) }"))
        assertTrue(screen.contains("RemoteNewsSourceHint"))
        assertTrue(screen.contains("RemoteNewsTestResult(message = message, isError = state.isError)"))
        assertFalse(screen.contains("PasswordVisualTransformation"))
        assertFalse(screen.contains("VisualTransformation"))
        assertTrue(screen.contains("填写完整 RSS 地址"))
        assertTrue(screen.contains("state.isEditing"))
        assertTrue(screen.contains("state.sources"))
        assertTrue(screen.contains("viewModel.openEdit(source)"))
        assertTrue(screen.contains("stringResource(R.string.settings_delete)"))
        assertTrue(screen.contains("source.name"))
        assertTrue(screen.contains("source.base_url"))
    }

    @Test
    fun remoteArticleDetailUsesReadableArticleLayout() {
        val screen = java.io.File("src/main/kotlin/com/dailysatori/ui/feature/remotenews/RemoteArticleDetailScreen.kt").readText()

        assertFalse(screen.contains("MarkdownTabPager"))
        assertFalse(screen.contains("MagazineArticleTabSelector"))
        assertTrue(screen.contains("RemoteArticleOriginalBottomSheet("))
        assertTrue(screen.contains("ArticleOriginalMenuItem(dismiss, onOriginalClick)"))
        assertTrue(screen.contains("MoreActionsIcon"))
        assertTrue(screen.contains("原文"))
        assertTrue(screen.contains("ArticleReadingTitle("))
        assertTrue(screen.contains("ArticleReaderBody("))
        assertFalse(screen.contains("MagazineArticleHeader("))
        assertFalse(screen.contains("MagazineArticleBody("))
        assertTrue(screen.contains("MarkdownStyles.remoteArticleTypography()"))
        assertTrue(screen.contains("MarkdownStyles.remoteArticlePadding()"))
        assertTrue(screen.contains("Modifier.padding(horizontal = Spacing.l, vertical = Spacing.s)"))
        assertFalse(screen.contains("RemoteArticleHeroCard"))
        assertFalse(screen.contains("RemoteArticleMetaChips"))
        assertFalse(screen.contains("RemoteArticleViewpointsSection"))
        assertFalse(screen.contains("RemoteArticleContentSection"))
        assertFalse(screen.contains("RemoteArticleOriginalLinkCard"))
        assertFalse(screen.contains("Text(article.url.orEmpty(), style = MaterialTheme.typography.bodySmall)"))
    }

    @Test
    fun articleDetailsUseSingleSummaryStreamAndOriginalSheets() {
        val localDetail = java.io.File("src/main/kotlin/com/dailysatori/ui/feature/article/ArticleDetailScreen.kt").readText()
        val remoteDetail = java.io.File("src/main/kotlin/com/dailysatori/ui/feature/remotenews/RemoteArticleDetailScreen.kt").readText()

        assertFalse(localDetail.contains("MarkdownTabPager("))
        assertFalse(remoteDetail.contains("MarkdownTabPager("))
        assertFalse(localDetail.contains("MagazineArticleTabSelector("))
        assertFalse(remoteDetail.contains("MagazineArticleTabSelector("))
        assertTrue(localDetail.contains("ArticleOriginalBottomSheet("))
        assertTrue(remoteDetail.contains("RemoteArticleOriginalBottomSheet("))
        assertTrue(localDetail.contains("ArticleOriginalMenuItem(dismiss, onOriginalClick)"))
        assertTrue(remoteDetail.contains("ArticleOriginalMenuItem(dismiss, onOriginalClick)"))
        assertFalse(localDetail.contains("ArticleMarkdownTabRow"))
        assertFalse(localDetail.contains("private fun ArticleTabRow"))
        assertFalse(localDetail.contains("private fun ArticleMarkdownTabRow"))
        assertFalse(remoteDetail.contains("private fun RemoteArticleTabRow"))
        assertTrue(localDetail.contains("MoreActionsIcon"))
        assertTrue(remoteDetail.contains("MoreActionsIcon"))
        assertTrue(remoteDetail.contains("MarkdownStyles.remoteArticleTypography()"))
    }

    @Test
    fun releaseWorkflowValidatesTagAgainstMainAndGradleVersion() {
        val workflow = java.io.File("../.github/workflows/android-release.yml").readText()

        assertTrue(workflow.contains("Validate release tag"))
        assertTrue(workflow.contains("git merge-base --is-ancestor"))
        assertTrue(workflow.contains("origin/main"))
        assertTrue(workflow.contains("versionName"))
        assertTrue(workflow.contains("TAG_VERSION=\"${'$'}{GITHUB_REF_NAME#v}\""))
        assertTrue(workflow.contains("Version mismatch"))
    }

    @Test
    fun releaseSkillUsesGitPushTagWorkflow() {
        val skill = java.io.File("../.opencode/skill/release-version/SKILL.md").readText()

        assertTrue(skill.contains("app/build.gradle.kts"))
        assertTrue(skill.contains("git push origin main \"v${'$'}{current_version}\""))
        assertFalse(skill.contains("gh release create"))
        assertFalse(skill.contains("不使用 `git push`"))
    }

    @Test
    fun unifiedNewsCollectsAllEnabledRemoteSourcesOnly() {
        val service = java.io.File("../shared/src/commonMain/kotlin/com/dailysatori/service/unifiednews/UnifiedNewsSummaryService.kt").readText()
        val models = java.io.File("../shared/src/commonMain/kotlin/com/dailysatori/service/unifiednews/UnifiedNewsModels.kt").readText()

        assertTrue(service.contains("remoteNewsSourceRepo.getEnabled()"))
        assertTrue(service.contains("remoteArticleSyncRepo.getMappingsBySourceDate"))
        assertFalse(service.contains("collectCrayfishNews"))
        assertFalse(service.contains("CrayfishNewsService"))
        assertFalse(models.contains("CRAYFISH_GENERAL"))
        assertFalse(models.contains("CRAYFISH_DJI"))
        assertTrue(models.contains("REMOTE_ARTICLE(\"remote_article\", \"R\")"))
    }

    @Test
    fun unifiedNewsRemoteArticleSourcesPersistConfiguredRemoteSourceId() {
        val service = java.io.File("../shared/src/commonMain/kotlin/com/dailysatori/service/unifiednews/UnifiedNewsSummaryService.kt").readText()

        assertTrue(service.contains("sourceFilename = remoteNewsSourceRouteKey(source.id)"))
        assertTrue(service.contains("fun remoteNewsSourceRouteKey(id: Long): String = \"remote_news_source:${'$'}id\""))
    }

    @Test
    fun unifiedNewsRemoteArticleCitationUsesPersistedRemoteSourceIdWithLegacyFallback() {
        val viewModel = java.io.File("src/main/kotlin/com/dailysatori/ui/feature/unifiednews/UnifiedNewsViewModel.kt").readText()
        val di = java.io.File("src/main/kotlin/com/dailysatori/core/di/ViewModelModule.kt").readText()
        val repo = java.io.File("../shared/src/commonMain/kotlin/com/dailysatori/data/repository/RemoteNewsSourceRepository.kt").readText()

        assertTrue(viewModel.contains("data class RemoteArticle(val id: Long, val remoteSourceId: Long?)"))
        assertTrue(viewModel.contains("parseRemoteNewsSourceRouteKey(filename)"))
        assertTrue(viewModel.contains("openRemoteArticle(target.id, target.remoteSourceId, token)"))
        assertTrue(viewModel.contains("remoteNewsSourceRepo.getById(remoteSourceId)"))
        assertTrue(viewModel.contains("if (remoteSourceId != null && source == null)"))
        assertTrue(viewModel.contains("远程新闻源不存在或已删除"))
        assertTrue(viewModel.contains("remoteConfigOrSetError(token)"))
        val configBody = viewModel.substringAfter("private fun remoteConfigOrSetError").substringBefore("\n}\n")
        val missingSourceBranch = configBody.substringAfter("if (remoteSourceId != null && source == null)").substringBefore("val baseUrl")
        assertFalse(missingSourceBranch.contains("SettingKeys.remoteNewsBaseUrl"))
        assertFalse(missingSourceBranch.contains("SettingKeys.remoteNewsApiToken"))
        assertTrue(repo.contains("fun getById(id: Long)"))
        assertTrue(di.contains("UnifiedNewsViewModel("))
        assertTrue(di.contains("remoteArticleFavoriteService = get()"))
    }

    @Test
    fun mcpArticleSearchPreservesFavoriteFirstRepositoryOrdering() {
        val registry = java.io.File("../shared/src/commonMain/kotlin/com/dailysatori/service/mcp/McpToolRegistry.kt").readText()

        assertTrue(registry.contains("sortByTimestamp: Boolean = true"))
        assertTrue(registry.contains("searchWithKeywords(keyword, sortByTimestamp = false) { kw -> articleRepo.searchFavoriteFirstSync(kw) }"))
        assertTrue(registry.contains("if (!sortByTimestamp) return results"))
        assertTrue(registry.contains("val keywords = aiSearchDatabaseKeywords(keyword)"))
        assertTrue(registry.contains("searchWithKeywords(keyword) { kw -> diaryRepo.searchSync(kw) }"))
        assertTrue(registry.contains("searchWithKeywords(keyword) { kw -> bookRepo.searchSync(kw) }"))
        assertTrue(registry.contains("searchWithKeywords(keyword) { kw -> viewpointRepo.searchByContentSync(kw) }"))
    }

    @Test
    fun unifiedNewsPromptUsesOnlyRemoteAndFavoriteCitationExamples() {
        val prompt = java.io.File("../shared/src/commonMain/kotlin/com/dailysatori/service/unifiednews/UnifiedNewsPrompt.kt").readText()

        assertTrue(prompt.contains("- 标题：1-3 句完整总结"))
        assertTrue(prompt.contains("远程来源的标题可保留原题"))
        assertFalse(prompt.contains("[C1]"))
        assertFalse(prompt.contains("小龙虾来源"))
    }

    @Test
    fun unifiedNewsMainLoadKeepsDailyGenerationButDisplaysHistoryList() {
        val schema = java.io.File("../shared/src/commonMain/sqldelight/com/dailysatori/shared/db/DailySatori.sq").readText()
        val repo = java.io.File("../shared/src/commonMain/kotlin/com/dailysatori/data/repository/UnifiedNewsSummaryRepository.kt").readText()
        val viewModel = java.io.File("src/main/kotlin/com/dailysatori/ui/feature/unifiednews/UnifiedNewsViewModel.kt").readText()

        assertTrue(schema.contains("selectUnifiedNewsSummaryByDate"))
        assertTrue(repo.contains("fun getByDate(summaryDate: String)"))
        assertTrue(repo.contains("fun getByDateFlow(summaryDate: String)"))
        assertTrue(viewModel.contains("dailyUnifiedNewsWindowFor"))
        assertTrue(viewModel.contains("observeHeadlineFeed(summaryRepo, needsHistory"))
        assertFalse(viewModel.contains("visibleSummaryLimit"))
    }



    @Test
    fun unifiedNewsFailureAndEmptyPreserveExistingDailyContentAndSourcesForRestart() {
        val source = java.io.File("../shared/src/commonMain/kotlin/com/dailysatori/service/unifiednews/UnifiedNewsSummaryService.kt").readText()
        val repository = java.io.File("../shared/src/commonMain/kotlin/com/dailysatori/data/repository/UnifiedNewsSummaryRepository.kt").readText()

        assertTrue(repository.contains("existing.content"))
        assertTrue(repository.contains("generatedAt = existing.generated_at ?: existing.updated_at"))
        assertTrue(source.contains("summaryRepo.preserveExistingContent("))
    }

    @Test
    fun unifiedNewsServicePersistsEmptyWindowWithoutAiCall() {
        val source = java.io.File("../shared/src/commonMain/kotlin/com/dailysatori/service/unifiednews/UnifiedNewsSummaryService.kt").readText()

        assertTrue(source.contains("status = UnifiedNewsSummaryStatus.EMPTY.value"))
        assertTrue(source.contains("当前时间窗口暂无足够可靠的新闻内容可总结"))
        assertFalse(source.contains("skip the AI call"))
    }

    @Test
    fun unifiedNewsServiceSanitizesUnknownCitationsAndFailsUngroundedContent() {
        val source = java.io.File("../shared/src/commonMain/kotlin/com/dailysatori/service/unifiednews/UnifiedNewsSummaryService.kt").readText()

        assertTrue(source.contains("sanitizeGeneratedUnifiedNewsContent(content, preparedSources)"))
        assertTrue(source.contains("hasValidCitationTokens(sanitizedContent, preparedSources)"))
        assertTrue(source.contains("UnifiedNewsSummaryStatus.FAILED.value"))
    }

    @Test
    fun unifiedNewsSummaryServicePreparesSourcesBeforeAiPromptAndRejectsUngroundedOutput() {
        val source = java.io.File("../shared/src/commonMain/kotlin/com/dailysatori/service/unifiednews/UnifiedNewsSummaryService.kt").readText()

        assertTrue(source.contains("val preparedSources = prepareUnifiedNewsSources("))
        assertTrue(source.contains("if (preparedSources.isEmpty()) return persistEmpty(window, warnings, persistGuard)"))
        assertTrue(source.contains("buildUnifiedNewsPrompt(window, preparedSources)"))
        assertTrue(source.contains("sanitizeGeneratedUnifiedNewsContent(content, preparedSources)"))
        assertTrue(source.contains("hasValidCitationTokens(sanitizedContent, preparedSources)"))
        assertTrue(source.contains("AI 返回内容缺少有效来源引用"))
        assertFalse(source.contains("val invalid = invalidCitationTokens(content, sources)"))
    }

    @Test
    fun unifiedNewsPartialFailureWarningIsUserFacingAndNonTechnical() {
        val source = java.io.File("../shared/src/commonMain/kotlin/com/dailysatori/service/unifiednews/UnifiedNewsSummaryService.kt").readText()

        assertTrue(source.contains("部分新闻来源暂时不可用，本次汇总基于已获取内容生成"))
        assertFalse(source.contains("skip the AI call"))
    }

    @Test
    fun unifiedNewsAllSourceFailurePersistsEmptySummaryInsteadOfFailingTheDay() {
        val source = java.io.File("../shared/src/commonMain/kotlin/com/dailysatori/service/unifiednews/UnifiedNewsSummaryService.kt").readText()

        assertTrue(source.contains("catch (e: Exception)"))
        assertTrue(source.contains("Unified news source collection failed"))
        assertTrue(source.contains("return saveFailure(window, emptyList(), warnings, \"新闻来源收集失败，请稍后重试\", persistGuard = persistGuard)"))
        assertFalse(source.contains("if (sources.isEmpty() && warnings.isNotEmpty())"))
        assertTrue(source.contains("if (sources.isEmpty()) return persistEmpty(window, warnings, persistGuard)"))
        assertTrue(source.contains("getLatestMappingsBySource"))
    }

    @Test
    fun remoteSnapshotFallbackIsBoundedToThreeDays() {
        val day = 24 * 60 * 60 * 1000L
        assertTrue(isRecentUnifiedNewsSnapshot(lastSeenAt = 10 * day, windowStartMs = 12 * day))
        assertFalse(isRecentUnifiedNewsSnapshot(lastSeenAt = 8 * day - 1, windowStartMs = 12 * day))
    }

    @Test
    fun budgetUnifiedNewsSourcesLimitsCountAndContentLength() {
        val remote = (1..18).map { index ->
            UnifiedNewsSourceItem(
                refKey = "R$index",
                sourceType = UnifiedNewsSourceType.REMOTE_ARTICLE,
                title = "source $index",
                summary = "summary $index with enough detail for useful source filtering",
                content = "x".repeat(60),
                sourceTime = 1000L - index,
            )
        }
        val favorites = (1..17).map { index ->
            UnifiedNewsSourceItem(
                refKey = "F$index",
                sourceType = UnifiedNewsSourceType.LOCAL_FAVORITE,
                title = "favorite source $index",
                summary = "favorite summary $index with enough detail for useful source filtering",
                content = "x".repeat(60),
                sourceTime = 500L - index,
            )
        }

        val budgeted = budgetUnifiedNewsSources(remote + favorites, maxSources = 30, maxContentChars = 12)

        assertEquals(30, budgeted.size)
        assertTrue(budgeted.all { it.content.length <= 12 })
        assertEquals("F12", budgeted.last().refKey)
    }

    @Test
    fun prepareUnifiedNewsSourcesDropsBlankAndLowContentItems() {
        val sources = listOf(
            UnifiedNewsSourceItem(
                refKey = "R1",
                sourceType = UnifiedNewsSourceType.REMOTE_ARTICLE,
                title = " ",
                summary = "valid summary with enough detail",
                content = "valid content with enough detail",
            ),
            UnifiedNewsSourceItem(
                refKey = "R2",
                sourceType = UnifiedNewsSourceType.REMOTE_ARTICLE,
                title = "短内容",
                summary = "短",
                content = "少",
            ),
            UnifiedNewsSourceItem(
                refKey = "F1",
                sourceType = UnifiedNewsSourceType.LOCAL_FAVORITE,
                title = "有效收藏",
                summary = "这是一条包含足够信息量的收藏摘要",
                content = "这是一条包含足够信息量的收藏正文，用来参与每日汇总。",
            ),
        )

        val prepared = prepareUnifiedNewsSources(sources, minTextChars = 20)

        assertEquals(listOf("有效收藏"), prepared.map { it.title })
    }

    @Test
    fun prepareUnifiedNewsSourcesDeduplicatesUrlAndTitleSourceKeepingRicherItem() {
        val sources = listOf(
            UnifiedNewsSourceItem(
                refKey = "R1",
                sourceType = UnifiedNewsSourceType.REMOTE_ARTICLE,
                sourceUrl = "https://example.com/same",
                title = "同一新闻",
                summary = "短摘要但有效",
                content = "短正文但有效内容超过阈值",
            ),
            UnifiedNewsSourceItem(
                refKey = "R2",
                sourceType = UnifiedNewsSourceType.REMOTE_ARTICLE,
                sourceUrl = "https://example.com/same",
                title = "同一新闻更新",
                summary = "更完整摘要，解释了事件的上下文和影响",
                content = "更完整正文，包含更多事实、背景、影响以及后续观察点。",
            ),
            UnifiedNewsSourceItem(
                refKey = "R3",
                sourceType = UnifiedNewsSourceType.REMOTE_ARTICLE,
                title = "重复标题",
                summary = "第一条重复标题摘要，信息量较少",
                content = "第一条重复标题正文，信息量较少。",
            ),
            UnifiedNewsSourceItem(
                refKey = "R4",
                sourceType = UnifiedNewsSourceType.REMOTE_ARTICLE,
                title = "重复标题",
                summary = "第二条重复标题摘要，信息量明显更多，保留这一条",
                content = "第二条重复标题正文，信息量明显更多，包含更多细节，应当保留。",
            ),
        )

        val prepared = prepareUnifiedNewsSources(sources, minTextChars = 10)

        assertEquals(setOf("同一新闻更新", "重复标题"), prepared.map { it.title }.toSet())
        assertTrue(prepared.single { it.title == "重复标题" }.content.contains("应当保留"))
    }

    @Test
    fun prepareUnifiedNewsSourcesDeduplicatesSameTitleAndSourceWithDifferentUrls() {
        val sources = listOf(
            UnifiedNewsSourceItem(
                refKey = "R1",
                sourceType = UnifiedNewsSourceType.REMOTE_ARTICLE,
                sourceUrl = "https://example.com/first",
                title = "同一标题",
                summary = "较短摘要但已经足够",
                content = "较短正文但已经超过阈值。",
            ),
            UnifiedNewsSourceItem(
                refKey = "R2",
                sourceType = UnifiedNewsSourceType.REMOTE_ARTICLE,
                sourceUrl = "https://example.com/second",
                title = "同一标题",
                summary = "更完整摘要，包含事件背景、影响范围和后续观察点",
                content = "更完整正文，包含事件背景、影响范围和后续观察点，应当保留这一条。",
            ),
        )

        val prepared = prepareUnifiedNewsSources(sources, minTextChars = 10)

        assertEquals(1, prepared.size)
        assertEquals("R2", prepared.single().refKey)
        assertEquals("https://example.com/second", prepared.single().sourceUrl)
    }

    @Test
    fun prepareUnifiedNewsSourcesMergesConnectedDuplicateIdentities() {
        val sources = listOf(
            UnifiedNewsSourceItem(
                refKey = "R1",
                sourceType = UnifiedNewsSourceType.REMOTE_ARTICLE,
                sourceUrl = "https://example.com/url-1",
                title = "桥接标题 A",
                summary = "第一条桥接摘要信息量足够",
                content = "第一条桥接正文信息量足够。",
            ),
            UnifiedNewsSourceItem(
                refKey = "R2",
                sourceType = UnifiedNewsSourceType.REMOTE_ARTICLE,
                sourceUrl = "https://example.com/url-2",
                title = "桥接标题 B",
                summary = "第二条桥接摘要信息量足够",
                content = "第二条桥接正文信息量足够。",
            ),
            UnifiedNewsSourceItem(
                refKey = "R3",
                sourceType = UnifiedNewsSourceType.REMOTE_ARTICLE,
                sourceUrl = "https://example.com/url-1",
                title = "桥接标题 B",
                summary = "第三条桥接摘要更加完整，连接前两条重复身份",
                content = "第三条桥接正文更加完整，连接相同 URL 和相同标题，应当只保留这一条。",
            ),
        )

        val prepared = prepareUnifiedNewsSources(sources, minTextChars = 10)

        assertEquals(1, prepared.size)
        assertEquals("R3", prepared.single().refKey)
        assertEquals("桥接标题 B", prepared.single().title)
    }

    @Test
    fun prepareUnifiedNewsSourcesKeepsDiscardedBridgeIdentitiesConnected() {
        val sources = listOf(
            UnifiedNewsSourceItem(
                refKey = "R1",
                sourceType = UnifiedNewsSourceType.REMOTE_ARTICLE,
                sourceUrl = "https://example.com/url-1",
                title = "桥接标题 A",
                summary = "最丰富摘要，包含完整背景、影响和后续观察点",
                content = "最丰富正文，包含完整背景、影响和后续观察点，应该代表整个连接重复组。",
            ),
            UnifiedNewsSourceItem(
                refKey = "R2",
                sourceType = UnifiedNewsSourceType.REMOTE_ARTICLE,
                sourceUrl = "https://example.com/url-2",
                title = "桥接标题 A",
                summary = "较短摘要足够有效",
                content = "较短正文足够有效。",
            ),
            UnifiedNewsSourceItem(
                refKey = "R3",
                sourceType = UnifiedNewsSourceType.REMOTE_ARTICLE,
                sourceUrl = "https://example.com/url-2",
                title = "桥接标题 C",
                summary = "另一条较短摘要足够有效",
                content = "另一条较短正文足够有效。",
            ),
        )

        val prepared = prepareUnifiedNewsSources(sources, minTextChars = 10)

        assertEquals(1, prepared.size)
        assertEquals("R1", prepared.single().refKey)
        assertEquals("桥接标题 A", prepared.single().title)
    }

    @Test
    fun prepareUnifiedNewsSourcesLimitsPerSourceTypeBeforeGlobalBudget() {
        val remote = (1..8).map { index ->
            UnifiedNewsSourceItem(
                refKey = "R$index",
                sourceType = UnifiedNewsSourceType.REMOTE_ARTICLE,
                title = "远程新闻 $index",
                summary = "远程摘要 $index 信息量充足",
                content = "远程正文 $index 信息量充足，用来验证来源预算不会被单一来源占满。",
                sourceTime = 1000L - index,
            )
        }
        val favorites = (1..2).map { index ->
            UnifiedNewsSourceItem(
                refKey = "F$index",
                sourceType = UnifiedNewsSourceType.LOCAL_FAVORITE,
                title = "收藏新闻 $index",
                summary = "收藏摘要 $index 信息量充足",
                content = "收藏正文 $index 信息量充足，用来验证收藏来源会被保留。",
                sourceTime = 2000L - index,
            )
        }

        val prepared = prepareUnifiedNewsSources(
            sources = remote + favorites,
            maxSources = 5,
            maxPerSourceType = 3,
            minTextChars = 10,
        )

        assertEquals(5, prepared.size)
        assertEquals(3, prepared.count { it.sourceType == UnifiedNewsSourceType.REMOTE_ARTICLE })
        assertEquals(2, prepared.count { it.sourceType == UnifiedNewsSourceType.LOCAL_FAVORITE })
    }

    @Test
    fun defaultBudgetUnifiedNewsSourcesLimitsPerSourceTypeBeforeGlobalBudget() {
        val remote = (1..30).map { index ->
            UnifiedNewsSourceItem(
                refKey = "R$index",
                sourceType = UnifiedNewsSourceType.REMOTE_ARTICLE,
                title = "默认预算远程新闻 $index",
                summary = "默认预算远程摘要 $index 信息量充足",
                content = "默认预算远程正文 $index 信息量充足，用来验证默认预算不会被远程来源占满。",
                sourceTime = 3000L - index,
            )
        }
        val favorites = (1..4).map { index ->
            UnifiedNewsSourceItem(
                refKey = "F$index",
                sourceType = UnifiedNewsSourceType.LOCAL_FAVORITE,
                title = "默认预算收藏新闻 $index",
                summary = "默认预算收藏摘要 $index 信息量充足",
                content = "默认预算收藏正文 $index 信息量充足，用来验证默认预算会保留收藏来源。",
                sourceTime = 1000L - index,
            )
        }

        val budgeted = budgetUnifiedNewsSources(remote + favorites)

        assertEquals(22, budgeted.size)
        assertEquals(18, budgeted.count { it.sourceType == UnifiedNewsSourceType.REMOTE_ARTICLE })
        assertEquals(4, budgeted.count { it.sourceType == UnifiedNewsSourceType.LOCAL_FAVORITE })
    }

    @Test
    fun defaultUnifiedNewsBudgetKeepsEnoughDailyFileContent() {
        val sources = listOf(
            UnifiedNewsSourceItem(
                refKey = "R1",
                sourceType = UnifiedNewsSourceType.REMOTE_ARTICLE,
                title = "daily file",
                summary = "summary",
                content = "x".repeat(8_000),
            ),
        )

        val budgeted = budgetUnifiedNewsSources(sources)

        assertTrue(budgeted.first().content.length >= 6_000)
    }

    @Test
    fun unifiedNewsServiceHandlesSourceCollectionFailure() {
        val source = java.io.File("../shared/src/commonMain/kotlin/com/dailysatori/service/unifiednews/UnifiedNewsSummaryService.kt").readText()

        assertTrue(source.contains("collectSources(window, warnings, ignoreSourceTimeFilter)"))
        assertTrue(source.contains("catch (e: Exception)"))
        assertTrue(source.contains("saveFailure(window"))
    }

    @Test
    fun unifiedNewsServiceReadsOneLocalSnapshotPerConfiguredRemoteSource() {
        val source = java.io.File("../shared/src/commonMain/kotlin/com/dailysatori/service/unifiednews/UnifiedNewsSummaryService.kt").readText()

        assertTrue(source.contains("remoteNewsSourceRepo.getEnabled().forEach"))
        assertTrue(source.contains("getMappingsBySourceDate(source.id, window.summaryDate)"))
        assertFalse(source.contains("MAX_DIGEST_PAGES"))
        assertFalse(source.contains("pagination.next"))
    }

    @Test
    fun remoteNewsServiceFetchesTheConfiguredFeedUrlAsRss() = runBlocking {
        val source = java.io.File("../shared/src/commonMain/kotlin/com/dailysatori/service/remotenews/RemoteNewsService.kt").readText()

        assertTrue(source.contains("fun fetchSourceArticles"))
        assertTrue(source.contains("val feedUrl = entryUrl(config)"))
        assertTrue(
            Regex("""fetchFeedDocument\s*\(\s*config\s*,\s*feedUrl\s*,\s*feedUrl\s*,\s*timeoutMillis\s*,\s*maxBytes\b""")
                .containsMatchIn(source),
            "fetchSourceArticles must delegate to fetchFeedDocument with the configured entry URL, timeout and byte budget",
        )
        assertTrue(source.contains("parseRemoteFeedArticles"))
        assertTrue(source.contains("if (config.token.isNotBlank() && remoteFeedSameOrigin(url, entryUrl)) bearerAuth(config.token)"))
        assertFalse(source.contains("fun fetchTopArticlesToday"))
        assertFalse(source.contains("buildTopArticlesTodayUrl"))
        assertTrue(source.contains("externalApiRootFromRemoteNewsUrl"))

        // Behavioral contract: exact URL + query preserved, bearer token sent on same origin, RSS parsed under limit and maxBytes.
        val requestedUrls = mutableListOf<String>()
        val authHeaders = mutableListOf<String?>()
        val feedXml = """<?xml version="1.0" encoding="UTF-8"?>
            <rss version="2.0"><channel><title>Tech Feed</title>
            <item><guid>a1</guid><title>Article One</title><link>https://news.example.test/p/1</link><description>Summary 1</description></item>
            <item><guid>a2</guid><title>Article Two</title><link>https://news.example.test/p/2</link><description>Summary 2</description></item>
            </channel></rss>"""
        val client = HttpClient(MockEngine { request ->
            requestedUrls += request.url.toString()
            authHeaders += request.headers[HttpHeaders.Authorization]
            respond(
                content = feedXml,
                status = HttpStatusCode.OK,
                headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Xml.toString()),
            )
        })
        val service = RemoteNewsService(client)
        val configuredUrl = "https://news.example.test/rss.xml?channel=ai&lang=zh"
        val ok = service.fetchSourceArticles(
            config = RemoteNewsConfigValues(configuredUrl, "feed-secret-token"),
            limit = 1,
        )
        assertTrue(ok is RemoteNewsResult.Success, "expected success but got $ok")
        assertEquals(listOf(configuredUrl), requestedUrls)
        assertEquals(listOf<String?>("Bearer feed-secret-token"), authHeaders)
        assertEquals(1, ok.value.articles.size)
        assertEquals("Article One", ok.value.articles.single().title)
        assertNull(ok.value.pagination.next)

        val tooLarge = service.fetchSourceArticles(
            config = RemoteNewsConfigValues(configuredUrl, ""),
            limit = 5,
            maxBytes = 32,
        )
        assertTrue(tooLarge is RemoteNewsResult.Failure && tooLarge.code == "too_large", "expected too_large but got $tooLarge")
    }

    @Test
    fun unifiedNewsServiceCollectsConfiguredRemoteArticleSnapshots() {
        val source = java.io.File("../shared/src/commonMain/kotlin/com/dailysatori/service/unifiednews/UnifiedNewsSummaryService.kt").readText()

        assertTrue(source.contains("collectConfiguredRemoteArticles"))
        assertTrue(source.contains("remoteArticleSyncRepo.getMappingsBySourceDate"))
        assertTrue(source.contains("mappings.mapNotNull"))
        assertFalse(source.contains("remoteNewsService.fetchDigests"))
        assertFalse(source.contains("remoteNewsService.fetchArticles"))
        assertTrue(source.contains("UnifiedNewsSourceType.REMOTE_ARTICLE"))
        assertTrue(source.contains("ignoreSourceTimeFilter = true"))
    }

    @Test
    fun remoteDigestArticleCollectionDeduplicatesDuplicateArticles() {
        val window = unifiedNewsWindowFor(
            key = UnifiedNewsWindowKey.DAILY,
            dueAt = Instant.parse("2026-05-17T16:00:00Z"),
            timeZone = zone,
        )
        val duplicate = RemoteArticle(
            id = 42,
            title = "duplicate",
            url = "https://example.com/a",
            summary = "summary",
            processedAt = "2026-05-17T10:00:00Z",
        )

        val sources = remoteDigestArticlesToUnifiedSources(
            digests = listOf(RemoteDigest(id = 1, articles = listOf(duplicate, duplicate.copy()))),
            window = window,
            ignoreSourceTimeFilter = true,
        )

        assertEquals(1, sources.size)
        assertEquals(UnifiedNewsSourceType.REMOTE_ARTICLE, sources.single().sourceType)
    }

    @Test
    fun remoteDigestArticlesUseDigestGeneratedTimeFallback() {
        val window = unifiedNewsWindowFor(
            key = UnifiedNewsWindowKey.DAILY,
            dueAt = Instant.parse("2026-05-17T16:00:00Z"),
            timeZone = zone,
        )
        val article = RemoteArticle(id = 42, title = "fallback", summary = "summary")

        val sources = remoteDigestArticlesToUnifiedSources(
            digests = listOf(RemoteDigest(id = 1, generatedAt = "2026-05-17T10:00:00Z", articles = listOf(article))),
            window = window,
            ignoreSourceTimeFilter = true,
        )

        assertEquals(Instant.parse("2026-05-17T10:00:00Z").toEpochMilliseconds(), sources.single().sourceTime)
    }

    @Test
    fun unifiedNewsServiceDoesNotFetchCrayfishCategoriesForGeneration() {
        val source = java.io.File("../shared/src/commonMain/kotlin/com/dailysatori/service/unifiednews/UnifiedNewsSummaryService.kt").readText()

        assertFalse(source.contains("category = \"general\""))
        assertFalse(source.contains("category = \"dji\""))
        assertFalse(source.contains("collectCrayfish"))
    }

    @Test
    fun crayfishNewsServiceSupportsArticleListAndDetailEndpoints() {
        val models = java.io.File("../shared/src/commonMain/kotlin/com/dailysatori/service/crayfishnews/CrayfishNewsModels.kt").readText()
        val service = java.io.File("../shared/src/commonMain/kotlin/com/dailysatori/service/crayfishnews/CrayfishNewsService.kt").readText()

        assertTrue(models.contains("data class CrayfishArticleListResponse"))
        assertTrue(models.contains("data class CrayfishArticle"))
        assertTrue(service.contains("arrayOf(\"news\", category)"))
        assertFalse(service.contains("builder.parameters.append(\"category\", category)"))
        assertTrue(service.contains("fun fetchArticleList"))
        assertTrue(service.contains("fun fetchArticle("))
        assertTrue(service.contains("buildUrl(config.baseUrl, \"news\", category, date, \"articles\")"))
        assertTrue(service.contains("buildUrl(config.baseUrl, \"news\", category, date, \"articles\", articleId)"))
    }

    @Test
    fun crayfishRequestsSendBrowserUserAgent() {
        val service = java.io.File("../shared/src/commonMain/kotlin/com/dailysatori/service/crayfishnews/CrayfishNewsService.kt").readText()

        assertTrue(service.contains("private const val CrayfishUserAgent"))
        assertTrue(service.contains("Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/537.36"))
        assertTrue(service.contains("header(HttpHeaders.UserAgent, CrayfishUserAgent)"))
        assertTrue(service.contains("private fun HttpRequestBuilder.crayfishAuth"))
    }

    @Test
    fun unifiedNewsKeepsCrayfishArticleRouteKeyForLegacyCitationsOnly() {
        val source = java.io.File("../shared/src/commonMain/kotlin/com/dailysatori/service/unifiednews/UnifiedNewsSummaryService.kt").readText()

        assertTrue(source.contains("crayfishArticleRouteKey"))
        assertFalse(source.contains("fetchArticleList"))
        assertFalse(source.contains("sourceFilename = crayfishArticleRouteKey"))
    }

    @Test
    fun unifiedNewsWarningsPrefixConfiguredRemoteSourceName() {
        val source = java.io.File("../shared/src/commonMain/kotlin/com/dailysatori/service/unifiednews/UnifiedNewsSummaryService.kt").readText()

        assertTrue(source.contains("warnRemoteSourceFailure(warnings, source.name"))
        assertTrue(source.contains("log.w { \"${'$'}sourceName: ${'$'}message\" }"))
        assertTrue(source.contains("部分新闻来源暂时不可用，本次汇总基于已获取内容生成"))
        assertFalse(source.contains("小龙虾 ${'$'}category 列表为空"))
    }

    @Test
    fun unifiedNewsWorkerUsesOneTimeWorkAndSchedulesStartup() {
        val worker = java.io.File("src/main/kotlin/com/dailysatori/core/worker/UnifiedNewsWorker.kt").readText()
        val queue = java.io.File("src/main/kotlin/com/dailysatori/core/task/UnifiedNewsRefreshQueue.kt").readText()
        val app = java.io.File("src/main/kotlin/com/dailysatori/DailySatoriApplication.kt").readText()

        assertTrue(worker.contains("OneTimeWorkRequestBuilder<UnifiedNewsWorker>"))
        assertTrue(worker.contains("setInitialDelay"))
        assertTrue(worker.contains("enqueueDailySummaryTask"))
        assertTrue(worker.contains("unifiedNewsWorkerMode(inputData.getString(KEY_MODE))"))
        assertTrue(queue.contains("AsyncTaskType.remote_news_fetch.name"))
        assertTrue(queue.contains("unifiedNewsGenerateTaskPayloadJson"))
        assertTrue(worker.contains("else -> Result.failure()"))
        assertTrue(app.contains("UnifiedNewsScheduler(this@DailySatoriApplication).ensureScheduled("))
    }

    @Test
    fun unifiedNewsStartupDoesNotEnqueueSeparateImmediateBackfillWork() {
        val worker = java.io.File("src/main/kotlin/com/dailysatori/core/worker/UnifiedNewsWorker.kt").readText()

        assertTrue(worker.contains("fun ensureScheduled("))
        assertFalse(worker.contains("WorkNameBackfill"))
        assertFalse(worker.contains("unified-news-backfill"))
        // Startup may catch up the current due window, but must not replay historical ones.
        assertTrue(worker.contains("unifiedNewsCatchUpWorkName(latestDueUnifiedNewsWindow(now))"))
    }

    @Test
    fun unifiedNewsNextWorkRequestSetsDueModeAndDelay() {
        val request = buildUnifiedNewsNextWorkRequest(Instant.parse("2026-05-16T01:00:00Z"))

        assertTrue(request.workSpec.initialDelay > 0L)
        assertEquals(UnifiedNewsWorker.MODE_DUE, request.workSpec.input.getString(UnifiedNewsWorker.KEY_MODE))
    }

    @Test
    fun unifiedNewsBackfillWorkRequestSetsBackfillMode() {
        val request = buildUnifiedNewsBackfillWorkRequest()

        assertEquals(UnifiedNewsWorker.MODE_BACKFILL, request.workSpec.input.getString(UnifiedNewsWorker.KEY_MODE))
    }

    @Test
    fun crayfishNewsListAppendsRequestedLimitQueryParameter() {
        val service = java.io.File("../shared/src/commonMain/kotlin/com/dailysatori/service/crayfishnews/CrayfishNewsService.kt").readText()

        assertTrue(service.contains("parameters.append(\"limit\", limit.toString())"))
        assertTrue(service.contains("URLBuilder"))
    }

    @Test
    fun crayfishNewsListDecodesCategoryEndpointShapes() {
        val itemArray = """[{"filename":"2026-05-17-news-summary.md","generated":"2026-05-17T08:00:00Z"}]"""
        val itemObject = """{"items":[{"filename":"2026-05-17-news-summary.md","generated":"2026-05-17T08:00:00Z"}]}"""
        val categoryObject = """{"general":[{"filename":"2026-05-17-news-summary.md","generated":"2026-05-17T08:00:00Z"}]}"""

        assertEquals("2026-05-17-news-summary.md", decodeCrayfishNewsListResponse(itemArray, "general").general.single().filename)
        assertEquals("2026-05-17-news-summary.md", decodeCrayfishNewsListResponse(itemObject, "general").general.single().filename)
        assertEquals("2026-05-17-news-summary.md", decodeCrayfishNewsListResponse(categoryObject, "general").general.single().filename)
    }

    @Test
    fun unifiedNewsWorkerRetryPolicyDoesNotRetryPermanentFailures() {
        val missingConfig = UnifiedNewsGenerationResult(false, UnifiedNewsSummaryStatus.FAILED, "请先配置 AI 服务")
        val invalidCitation = UnifiedNewsGenerationResult(false, UnifiedNewsSummaryStatus.FAILED, "无效引用: R99")
        val worker = java.io.File("src/main/kotlin/com/dailysatori/core/worker/UnifiedNewsWorker.kt").readText()

        assertFalse(shouldRetryUnifiedNews(missingConfig))
        assertFalse(shouldRetryUnifiedNews(invalidCitation))
        assertTrue(worker.contains("message.startsWith(\"AI \")"))
    }

    @Test
    fun unifiedNewsWorkerRetryPolicyHonorsStructuredAiFailureKind() {
        val rateLimited = UnifiedNewsGenerationResult(
            false, UnifiedNewsSummaryStatus.FAILED,
            "AI 总结生成失败：AI HTTP 429：服务限流，已暂停请求并等待冷却", retryable = true,
        )
        val authFailed = UnifiedNewsGenerationResult(
            false, UnifiedNewsSummaryStatus.FAILED,
            "AI 总结生成失败：AI HTTP 401：认证或权限失败，请检查 AI 配置", retryable = false,
        )

        assertTrue(shouldRetryUnifiedNews(rateLimited))
        assertFalse(shouldRetryUnifiedNews(authFailed))
    }

    @Test
    fun unifiedNewsWorkerRetryPolicyRetriesTransientFailuresOnly() {
        val transient = UnifiedNewsGenerationResult(false, UnifiedNewsSummaryStatus.FAILED, "network timeout")
        val success = UnifiedNewsGenerationResult(true, UnifiedNewsSummaryStatus.SUCCESS)

        assertTrue(shouldRetryUnifiedNews(transient))
        assertFalse(shouldRetryUnifiedNews(success))
    }

    @Test
    fun openAiCompatibleSummariesUseRawChatCompletionPath() {
        val source = java.io.File("../shared/src/commonMain/kotlin/com/dailysatori/service/ai/AiService.kt").readText()

        assertTrue(source.contains("rawOpenAiTextCompletion"))
        assertTrue(source.contains("buildOpenAiTextCompletionMessages"))
        assertTrue(source.contains("extractOpenAiTextCompletionContent"))
    }

    @Test
    fun homeTabsAreReducedAndFirstTabIsUnifiedNews() {
        val home = java.io.File("src/main/kotlin/com/dailysatori/ui/feature/home/HomeScreen.kt").readText()

        assertTrue(home.contains("TabItem(\"今日\""))
        assertTrue(home.contains("TabItem(\"日记\""))
        assertFalse(home.contains("TabItem(\"文章\""))
        assertFalse(home.contains("TabItem(\"远程新闻\""))
        assertFalse(home.contains("TabItem(\"设置\""))
        assertTrue(home.contains("UnifiedNewsScreen"))
        assertTrue(home.contains("selectedIndex !in tabs.indices"))
        assertTrue(home.contains("selectedIndex = 0"))
        assertTrue(home.contains("else -> UnifiedNewsScreen"))
    }

    @Test
    fun unifiedNewsUiRemovesCrayfishDistinction() {
        val screen = unifiedNewsFeatureUiSource()
        val viewModel = java.io.File("src/main/kotlin/com/dailysatori/ui/feature/unifiednews/UnifiedNewsViewModel.kt").readText()
        val contentFormat = java.io.File("src/main/kotlin/com/dailysatori/ui/feature/unifiednews/UnifiedNewsContentFormat.kt").readText()
        val viewModelModule = java.io.File("src/main/kotlin/com/dailysatori/core/di/ViewModelModule.kt").readText()
        val settings = java.io.File("src/main/kotlin/com/dailysatori/ui/feature/settings/SettingsScreen.kt").readText()
        val citationText = java.io.File("src/main/kotlin/com/dailysatori/ui/feature/unifiednews/CitationText.kt").readText()

        assertTrue(screen.contains("R.string.news_manual_tab"))
        assertTrue(screen.contains("R.string.news_favorites_tab"))
        assertFalse(screen.contains("CrayfishNewsScreen"))
        assertFalse(screen.contains("RemoteNewsScreen"))
        assertFalse(screen.contains("UnifiedNewsPage.REMOTE_NEWS"))
        assertFalse(screen.contains("小龙虾新闻"))
        assertFalse(screen.contains("MenuItem(\"远程新闻\""))
        assertFalse(screen.contains("crayfishTitleOverrides"))
        assertFalse(screen.contains("isCrayfish"))
        assertFalse(viewModel.contains("REMOTE_NEWS"))
        assertFalse(viewModel.contains("CrayfishArticle"))
        assertFalse(viewModel.contains("CrayfishGeneral"))
        assertFalse(viewModel.contains("CrayfishDji"))
        assertFalse(viewModel.contains("CrayfishNewsService"))
        assertFalse(viewModel.contains("crayfishConfigOrSetError"))
        assertFalse(viewModel.contains("parseCrayfishArticleRouteKey"))
        assertFalse(viewModel.contains("selectedCrayfish"))
        assertFalse(screen.contains("CrayfishNewsDetailScreen"))
        assertFalse(screen.contains("CrayfishArticleDetailScreen"))
        assertFalse(screen.contains("crayfishArticleMarkdown"))
        assertFalse(screen.contains("plainCrayfishArticleText"))
        assertFalse(contentFormat.contains("小龙虾文章"))
        assertFalse(contentFormat.contains("小龙虾新闻"))
        assertFalse(contentFormat.contains("crayfish_general"))
        assertFalse(contentFormat.contains("crayfish_dji"))
        assertFalse(viewModelModule.contains("CrayfishNewsViewModel"))
        assertFalse(viewModelModule.contains("CrayfishNewsSettingsViewModel"))
        assertFalse(settings.contains("CRAYFISH_NEWS_SETTINGS"))
        assertFalse(settings.contains("小龙虾新闻设置"))
        assertTrue(settings.contains("SettingsPage.REMOTE_NEWS -> RemoteNewsSettingsScreen"))
        val sourcesEntry = settingsHomeEntries.single { it.title == "settings_design.sources" }
        assertEquals(SettingsPage.CONTENT_SOURCES, sourcesEntry.destination.page)
        assertTrue(SettingsPage.REMOTE_NEWS in SettingsPage.HOT_NEWS.groupPages())
        assertTrue(searchSettings("remote news") { it }.any {
            it.destination.page == SettingsPage.REMOTE_NEWS
        })
        assertFalse(screen.substringAfter("private fun SkeletonLine").substringBefore("private fun UnifiedNewsMenu").contains("14.dp"))
        assertFalse(unifiedNewsBriefingCardSource().substringAfter("internal fun TodayUnifiedNewsCard").contains("1.dp"))
        assertFalse(citationText.substringAfter("private fun UnifiedNewsBulletItem").substringBefore("private fun unifiedNewsDisplayBlocks").contains("6.dp"))
        assertFalse(screen.substringAfter("private fun UnifiedNewsMenu").contains("设置"))
        assertFalse(screen.contains("生成/更新当日新闻"))
        assertFalse(screen.contains("刷新/重新生成"))

        val articleList = java.io.File("src/main/kotlin/com/dailysatori/ui/feature/article/ArticleListScreen.kt").readText()
        val articleVm = java.io.File("src/main/kotlin/com/dailysatori/ui/feature/article/ArticlesViewModel.kt").readText()
        assertTrue(articleList.contains("showFavoritesOnly: Boolean = false"))
        assertTrue(articleVm.contains("fun setFavoritesOnly"))
    }

    @Test
    fun mainPagesUseConsistentHeadersWithoutDuplicateProfileEntry() {
        val scaffold = java.io.File("src/main/kotlin/com/dailysatori/ui/component/scaffold/AppScaffold.kt").readText()
        val diary = java.io.File("src/main/kotlin/com/dailysatori/ui/feature/diary/DiaryScreen.kt").readText()
        val books = java.io.File("src/main/kotlin/com/dailysatori/ui/feature/book/BooksScreen.kt").readText()
        val news = java.io.File("src/main/kotlin/com/dailysatori/ui/feature/unifiednews/UnifiedNewsSummaryContent.kt").readText()
        val mySpace = java.io.File("src/main/kotlin/com/dailysatori/ui/feature/myspace/MySpaceScreen.kt").readText()

        assertTrue(diary.contains("isMainPage = true"))
        assertTrue(books.contains("isMainPage = true"))
        listOf(diary, books).forEach {
            assertFalse(it.contains("onMyNavigationClick ="))
            assertFalse(it.contains("myNavigationLabel ="))
        }
        assertTrue(scaffold.contains("MainPageHeader("))
        assertTrue(news.contains("PageActions("))
        assertTrue(news.contains("AssistantTopBarAction()"))
        assertTrue(mySpace.contains("AppScaffold("))
        assertTrue(mySpace.contains("isMainPage = true"))
        assertTrue(diary.contains("onOpenTranscriptionSettings = onMyClick"))
        assertTrue(mySpace.contains("Icons.Outlined.Settings, onClick = onSettings"))
    }

    @Test
    fun unifiedNewsSettingsBackReturnsToSummary() {
        val unified = java.io.File("src/main/kotlin/com/dailysatori/ui/feature/unifiednews/UnifiedNewsScreen.kt").readText()

        val settingsRoute = unified.requiredSubstringAfter("UnifiedNewsPage.SETTINGS -> SettingsScreen(")
            .requiredSubstringBefore("\n        )")
        assertTrue(settingsRoute.contains("onBack = { viewModel.switchPage(UnifiedNewsPage.SUMMARY) }"))
    }

    @Test
    fun unifiedNewsSourceTabsExposeLocalNewsAndInlineRefreshWithoutDuplicateMenuActions() {
        val screen = unifiedNewsFeatureUiSource()
        val viewModel = java.io.File("src/main/kotlin/com/dailysatori/ui/feature/unifiednews/UnifiedNewsViewModel.kt").readText()
        val menuBody = screen.requiredSubstringAfter("private fun UnifiedNewsMenu").requiredSubstringBefore("private fun MenuItem")
        val sourceSwitcher = unifiedNewsSourceSwitcherSource().requiredSubstringAfter("internal fun UnifiedNewsSourceSwitcher")
        val refreshBody = viewModel.requiredSubstringAfter("fun refreshSelectedSource()").requiredSubstringBefore("fun refreshSelectedRemoteSource")
        val localSourceBody = viewModel.requiredSubstringAfter("fun selectLocalArticlesSource()").requiredSubstringBefore("fun refreshSelectedSource")

        assertTrue(screen.contains("R.string.news_manual_tab"))
        assertTrue(screen.contains("UnifiedNewsSourceSelection.LocalArticles -> ArticleListScreen("))
        assertTrue(screen.contains("showTopBar = false"))
        assertTrue(sourceSwitcher.contains("state.remoteSources.forEach { source ->"))
        assertTrue(sourceSwitcher.contains("viewModel.selectRemoteSource(source)"))
        assertTrue(sourceSwitcher.contains("viewModel::selectLocalArticlesSource"))
        assertFalse(localSourceBody.contains("UnifiedNewsPage.LOCAL_ARTICLES"))
        assertFalse(menuBody.contains("本地文章"))
        assertFalse(menuBody.contains("生成/更新当日新闻"))
        assertTrue(sourceSwitcher.contains("Icons.Default.Refresh"))
        assertTrue(refreshBody.contains("UnifiedNewsSourceSelection.Summary"))
        assertTrue(refreshBody.contains("regenerateCurrentWindow()"))
        assertTrue(refreshBody.contains("UnifiedNewsSourceSelection.RemoteSource"))
        assertTrue(refreshBody.contains("refreshSelectedRemoteSource()"))
        assertTrue(refreshBody.contains("incrementLocalArticleRefreshRequest()"))
        assertTrue(screen.contains("refreshRequestKey = pageState.localArticleRefreshRequestKey"))
        assertFalse(screen.contains("今日文章"))
        assertFalse(screen.contains("共 ${'$'}{articles.size} 篇"))
    }

    @Test
    fun unifiedNewsLocalTabRefreshTriggersEmbeddedArticleListRefresh() {
        val screen = java.io.File("src/main/kotlin/com/dailysatori/ui/feature/unifiednews/UnifiedNewsScreen.kt").readText()
        val viewModel = java.io.File("src/main/kotlin/com/dailysatori/ui/feature/unifiednews/UnifiedNewsViewModel.kt").readText()
        val articleList = java.io.File("src/main/kotlin/com/dailysatori/ui/feature/article/ArticleListScreen.kt").readText()
        val refreshBody = viewModel.requiredSubstringAfter("fun refreshSelectedSource()").requiredSubstringBefore("fun refreshSelectedRemoteSource")

        assertTrue(viewModel.contains("localArticleRefreshRequestKey"))
        assertTrue(refreshBody.contains("UnifiedNewsSourceSelection.LocalArticles -> incrementLocalArticleRefreshRequest()"))
        assertTrue(screen.contains("refreshRequests[selectedKey] = state.localArticleRefreshRequestKey"))
        assertTrue(screen.contains("refreshRequestKey = pageState.localArticleRefreshRequestKey"))
        assertTrue(articleList.contains("refreshRequestKey: Int = 0"))
        assertTrue(articleList.contains("LaunchedEffect(refreshRequestKey)"))
        assertTrue(articleList.contains("if (refreshRequestKey > 0) viewModel.refreshArticles()"))
    }

    @Test
    fun articleListPullRefreshUsesOneShotSnapshotWithoutReplacingLiveCollection() {
        val articleVm = java.io.File("src/main/kotlin/com/dailysatori/ui/feature/article/ArticlesViewModel.kt").readText()
        val refreshBody = articleVm.requiredSubstringAfter("fun refreshArticles()").requiredSubstringBefore("fun search(query: String)")

        assertFalse(refreshBody.contains("loadJob?.cancel()"))
        assertFalse(refreshBody.contains("flow.collect"))
        assertTrue(refreshBody.contains("articlesSnapshotFor(_state.value)"))
        assertTrue(refreshBody.contains("isRefreshing = false"))
    }

    @Test
    fun unifiedNewsSourceSwitcherKeepsRefreshButtonFixedOutsideScrollableTabs() {
        val screen = unifiedNewsSourceSwitcherSource()
        val switcher = screen.requiredSubstringAfter("internal fun UnifiedNewsSourceSwitcher").requiredSubstringBefore("internal fun UnifiedNewsSourceTabs")
        val tabs = screen.requiredSubstringAfter("internal fun UnifiedNewsSourceTabs")

        assertTrue(switcher.contains("UnifiedNewsSourceTabs("))
        assertTrue(switcher.contains("Modifier.weight(1f)"))
        assertTrue(switcher.contains("IconButton(onClick = viewModel::refreshSelectedSource)"))
        assertFalse(switcher.substringAfter("IconButton(onClick = viewModel::refreshSelectedSource)").contains("horizontalScroll"))
        assertTrue(tabs.contains("horizontalScroll(rememberScrollState())"))
        assertFalse(tabs.contains("IconButton(onClick = viewModel::refreshSelectedSource)"))
    }

    @Test
    fun unifiedNewsCompactHeaderKeepsRefreshActionVisible() {
        val screen = java.io.File("src/main/kotlin/com/dailysatori/ui/feature/unifiednews/UnifiedNewsScreen.kt").readText()
        val header = java.io.File("src/main/kotlin/com/dailysatori/ui/component/appbar/HomeCompactHeader.kt").readText()

        assertTrue(screen.contains("onRefresh = viewModel::refreshSelectedSource"))
        assertTrue(header.contains("onRefresh: (() -> Unit)? = null"))
        assertTrue(header.contains("PageAction(\"刷新\", Icons.Default.Refresh, onClick = it)"))
    }

    @Test
    fun unifiedNewsPromptRequestsCompactHeadlineOverview() {
        val prompt = buildUnifiedNewsPrompt(
            window = UnifiedNewsWindow(UnifiedNewsWindowKey.DAILY, "2026-05-27", 0L, 1L),
            sources = listOf(
                UnifiedNewsSourceItem(
                    refKey = "R1",
                    sourceType = UnifiedNewsSourceType.REMOTE_ARTICLE,
                    sourceId = 1,
                    title = "AI 新闻",
                    summary = "AI 摘要",
                    content = "AI 正文内容足够长，用于生成封面导语。",
                ),
            ),
        )

        assertTrue(prompt.contains("## 今日要闻"))
        assertTrue(prompt.contains("100–150"))
        assertTrue(prompt.contains("2–3"))
        assertTrue(prompt.indexOf("## 今日要闻") < prompt.indexOf("## 今日要点"))
    }

    @Test
    fun unifiedNewsSummaryDoesNotExposeSourceWarningsToReaders() {
        val screen = unifiedNewsScreenSource()
        val cardBody = unifiedNewsBriefingCardSource().requiredSubstringAfter("internal fun TodayUnifiedNewsCard")
        val menuBody = screen.requiredSubstringAfter("private fun UnifiedNewsMenu")

        assertFalse(screen.contains("UnifiedNewsStatusBanner"))
        assertFalse(menuBody.contains("summaryError"))
        assertFalse(menuBody.contains("sourceWarnings"))
        assertFalse(cardBody.contains("source_warnings"))
    }

    @Test
    fun unifiedNewsBackgroundGenerationDoesNotDisplayLoadingUi() {
        val screen = java.io.File("src/main/kotlin/com/dailysatori/ui/feature/unifiednews/UnifiedNewsScreen.kt").readText()

        assertFalse(screen.contains("UnifiedNewsGeneratingSkeleton"))
        assertTrue(screen.contains("SnackbarHost("))
        assertFalse(unifiedNewsSummaryContentSource().contains("LinearProgressIndicator("))
    }

    @Test
    fun unifiedNewsSummaryUsesMarkdownRendererForReadableFormatting() {
        val citationText = java.io.File("src/main/kotlin/com/dailysatori/ui/feature/unifiednews/CitationText.kt").readText()
        assertTrue(citationText.contains("com.mikepenz.markdown.m3.Markdown"))
        assertTrue(citationText.contains("Markdown("))
        assertTrue(citationText.contains("UnifiedNewsBulletItem"))
        assertTrue(citationText.contains("flushMarkdownBuffer"))
        val bulletBody = citationText.substringAfter("private fun UnifiedNewsBulletItem").substringBefore("private fun unifiedNewsDisplayBlocks")
        assertFalse(bulletBody.contains("Surface("))
        assertFalse(bulletBody.contains("Card("))
        assertTrue(bulletBody.contains("Box("))
        assertTrue(bulletBody.contains("CircleShape"))
        assertTrue(citationText.contains("Column(modifier = modifier"))
        assertFalse(citationText.contains("FlowRow("))
    }

    @Test
    fun unifiedNewsContentFormatRemovesGeneratedTitle() {
        val markdown = "# 今日统一新闻总结\n\n## 重点速览\n- 新闻 [C1]"

        assertEquals("## 🗞️ 重点速览\n- 新闻 [C1]", displayUnifiedNewsMarkdown(markdown))
    }

    @Test
    fun unifiedNewsContentFormatRemovesBlankLinesBetweenListItems() {
        val markdown = "## 值得关注\n- 第四条 [C4]\n\n- 第五条 [C5]\n\n普通段落\n\n- 新列表 [C6]"

        assertEquals(
            "## 🗞️ 值得关注\n- 第四条 [C4]\n- 第五条 [C5]\n\n普通段落\n\n- 新列表 [C6]",
            displayUnifiedNewsMarkdown(markdown),
        )
    }

    @Test
    fun unifiedNewsContentFormatNormalizesCitationLinesToBullets() {
        val markdown = "## AI\nOpenAI 发布更新 [C1]\n1. Claude Code 增强 [R2]\n\n## 体育\n赛事结果 [C3]"

        assertEquals(
            "## 🤖 AI\n- OpenAI 发布更新 [C1]\n- Claude Code 增强 [R2]\n\n## 🏅 体育\n- 赛事结果 [C3]",
            displayUnifiedNewsMarkdown(markdown),
        )
    }

    @Test
    fun unifiedNewsBulletItemsUseSofterButReadableTextColor() {
        val citationText = java.io.File("src/main/kotlin/com/dailysatori/ui/feature/unifiednews/CitationText.kt").readText()
        val bulletBody = citationText.substringAfter("private fun UnifiedNewsBulletItem").substringBefore("private fun unifiedNewsDisplayBlocks")

        assertTrue(bulletBody.contains("color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.78f)"))
        assertFalse(bulletBody.contains("color = MaterialTheme.colorScheme.onSurfaceVariant"))
    }

    @Test
    fun unifiedNewsCitationsDoNotUseCrayfishSpecificTitleOverrides() {
        val screen = java.io.File("src/main/kotlin/com/dailysatori/ui/feature/unifiednews/UnifiedNewsScreen.kt").readText()
        val citationText = java.io.File("src/main/kotlin/com/dailysatori/ui/feature/unifiednews/CitationText.kt").readText()

        assertFalse(screen.contains("crayfishTitleOverrides"))
        assertFalse(screen.contains("source.source_type.startsWith(\"crayfish_\")"))
        assertFalse(screen.contains("titleOverrides ="))
        assertTrue(citationText.contains("titleOverrides: Map<String, String> = emptyMap()"))
        assertTrue(citationText.contains("titleOverrides[block.citation] ?: block.text"))
    }

    @Test
    fun unifiedNewsTitleOverridesStripMarkdownMarkers() {
        val citationText = java.io.File("src/main/kotlin/com/dailysatori/ui/feature/unifiednews/CitationText.kt").readText()

        assertTrue(citationText.contains("plainUnifiedNewsListText"))
        assertTrue(citationText.contains("plainUnifiedNewsListText(titleOverrides[block.citation] ?: block.text)"))
    }

    @Test
    fun unifiedNewsSummaryCardUsesMagazineCoverStructureWithoutStatTiles() {
        val screen = unifiedNewsBriefingCardSource()
        val cardBody = screen.requiredSubstringAfter("internal fun TodayUnifiedNewsCard")

        assertTrue(cardBody.contains("unifiedNewsBriefingContent(summary.content)"))
        assertTrue(cardBody.contains("UnifiedNewsMagazineCover"))
        assertTrue(cardBody.contains("UnifiedNewsMagazineStoryList"))
        assertTrue(cardBody.contains("UnifiedNewsBriefingSourceRow(sources)"))
        assertFalse(cardBody.contains("UnifiedNewsBriefingStats"))
        assertFalse(screen.contains("private fun UnifiedNewsBriefingStats"))
        assertFalse(screen.contains("private fun UnifiedNewsBriefingStatTile"))
        assertFalse(screen.contains("UnifiedNewsBriefingStatTile(\"来源\""))
        assertFalse(screen.contains("UnifiedNewsBriefingStatTile(\"重点\""))
        assertFalse(screen.contains("UnifiedNewsBriefingStatTile(\"引用\""))
    }

    @Test
    fun unifiedNewsContentFormatHidesCitationTokensButKeepsLinks() {
        val markdown = "- 新闻 A [C1]\n- 新闻 B [R2]"

        assertEquals("daily-satori-citation://C1", unifiedNewsCitationUrl("C1"))
        assertEquals(
            "- [新闻 A](daily-satori-citation://C1)\n- [新闻 B](daily-satori-citation://R2)",
            unifiedNewsMarkdownWithCitationLinks(markdown),
        )
    }

    @Test
    fun unifiedNewsContentFormatRemovesStandaloneCitationTokens() {
        assertEquals("普通句子", visibleUnifiedNewsTextWithoutCitation("普通句子 [C29]"))
        assertEquals("- 列表内容", visibleUnifiedNewsTextWithoutCitation("- 列表内容 [R3]"))
        assertEquals("- OpenAI 发布 Model Spec", visibleUnifiedNewsTextWithoutCitation("- **OpenAI 发布 Model Spec** [R3]"))
    }

    @Test
    fun unifiedNewsSummaryLineExposesPrimaryCitationForWholeLineClick() {
        assertEquals("R2", primaryCitationInUnifiedNewsLine("* 重点新闻正文 [R2]"))
        assertEquals("C12", primaryCitationInUnifiedNewsLine("- 小龙虾新闻 [C12] [R2]"))
        assertNull(primaryCitationInUnifiedNewsLine("## 重点速览"))
    }

    @Test
    fun unifiedNewsPromptDoesNotAskForDuplicateTitle() {
        val prompt = java.io.File("../shared/src/commonMain/kotlin/com/dailysatori/service/unifiednews/UnifiedNewsPrompt.kt").readText()

        assertFalse(prompt.contains("# 今日统一新闻总结"))
        assertTrue(prompt.contains("不要输出总标题"))
    }

    @Test
    fun unifiedNewsPromptUsesDailyBriefingSections() {
        val prompt = java.io.File("../shared/src/commonMain/kotlin/com/dailysatori/service/unifiednews/UnifiedNewsPrompt.kt").readText()

        assertFalse(prompt.contains("输出结构使用：## 重点速览、## 值得关注"))
        assertTrue(prompt.contains("## 今日要点"))
        assertTrue(prompt.contains("## 重要变化"))
        assertTrue(prompt.contains("## 值得关注"))
        assertTrue(prompt.contains("优先做跨来源综合"))
    }

    @Test
    fun unifiedNewsPromptRequiresMarkdownBulletItems() {
        val prompt = buildUnifiedNewsPrompt(
            window = UnifiedNewsWindow(UnifiedNewsWindowKey.DAILY, "2026-05-17", 0L, 1L),
            sources = listOf(
                UnifiedNewsSourceItem(
                    refKey = "R1",
                    sourceType = UnifiedNewsSourceType.REMOTE_ARTICLE,
                    title = "OpenAI 公布 Model Spec",
                    summary = "OpenAI 公布 Model Spec",
                ),
            ),
        )

        assertTrue(prompt.contains("其他二级标题下面使用 Markdown 无序列表"))
        assertTrue(prompt.contains("- 标题：1-3 句完整总结"))
    }

    @Test
    fun unifiedNewsPromptRequiresGroundedConciseDailyBriefing() {
        val prompt = java.io.File("../shared/src/commonMain/kotlin/com/dailysatori/service/unifiednews/UnifiedNewsPrompt.kt").readText()

        assertTrue(prompt.contains("不要编造事实"))
        assertTrue(prompt.contains("每个关键判断都必须带引用"))
        assertTrue(prompt.contains("不要只复述标题"))
        assertTrue(prompt.contains("如果来源不足以支持可靠判断"))
    }

    @Test
    fun unifiedNewsLocalRemoteSnapshotsAreUsedDirectlyForPrompt() {
        val source = java.io.File("../shared/src/commonMain/kotlin/com/dailysatori/service/unifiednews/UnifiedNewsSummaryService.kt").readText()

        assertTrue(source.contains("getMappingsBySourceDate"))
        assertTrue(source.contains("mappings.mapNotNull"))
        assertFalse(source.contains("fetchDigestArticleSources"))
        assertFalse(source.contains("fetchRemoteArticleDetails"))
        assertFalse(source.contains("remoteNewsService.fetchArticle(config, articleId)"))
        assertFalse(source.contains("remoteDigestArticlesToUnifiedSources(result.value.digests, window, ignoreSourceTimeFilter)"))
    }

    @Test
    fun unifiedNewsServiceDoesNotGenerateCrayfishPromptSources() {
        val source = java.io.File("../shared/src/commonMain/kotlin/com/dailysatori/service/unifiednews/UnifiedNewsSummaryService.kt").readText()

        assertFalse(source.contains("fetchArticleList"))
        assertFalse(source.contains("crayfishArticleToUnifiedSource"))
        assertFalse(source.contains("UnifiedNewsSourceType.CRAYFISH"))
    }

    @Test
    fun unifiedNewsSecondaryPagesReturnToSummaryAndLockFavorites() {
        val screen = unifiedNewsScreenSource()
        val articleList = java.io.File("src/main/kotlin/com/dailysatori/ui/feature/article/ArticleListScreen.kt").readText()

        assertTrue(screen.contains("BackHandler"))
        assertTrue(screen.contains("UnifiedNewsPage.SUMMARY"))
        assertTrue(articleList.contains("lockFavoritesFilter: Boolean = false"))
        assertTrue(screen.contains("lockFavoritesFilter = true"))
    }

    @Test
    fun unifiedNewsScreenStaysFocusedByDelegatingRoutingAndPageRendering() {
        val screen = unifiedNewsScreenSource()
        val body = screen
            .requiredSubstringAfter("fun UnifiedNewsScreen")
            .requiredSubstringBefore("@Composable\ninternal fun UnifiedNewsDetailRoute")

        assertTrue(body.lineSequence().count() <= 50)
        assertTrue(screen.contains("internal fun UnifiedNewsDetailRoute"))
        assertTrue(screen.contains("private fun UnifiedNewsMainPageRoute"))
        assertTrue(body.contains("UnifiedNewsDetailRoute"))
        assertTrue(body.contains("UnifiedNewsMainPageRoute"))
        assertTrue(body.contains("LaunchedEffect(state.navigationTarget)"))
        assertTrue(body.contains("onArticleClick(target.id)"))
    }

    @Test
    fun unifiedNewsViewModelGuardsLoadCollectorAndHandlesCitationClicks() {
        val viewModel = java.io.File("src/main/kotlin/com/dailysatori/ui/feature/unifiednews/UnifiedNewsViewModel.kt").readText()
        val screen = unifiedNewsSummaryContentSource()

        assertTrue(viewModel.contains("private var loadJob: Job?"))
        assertTrue(viewModel.contains("if (loadJob != null) return"))
        assertTrue(viewModel.contains("fun openCitation(source: Unified_news_source)"))
        assertTrue(viewModel.contains("fun openCitationSource"))
        val detail = java.io.File("src/main/kotlin/com/dailysatori/ui/feature/unifiednews/UnifiedNewsBriefingScreen.kt").readText()
        assertTrue(detail.contains("viewModel.openCitation(source)"))
    }

    @Test
    fun unifiedNewsSummaryRendersHeadlinesAndOpportunitiesInOneList() {
        val screen = unifiedNewsSummaryContentSource() + "\n" + unifiedNewsBriefingCardSource()
        val viewModel = java.io.File("src/main/kotlin/com/dailysatori/ui/feature/unifiednews/UnifiedNewsViewModel.kt").readText()

        assertTrue(screen.contains("DailyHeadlinesPreview(entry,"))
        assertTrue(screen.contains("itemsIndexed(recommendations,"))
        assertTrue(screen.contains("OpportunitySectionHeader"))
        assertFalse(screen.contains("Text(summary.title"))
        assertTrue(viewModel.contains("observeHeadlineFeed(summaryRepo, needsHistory"))
        assertFalse(viewModel.contains("summaries = listOfNotNull(displayed)"))
    }

    @Test
    fun unifiedNewsSummaryFeedHidesSourceCards() {
        val screen = unifiedNewsBriefingCardSource()
        val cardBody = screen.requiredSubstringAfter("internal fun TodayUnifiedNewsCard")

        assertTrue(screen.contains("TodayUnifiedNewsCard"))
        assertFalse(cardBody.contains("UnifiedNewsSourceCard"))
        assertFalse(cardBody.contains("Text(\"来源\""))
        assertFalse(cardBody.contains("sources.forEach"))
        assertFalse(screen.contains("加载更多"))
        assertFalse(screen.contains("LoadMoreWhenAtEnd"))
    }

    @Test
    fun unifiedNewsSummaryHeaderUsesSingleLineDateAndSourceCount() {
        val screen = unifiedNewsBriefingCardSource()
        val format = java.io.File("src/main/kotlin/com/dailysatori/ui/feature/unifiednews/UnifiedNewsContentFormat.kt").readText()

        assertTrue(format.contains("unifiedNewsSummaryTitle"))
        assertTrue(format.contains("年"))
        assertTrue(format.contains("月"))
        assertTrue(format.contains("日总结"))
        assertTrue(screen.contains("unifiedNewsSummaryTitle(summary.summary_date)"))
        assertFalse(screen.contains("Text(\"今日总结\""))
        assertFalse(screen.contains("unifiedNewsSummaryTimeLabel(summary.summary_date, summary.window_key)"))
    }

    @Test
    fun unifiedNewsSummaryCardDoesNotRenderErrorsInsideContent() {
        val screen = unifiedNewsBriefingCardSource()
        val cardBody = screen.requiredSubstringAfter("internal fun TodayUnifiedNewsCard")

        assertFalse(cardBody.contains("error_message"))
        assertFalse(cardBody.contains("source_warnings"))
        assertFalse(cardBody.contains("新闻来源提醒"))
    }

    @Test
    fun unifiedNewsMarkdownListSpacingIsComfortableForReading() {
        val styles = java.io.File("src/main/kotlin/com/dailysatori/ui/theme/MarkdownStyles.kt").readText()
        val reading = styles.substringAfter("fun readingTypography(): MarkdownTypography").substringBefore("fun summaryTypography")
        val typographyFrom = styles.substringAfter("private fun typographyFrom(").substringBefore("private fun headingStyle")

        assertTrue(reading.contains("body = readingTextStyle()"))
        assertTrue(styles.contains("private fun readingTextStyle(): TextStyle = MaterialTheme.typography.bodyLarge.copy(fontFamily = ContentFontFamily)"))
        assertTrue(styles.contains("private fun cardTextStyle(): TextStyle = MaterialTheme.typography.bodyMedium.copy(fontFamily = UiFontFamily)"))
        assertTrue(styles.contains("fun summaryTypography(): MarkdownTypography = cardTypography()"))
        assertTrue(styles.contains("fun compactTypography(): MarkdownTypography = cardTypography()"))
        assertTrue(typographyFrom.contains("ordered = body"))
        assertTrue(typographyFrom.contains("bullet = body"))
        assertTrue(typographyFrom.contains("list = body"))
        assertFalse(styles.contains("bodySize ="))
        assertFalse(styles.contains("bodyLine ="))
        assertFalse(styles.contains("list = TextStyle(\n            fontFamily = LatoFontFamily"))
    }

    @Test
    fun unifiedNewsSummaryDailyContentAvoidsVisibleBorderedBlock() {
        val screen = java.io.File("src/main/kotlin/com/dailysatori/ui/feature/unifiednews/UnifiedNewsScreen.kt").readText()
        val summaryCard = unifiedNewsBriefingCardSource().substringAfter("internal fun TodayUnifiedNewsCard")
            .substringBefore("@Composable\nprivate fun UnifiedNewsMagazineCover")

        assertFalse(screen.contains("UnifiedNewsGeneratingSkeleton"))
        assertFalse(summaryCard.contains("outlineVariant"))
        assertFalse(summaryCard.substringBefore("@Composable\nprivate fun UnifiedNewsMagazineCover").contains("border = BorderStroke"))
    }

    @Test
    fun unifiedNewsTransientStatesMatchBriefingCardSystem() {
        val screen = unifiedNewsScreenSource()
        val refreshMessage = java.io.File("src/main/kotlin/com/dailysatori/ui/component/news/NewsStatusBanner.kt").readText()

        assertTrue(screen.contains("NewsStatusBanner("))
        assertTrue(screen.contains("message = refreshMessage"))
        assertTrue(refreshMessage.contains("shape = RoundedCornerShape(Radius.l)"))
        assertTrue(refreshMessage.contains("color = MaterialTheme.colorScheme.surfaceContainerHighest"))
        assertTrue(refreshMessage.contains("border = BorderStroke(BorderWidth.s, MaterialTheme.colorScheme.outline)"))
        assertFalse(screen.contains("UnifiedNewsGeneratingSkeleton"))
    }

    @Test
    fun unifiedNewsBriefingCardAvoidsHeavyBordersAndBlueHeroBlock() {
        val screen = unifiedNewsBriefingCardSource()
        val cover = screen.substringAfter("private fun UnifiedNewsMagazineCover").substringBefore("@Composable\nprivate fun UnifiedNewsBriefingBadge")
        val storyRow = screen.substringAfter("private fun UnifiedNewsMagazineStoryRow").substringBefore("@Composable\nprivate fun UnifiedNewsBriefingFallback")
        val fallback = screen.substringAfter("private fun UnifiedNewsBriefingFallback").substringBefore("@OptIn(ExperimentalLayoutApi::class)")

        assertFalse(cover.contains("color = MaterialTheme.colorScheme.primaryContainer"))
        assertTrue(cover.contains("unifiedNewsSummaryTitle(summary.summary_date)"))
        assertTrue(cover.contains("style = MaterialTheme.typography.headlineSmall"))
        assertTrue(cover.contains("briefing.lead?.let"))
        assertTrue(storyRow.contains("HorizontalDivider"))
        assertFalse(storyRow.contains("border = BorderStroke"))
        assertFalse(storyRow.contains("Surface("))
        assertFalse(fallback.contains("border = BorderStroke"))
    }

    @Test
    fun unifiedNewsSummaryLoadKeepsPreviousSummariesVisible() {
        val screen = unifiedNewsSummaryContentSource()
        val viewModel = java.io.File("src/main/kotlin/com/dailysatori/ui/feature/unifiednews/UnifiedNewsViewModel.kt").readText()

        val detail = java.io.File("src/main/kotlin/com/dailysatori/ui/feature/unifiednews/UnifiedNewsBriefingScreen.kt").readText()
        assertTrue(detail.contains("state.sourcesBySummaryId[selectedId].orEmpty()"))
        assertTrue(viewModel.contains("dailyUnifiedNewsWindowFor"))
        assertTrue(detail.contains("viewModel.loadInitial(history = true)"))
    }



    @Test
    fun unifiedNewsSummaryDoesNotUseTimelinePagination() {
        val screen = unifiedNewsBriefingCardSource()
        val viewModel = java.io.File("src/main/kotlin/com/dailysatori/ui/feature/unifiednews/UnifiedNewsViewModel.kt").readText()

        assertFalse(viewModel.contains("visibleSummaryLimit"))
        assertFalse(viewModel.contains("fun loadMoreSummaries()"))
        assertFalse(screen.contains("take(state.visibleSummaryLimit)"))
        assertFalse(screen.contains("LoadMoreWhenAtEnd"))
        assertFalse(screen.contains("viewModel::loadMoreSummaries"))
    }

    @Test
    fun unifiedNewsSummaryCardsUseEditorialSeparation() {
        val screen = unifiedNewsBriefingCardSource()

        assertTrue(screen.contains("Card("))
        assertTrue(screen.contains("CardDefaults"))
        assertTrue(screen.contains("RoundedCornerShape(Radius.xl)"))
        assertFalse(screen.contains("border = BorderStroke"))
        assertTrue(screen.contains("${'$'}{sources.size} 个来源"))
        assertTrue(screen.contains("UnifiedNewsMagazineStoryRow"))
        assertFalse(screen.contains("UnifiedNewsSourceCard"))
    }

    @Test
    fun unifiedNewsFeedAvoidsTopGapAndSingleDailySummaryHasNoLoadMore() {
        val screen = unifiedNewsFeatureUiSource()
        val viewModel = java.io.File("src/main/kotlin/com/dailysatori/ui/feature/unifiednews/UnifiedNewsViewModel.kt").readText()

        assertFalse(viewModel.contains("visibleSummaryLimit"))
        assertFalse(screen.contains("加载更多..."))
        assertFalse(screen.contains("UnifiedNewsGeneratingSkeleton("))
        assertFalse(screen.contains("if (isRegenerating || !error.isNullOrBlank()) {\n            item"))
    }

    @Test
    fun unifiedNewsAutomaticRegenerationStaysSilentEvenWithoutCachedContent() {
        val screen = unifiedNewsSummaryContentSource()

        val scaffold = unifiedNewsScreenSource()
        assertFalse(scaffold.contains("UnifiedNewsGeneratingSkeleton("))
        assertFalse(screen.contains("LinearProgressIndicator("))
        assertFalse(scaffold.contains("UnifiedNewsStatusBanner("))
    }

    @Test
    fun unifiedNewsRegenerationKeepsPreviousHeadlinesReadable() {
        val screen = unifiedNewsSummaryContentSource()

        assertTrue(screen.contains("summaries.firstOrNull"))
        assertTrue(screen.contains("state.lastSuccessfulSummary"))
        assertFalse(screen.contains("summary.summary_date != state.regeneratingSummaryDate"))
        val scaffold = unifiedNewsScreenSource()
        assertFalse(scaffold.contains("UnifiedNewsGeneratingSkeleton("))
    }

    @Test
    fun unifiedNewsDetailLoadingAndFailureStayOnDetailSurface() {
        val screen = unifiedNewsScreenSource()
        val viewModel = java.io.File("src/main/kotlin/com/dailysatori/ui/feature/unifiednews/UnifiedNewsViewModel.kt").readText()
        val detailState = java.io.File("src/main/kotlin/com/dailysatori/ui/feature/unifiednews/UnifiedNewsDetailState.kt").readText()

        assertTrue(screen.contains("UnifiedNewsSourceDetailLoadingScreen("))
        assertTrue(screen.contains("UnifiedNewsSourceDetailErrorScreen("))
        assertTrue(screen.indexOf("state.navigationTarget != null && state.isLoading") < screen.indexOf("when (state.page)"))
        assertTrue(screen.indexOf("state.navigationTarget != null && state.error != null") < screen.indexOf("when (state.page)"))
        assertTrue(viewModel.contains("_state.update { it.withUnifiedNewsDetailRequestStarted(target) }"))
        assertTrue(detailState.contains("navigationTarget = target"))
        assertTrue(detailState.contains("error = null"))
    }

    @Test
    fun unifiedNewsRegenerationUsesSummaryListState() {
        val viewModel = java.io.File("src/main/kotlin/com/dailysatori/ui/feature/unifiednews/UnifiedNewsViewModel.kt").readText()
        val screen = unifiedNewsFeatureUiSource()

        assertTrue(viewModel.contains("observeHeadlineFeed(summaryRepo, needsHistory"))
        assertTrue(viewModel.contains("summaryRefreshCompletedToken"))
        assertTrue(screen.contains("rememberLazyListState()"))
        assertTrue(screen.contains("state.summaryRefreshCompletedToken"))
        assertTrue(screen.contains("scrollToItem(0)"))
    }

    @Test
    fun unifiedNewsManualRegenerationShowsEmptyResultMessage() {
        val policy = java.io.File("src/main/kotlin/com/dailysatori/ui/feature/unifiednews/UnifiedNewsManualRefreshPolicy.kt").readText()
        val screen = unifiedNewsFeatureUiSource()

        assertTrue(policy.contains("manualRefreshMessage"))
        assertTrue(policy.contains("UnifiedNewsSummaryStatus.EMPTY"))
        assertTrue(policy.contains("当前时间窗口暂无可总结新闻"))
        assertFalse(policy.contains("UnifiedNewsSummaryStatus.SUCCESS -> \"新闻汇总已更新\""))
        assertTrue(screen.contains("manualRefreshMessage"))
        assertTrue(screen.contains("state.manualRefreshMessage"))
        assertTrue(screen.contains("state.error"))
    }

    @Test
    fun unifiedNewsRegenerationUsesDailyWindowAndOverwritesToday() {
        val viewModel = java.io.File("src/main/kotlin/com/dailysatori/ui/feature/unifiednews/UnifiedNewsViewModel.kt").readText()
        val handler = java.io.File("src/main/kotlin/com/dailysatori/core/task/UnifiedNewsGenerateTaskHandler.kt").readText()
        val service = java.io.File("../shared/src/commonMain/kotlin/com/dailysatori/service/unifiednews/UnifiedNewsSummaryService.kt").readText()

        assertFalse(viewModel.contains("summaryService.generateDaily"))
        assertTrue(handler.contains("generateDaily"))
        assertFalse(viewModel.contains("manualRefreshWindowForEnvironment(currentWindow"))
        assertTrue(service.contains("suspend fun generateDaily"))
        assertTrue(service.contains("dailyUnifiedNewsWindowFor"))
        assertTrue(service.contains("UnifiedNewsWindowKey.DAILY"))
    }

    @Test
    fun debugManualRefreshUsesRecentTwoDaysWindowForTesting() {
        val current = unifiedNewsWindowFor(
            key = UnifiedNewsWindowKey.W2100,
            dueAt = Instant.parse("2026-05-16T13:00:00Z"),
            timeZone = zone,
        )

        val testing = manualRefreshWindowForEnvironment(current, isDebugBuild = true, timeZone = zone)

        assertEquals("2026-05-16", testing.summaryDate)
        assertEquals(current.key, testing.key)
        assertEquals(Instant.parse("2026-05-14T16:00:00Z").toEpochMilliseconds(), testing.startMs)
        assertEquals(current.endMs, testing.endMs)
    }

    @Test
    fun productionManualRefreshKeepsCurrentNaturalDayWindow() {
        val current = unifiedNewsWindowFor(
            key = UnifiedNewsWindowKey.W2100,
            dueAt = Instant.parse("2026-05-16T13:00:00Z"),
            timeZone = zone,
        )

        assertEquals(current, manualRefreshWindowForEnvironment(current, isDebugBuild = false, timeZone = zone))
    }

    @Test
    fun debugManualRefreshSkipsSourceTimeFilteringForTestability() {
        val policy = java.io.File("src/main/kotlin/com/dailysatori/ui/feature/unifiednews/UnifiedNewsManualRefreshPolicy.kt").readText()
        val service = java.io.File("../shared/src/commonMain/kotlin/com/dailysatori/service/unifiednews/UnifiedNewsSummaryService.kt").readText()

        assertTrue(policy.contains("ignoreSourceTimeFilter = isDebugBuild"))
        assertTrue(service.contains("ignoreSourceTimeFilter: Boolean = false"))
        assertTrue(service.contains("if (!ignoreSourceTimeFilter && time !in window.startMs..window.endMs)"))
    }

    @Test
    fun unifiedNewsMarkdownUsesRememberedDisplayContent() {
        val citationText = java.io.File("src/main/kotlin/com/dailysatori/ui/feature/unifiednews/CitationText.kt").readText()

        assertTrue(citationText.contains("remember(content)"))
        assertTrue(citationText.contains("displayContent"))
        assertTrue(citationText.contains("Markdown("))
    }

    @Test
    fun unifiedNewsCitationRoutingDoesNotOpenCrayfishDetails() {
        val viewModel = java.io.File("src/main/kotlin/com/dailysatori/ui/feature/unifiednews/UnifiedNewsViewModel.kt").readText()
        val screen = unifiedNewsFeatureUiSource()

        assertFalse(viewModel.contains("CrayfishArticle"))
        assertFalse(viewModel.contains("parseCrayfishArticleRouteKey"))
        assertFalse(viewModel.contains("fetchArticle(config, category"))
        assertFalse(viewModel.contains("selectedCrayfish"))
        assertFalse(viewModel.contains("crayfishArticleCache"))
        assertFalse(screen.contains("CrayfishArticleDetailScreen"))
        assertFalse(screen.contains("crayfishArticleMarkdown(article)"))
    }

    @Test
    fun unifiedNewsScreenDoesNotOwnCrayfishArticleDetailFormatting() {
        val models = java.io.File("../shared/src/commonMain/kotlin/com/dailysatori/service/crayfishnews/CrayfishNewsModels.kt").readText()
        val screen = unifiedNewsFeatureUiSource()

        assertTrue(models.contains("val content: String? = null"))
        assertTrue(models.contains("val markdown: String? = null"))
        assertFalse(screen.contains("article.content?.takeIf"))
        assertFalse(screen.contains("article.markdown?.takeIf"))
        assertFalse(screen.contains("article.summary.takeIf"))
    }

    @Test
    fun crayfishArticleRequestsEncodePathSegments() {
        val service = java.io.File("../shared/src/commonMain/kotlin/com/dailysatori/service/crayfishnews/CrayfishNewsService.kt").readText()

        assertTrue(service.contains("appendPathSegments"))
        assertTrue(service.contains("buildUrl(config.baseUrl, \"news\", category, date, \"articles\", articleId)"))
        assertFalse(service.contains("\"news/${'$'}category/${'$'}date/articles/${'$'}articleId\""))
    }

    @Test
    fun unifiedNewsCitationRoutingHandlesAllSourceTypes() {
        val viewModel = java.io.File("src/main/kotlin/com/dailysatori/ui/feature/unifiednews/UnifiedNewsViewModel.kt").readText()
        val screen = unifiedNewsFeatureUiSource()

        assertTrue(viewModel.contains("sealed class UnifiedNewsNavigationTarget"))
        assertTrue(viewModel.contains("RemoteDigest"))
        assertTrue(viewModel.contains("RemoteArticle"))
        assertTrue(viewModel.contains("LocalArticle"))
        assertTrue(viewModel.contains("selectedRemoteDigest"))
        assertTrue(viewModel.contains("selectedRemoteArticle"))
        assertFalse(viewModel.contains("CrayfishGeneral"))
        assertFalse(viewModel.contains("CrayfishDji"))
        assertFalse(viewModel.contains("selectedCrayfish"))
        assertTrue(viewModel.contains("detailRequestToken") || viewModel.contains("detailLoadJob"))
        assertTrue(viewModel.substringAfter("fun closeSourceDetail()").substringBefore("fun switchPage").contains("detailRequestToken"))
        assertTrue(viewModel.contains("beginDetailRequest(UnifiedNewsNavigationTarget.LocalArticle(id))"))
        assertTrue(viewModel.contains("withUnifiedNewsDetailRequestStarted"))
        assertTrue(viewModel.contains("withUnifiedNewsSourceDetailClosed"))
        assertTrue(viewModel.substringAfter("fun loadInitial(").substringBefore("fun openCitation").contains("catch"))
        assertTrue(viewModel.substringAfter("fun regenerateCurrentWindow()").substringBefore("private fun latestDueWindow").contains("catch") || viewModel.substringAfter("fun regenerateCurrentWindow()").substringBefore("private fun latestDueWindow").contains("runCatching"))
        assertTrue(screen.contains("onCitationClick"))
        assertTrue(screen.contains("RemoteDigestDetailScreen"))
        assertTrue(screen.contains("RemoteArticleDetailScreen"))
        assertFalse(screen.contains("CrayfishNewsDetailScreen"))
    }

    @Test
    fun remoteArticleDetailSummaryTabCombinesSummaryAndViewpointsOnly() {
        val content = remoteArticleDetailPageContent(
            page = 0,
            summary = "AI 摘要内容",
            viewpoints = listOf("观点一", "观点二"),
            original = "原文内容",
        )

        assertTrue(content.contains("AI 摘要内容"))
        assertFalse(content.contains("## 关键观点"))
        assertTrue(content.contains("- 观点一"))
        assertTrue(content.contains("- 观点二"))
        assertFalse(content.contains("原文内容"))
    }

    @Test
    fun remoteArticleDetailOriginalTabShowsOriginalOnly() {
        val content = remoteArticleDetailPageContent(
            page = 1,
            summary = "AI 摘要内容",
            viewpoints = listOf("观点一"),
            original = "原文内容",
        )

        assertEquals("原文内容", content)
    }

    @Test
    fun remoteArticleDetailTabsUseFallbacksForMissingContent() {
        assertEquals(
            "暂无摘要内容，请刷新当前来源后重试。",
            remoteArticleDetailPageContent(page = 0, summary = " ", viewpoints = emptyList(), original = null),
        )
        assertEquals(
            "暂无原文内容，请刷新当前来源后重试。",
            remoteArticleDetailPageContent(page = 1, summary = null, viewpoints = listOf("观点"), original = ""),
        )
    }

    @Test
    fun unifiedNewsWorkerModeParsesKnownModes() {
        assertEquals(UnifiedNewsWorkerMode.DUE, unifiedNewsWorkerMode("due"))
        assertEquals(UnifiedNewsWorkerMode.BACKFILL, unifiedNewsWorkerMode("backfill"))
    }

    @Test
    fun unifiedNewsWorkerModeRejectsUnknownModes() {
        assertNull(unifiedNewsWorkerMode("unknown"))
        assertNull(unifiedNewsWorkerMode(null))
    }

    @Test
    fun unifiedNewsRemoteSourceListOnlyReadsStoredArticles() {
        val viewModel = java.io.File("src/main/kotlin/com/dailysatori/ui/feature/unifiednews/UnifiedNewsViewModel.kt").readText()
        val loadBody = viewModel.substringAfter("private fun loadSourceArticles(").substringBefore("private fun parseRemoteNewsSourceRouteKey")

        assertTrue(loadBody.contains("sourceArticleLoader.load(sourceId"))
        assertTrue(loadBody.contains("state.withUnifiedNewsSourceArticlesLoaded("))
        assertFalse(loadBody.contains("remoteNewsService"), "the list never reaches the network")
        assertFalse(loadBody.contains("syncSourceArticles("), "the list never writes an article")
        val loader = java.io.File("src/main/kotlin/com/dailysatori/ui/feature/unifiednews/UnifiedNewsSourceArticleLoader.kt").readText()
        assertFalse(loader.contains("RemoteNewsService"))
        assertFalse(loader.contains("HttpClient"))
    }

    @Test
    fun unifiedNewsRemoteArticleFallbackDoesNotUseSummaryAsOriginalContent() {
        val viewModel = java.io.File("src/main/kotlin/com/dailysatori/ui/feature/unifiednews/UnifiedNewsViewModel.kt").readText()
        val detailBody = viewModel.substringAfter("private fun openRemoteArticle").substringBefore("private fun loadSourceArticles")

        assertTrue(detailBody.contains("remoteArticleSyncService.readLocalArticle"))
        assertFalse(detailBody.contains("source.toRemoteArticleForDisplay()"))
        assertFalse(detailBody.contains("content = this.summary"))
    }

    private fun String.requiredSubstringAfter(marker: String): String {
        require(contains(marker)) { "Missing marker: $marker" }
        return substringAfter(marker)
    }

    private fun String.requiredSubstringBefore(marker: String): String {
        require(contains(marker)) { "Missing marker: $marker" }
        return substringBefore(marker)
    }

    private fun unifiedNewsScreenSource(): String =
        java.io.File("src/main/kotlin/com/dailysatori/ui/feature/unifiednews/UnifiedNewsScreen.kt").readText()

    private fun unifiedNewsSourceSwitcherSource(): String =
        java.io.File("src/main/kotlin/com/dailysatori/ui/feature/unifiednews/UnifiedNewsSourceSwitcher.kt").readText()

    private fun unifiedNewsRemoteSourceContentSource(): String =
        java.io.File("src/main/kotlin/com/dailysatori/ui/feature/unifiednews/UnifiedNewsRemoteSourceContent.kt").readText()

    private fun unifiedNewsSummaryContentSource(): String =
        java.io.File("src/main/kotlin/com/dailysatori/ui/feature/unifiednews/UnifiedNewsSummaryContent.kt").readText()

    private fun unifiedNewsBriefingCardSource(): String =
        java.io.File("src/main/kotlin/com/dailysatori/ui/feature/unifiednews/UnifiedNewsBriefingCard.kt").readText()

    private fun unifiedNewsFeatureUiSource(): String =
        listOf(
            unifiedNewsScreenSource(),
            unifiedNewsSourceSwitcherSource(),
            unifiedNewsRemoteSourceContentSource(),
            unifiedNewsSummaryContentSource(),
            unifiedNewsBriefingCardSource(),
        ).joinToString("\n")

}
