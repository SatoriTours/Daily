package com.dailysatori.ui.feature.unifiednews

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class UnifiedNewsSearchDesignTest {
    @Test
    fun searchUsesTemporaryTopBarModeInsteadOfPersistentContentSearchBar() {
        val screen = File("src/main/kotlin/com/dailysatori/ui/feature/unifiednews/UnifiedNewsScreen.kt").readText()
        val summaryPage = screen.substringAfter("private fun UnifiedNewsSummaryPage(").substringBefore("@Composable\nprivate fun UnifiedNewsTopBar")

        assertTrue(screen.contains("UnifiedNewsTopBar("))
        assertTrue(screen.contains("UnifiedNewsSearchTopBar("))
        assertTrue(screen.contains("state.isSearchVisible"))
        assertTrue(screen.contains("toggleSearch"))
        assertTrue(screen.contains("closeSearch"))
        assertTrue(screen.contains("BasicTextField("))
        assertFalse(screen.substringAfter("private fun UnifiedNewsSearchTopBar(").contains("\n            TextField("))
        assertFalse(screen.substringAfter("private fun UnifiedNewsSearchTopBar(").contains("TextFieldDefaults"))
        assertFalse(summaryPage.contains("SearchBar("))
    }

    @Test
    fun remoteSourceSearchFiltersLoadedArticlesAndDisablesLoadMore() {
        val remote = File("src/main/kotlin/com/dailysatori/ui/feature/unifiednews/UnifiedNewsRemoteSourceContent.kt").readText()

        assertTrue(remote.contains("filteredUnifiedNewsRemoteArticles"))
        assertTrue(remote.contains("canLoadMore = isActive && state.searchQuery.isBlank()"))
        assertTrue(remote.contains("if (canLoadMore) LoadMoreWhenAtEnd"))
        assertTrue(remote.contains("这个来源没有匹配新闻"))
    }

    @Test
    fun embeddedArticleListsReceiveUnifiedNewsSearchQuery() {
        val screen = File("src/main/kotlin/com/dailysatori/ui/feature/unifiednews/UnifiedNewsScreen.kt").readText()
        val articleList = File("src/main/kotlin/com/dailysatori/ui/feature/article/ArticleListScreen.kt").readText()

        for (page in listOf("LocalArticles", "Favorites", "ExternalFavoriteSource")) {
            val args = screen.substringAfter("UnifiedNewsSourceSelection.$page -> ArticleListScreen(", "")
                .substringBefore(')')
            assertTrue(args.contains("isActive = pageKey == selectedKey"), page)
            assertTrue(args.contains("embeddedSearchQuery = pageState.searchQuery"), page)
            assertTrue(args.contains("viewModelKey = pageKey"), page)
            assertEquals(page == "Favorites", args.contains("showFavoritesOnly = true"), page)
            assertEquals(page == "ExternalFavoriteSource", args.contains("externalFavoriteSourceId = selection.id"), page)
        }
        assertTrue(articleList.contains("koinViewModel(key = viewModelKey)"))
        assertTrue(articleList.contains("embeddedSearchQuery: String? = null"))
        val active = articleList.substringAfter("if (isActive) ArticleListEffects(", "").substringBefore(')')
        for (arg in listOf("effectiveShowFavoritesOnly", "externalFavoriteSourceId", "embeddedSearchQuery")) {
            assertTrue(active.contains("$arg = $arg"), arg)
        }
        val effects = articleList.substringAfter("private fun ArticleListEffects(", "")
            .substringBefore("private fun ArticleListContent(")
        val keys = "viewModel, effectiveShowFavoritesOnly, externalFavoriteSourceId, embeddedSearchQuery"
        val update = effects.substringAfter("LaunchedEffect($keys) {", "").substringBefore('}').trim()
        assertEquals("viewModel.setScope(embeddedSearchQuery.orEmpty(), effectiveShowFavoritesOnly, externalFavoriteSourceId)", update)
        assertEquals(1, Regex("""viewModel\.setScope\(""").findAll(effects).count())
        assertFalse(Regex("""viewModel\.(search|setFavoritesOnly|setExternalFavoriteSource)\(""").containsMatchIn(effects))
        assertTrue(effects.contains("onDispose { viewModel.stopObserving() }"))
    }

    @Test
    fun cancelSearchRestoresEmbeddedArticleListsAndSelectedTabClickScrollsToTop() {
        val viewModel = File("src/main/kotlin/com/dailysatori/ui/feature/unifiednews/UnifiedNewsViewModel.kt").readText()
        val screen = File("src/main/kotlin/com/dailysatori/ui/feature/unifiednews/UnifiedNewsScreen.kt").readText()
        val summary = File("src/main/kotlin/com/dailysatori/ui/feature/unifiednews/UnifiedNewsSummaryContent.kt").readText()
        val remote = File("src/main/kotlin/com/dailysatori/ui/feature/unifiednews/UnifiedNewsRemoteSourceContent.kt").readText()
        val articleList = File("src/main/kotlin/com/dailysatori/ui/feature/article/ArticleListScreen.kt").readText()
        val appTopBar = File("src/main/kotlin/com/dailysatori/ui/component/appbar/AppTopBar.kt").readText()

        assertTrue(viewModel.contains("val scrollToTopRequestKey: Int = 0"))
        assertTrue(viewModel.contains("fun requestScrollToTop()"))
        assertTrue(screen.contains("onReselect = viewModel::requestScrollToTop"))
        assertTrue(screen.contains("scrollRequests[selectedKey] = state.scrollToTopRequestKey"))
        assertTrue(appTopBar.contains("combinedClickable"))
        assertTrue(appTopBar.contains("onDoubleClick = onTitleDoubleClick"))
        assertTrue(summary.contains("LaunchedEffect(state.scrollToTopRequestKey)"))
        assertTrue(remote.contains("scrollToTopRequestKey = state.scrollToTopRequestKey"))
        assertTrue(remote.contains("LaunchedEffect(scrollToTopRequestKey)"))
        assertTrue(screen.contains("scrollToTopRequestKey = pageState.scrollToTopRequestKey"))
        assertTrue(articleList.contains("scrollToTopRequestKey: Int = 0"))
        assertTrue(articleList.contains("LaunchedEffect(scrollToTopRequestKey, state.articles.isNotEmpty())"))
        val close = viewModel.substringAfter("fun closeSearch()", "").substringBefore('}')
        assertTrue(close.contains("isSearchVisible = false, searchQuery = \"\""))
        assertTrue(articleList.contains("viewModel.setScope(embeddedSearchQuery.orEmpty(),"))
        val source = UnifiedNewsSourceSelection.ExternalFavoriteSource(7, "来源")
        val searching = UnifiedNewsState(sourceSelection = source, searchQuery = "读书", isSearchVisible = true)
        assertEquals("读书", unifiedNewsSourcePageState(searching, source, 0, 0).searchQuery)
        val cleared = unifiedNewsSourcePageState(searching.copy(isSearchVisible = false, searchQuery = ""), source, 1, 0)
        assertEquals("", cleared.searchQuery)
        assertEquals(source, cleared.sourceSelection)
        assertEquals(1, cleared.scrollToTopRequestKey)
    }
}
