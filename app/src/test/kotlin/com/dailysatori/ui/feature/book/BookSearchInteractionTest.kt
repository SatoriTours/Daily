package com.dailysatori.ui.feature.book

import android.app.Application
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.heightIn
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import app.cash.sqldelight.driver.android.AndroidSqliteDriver
import com.dailysatori.data.repository.*
import com.dailysatori.service.ai.AiConfigService
import com.dailysatori.service.ai.AiService
import com.dailysatori.service.book.BookIntelligenceService
import com.dailysatori.service.book.BookSearchMode
import com.dailysatori.service.book.BookSearchResult
import com.dailysatori.service.book.BookSearchService
import com.dailysatori.shared.db.DailySatoriDatabase
import com.dailysatori.ui.feature.book.component.BookAddSearchSheet
import com.dailysatori.ui.theme.DailySatoriTheme
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.androidx.viewmodel.dsl.viewModel
import org.koin.compose.KoinApplication
import org.koin.dsl.module
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [28], application = Application::class, qualifiers = "zh-rCN-w320dp-h640dp-xhdpi")
class BookSearchInteractionTest {
    @get:Rule val compose = createComposeRule()

    @Test fun sheetSubmitsByKeyboardAndOffersCancellation() = checkForm(true)
    @Test
    fun standaloneScreenRequestsOnlyOnSubmitAndExplainsMissingConfig() {
        AndroidSqliteDriver(DailySatoriDatabase.Schema, ApplicationProvider.getApplicationContext(), null).use { driver ->
            val db = DailySatoriDatabase(driver)
            HttpClient(MockEngine { error("No default AI model; no HTTP allowed") }).use { client ->
                val configs = AiConfigService(AIConfigRepository(db))
                val ai = AiService(client)
                val bindings = module {
                    viewModel {
                        BookSearchViewModel(BookSearchService(configs, ai), BookIntelligenceService(configs, ai),
                            BookRepository(db), BookViewpointRepository(db))
                    }
                }
                compose.setContent {
                    KoinApplication(application = { modules(bindings) }) {
                        DailySatoriTheme { BookSearchScreen() }
                    }
                }
                compose.onNodeWithText("搜索书籍").assertIsDisplayed()
                compose.onNodeWithText("添加书籍").assertDoesNotExist()
                compose.onNodeWithContentDescription("关闭添加书籍").assertDoesNotExist()
                compose.onNode(hasSetTextAction()).performTextInput("三体")
                compose.mainClock.advanceTimeBy(1200)
                compose.onNodeWithText("重新搜索").assertDoesNotExist()
                compose.onNodeWithText("搜索").performClick()
                compose.waitUntil(5000) { compose.onAllNodesWithText("重新搜索").fetchSemanticsNodes().isNotEmpty() }
                compose.onNodeWithText("请先配置默认 AI 模型后重试").assertIsDisplayed()
            }
        }
    }

    @Test fun routeSubmitsByButtonAndOffersCancellation() = checkForm(false)

    @Test
    fun shortSheetHasIndependentTargetsAndClearsLongInputWithoutSubmitting() {
        val state = mutableStateOf(BookSearchState())
        var closes = 0
        var submits = 0
        compose.setContent {
            DailySatoriTheme {
                Box(Modifier.testTag("sheet")) {
                    BookAddSearchSheet(
                        state.value, onQueryChange = { state.value = BookSearchState(query = it) },
                        onSearch = { submits++ }, onCancel = {}, onRetry = {}, onAdd = {}, onClose = { closes++ },
                    )
                }
            }
        }
        val sheet = compose.onNodeWithTag("sheet")
        assertTrue(sheet.getUnclippedBoundsInRoot().run { bottom - top } <= 180.dp, "Empty sheet should wrap its contents")
        compose.onNodeWithText("书名或作者").assertIsDisplayed()
        compose.onNodeWithText("AI 找书 · 按需联网，可能产生费用").assertIsDisplayed()
        val close = compose.onNodeWithContentDescription("关闭添加书籍")
        val input = compose.onNode(hasSetTextAction())
        val query = "Dune 沙丘 科幻小说 ".repeat(18)
        input.performTextInput(query)
        input.assertTextEquals(query)
        val clear = compose.onNodeWithContentDescription("清空搜索内容")
        val search = compose.onNodeWithText("搜索")
        val bounds = listOf(close, input, clear, search).map {
            it.assertWidthIsAtLeast(48.dp).assertHeightIsAtLeast(48.dp).getUnclippedBoundsInRoot()
        }
        assertTrue(bounds[0].bottom <= bounds[1].top && bounds[1].right <= bounds[2].left && bounds[2].right <= bounds[3].left)
        clear.performClick()
        clear.assertDoesNotExist()
        search.assertIsNotEnabled()
        close.performClick()
        compose.runOnIdle {
            assertEquals(1, closes)
            assertEquals("", state.value.query)
            assertEquals(0, submits)
        }
    }

    @Test
    fun limitedHeightResultsReachLastBookWithItsActualActions() {
        val books = (1..8).map {
            BookSearchResult(title = "沙丘 · 第 $it 册", author = "弗兰克·赫伯特", introduction = "沙漠星球上的故事。".repeat(6),
                sourceUrl = if (it == 8) "https://example.org/dune" else "")
        }
        val state = mutableStateOf(BookSearchState("Dune", books.take(1), mode = BookSearchMode.Online))
        var added: BookSearchResult? = null
        compose.setContent {
            DailySatoriTheme(darkTheme = true) {
                Box(Modifier.testTag("results").heightIn(max = 390.dp)) {
                    BookAddSearchSheet(state.value, {}, {}, {}, {}, { added = it }, onClose = {})
                }
            }
        }
        compose.onNodeWithText("查看来源").assertDoesNotExist()
        assertTrue(compose.onNodeWithTag("results").getUnclippedBoundsInRoot().run { bottom - top } < 390.dp)
        compose.runOnIdle { state.value = state.value.copy(results = books) }
        val list = compose.onNode(hasScrollToIndexAction())
        list.performScrollToNode(hasText(books.last().title))
        list.performScrollToNode(hasText("查看来源"))
        compose.onNodeWithText("查看来源").assertIsDisplayed()
        compose.onAllNodesWithText("添加并分析").onLast().assertIsDisplayed().performClick()
        compose.runOnIdle { assertEquals(books.last(), added) }
    }

    @Test
    fun scaledInputClearsDuringLoadingAndEmptyResponseCanRetry() {
        val state = mutableStateOf(BookSearchState(query = "Dune", isLoading = true))
        var retries = 0
        compose.setContent {
            CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, fontScale = 1.5f)) {
                DailySatoriTheme {
                    Box(Modifier.heightIn(max = 300.dp)) {
                        BookAddSearchSheet(
                            state.value, onQueryChange = { state.value = BookSearchState(it) },
                            onSearch = { error("Must not submit") }, onCancel = {}, onRetry = { retries++ },
                            onAdd = {}, onClose = {},
                        )
                    }
                }
            }
        }
        compose.onNodeWithText("取消").assertIsDisplayed()
        compose.onNodeWithContentDescription("清空搜索内容").assertIsDisplayed().performClick()
        compose.onNodeWithText("搜索").assertIsNotEnabled()
        compose.runOnIdle {
            assertEquals("", state.value.query)
            state.value = BookSearchState(query = "Dune", error = "未找到可靠书籍资料，请换个关键词再试", mode = BookSearchMode.Unverified)
        }
        compose.onNodeWithText(bookSearchNotice(BookSearchMode.Unverified)).assertIsDisplayed()
        compose.onNodeWithText("重新搜索").performScrollTo().performClick()
        compose.runOnIdle { assertEquals(1, retries) }
    }

    private fun checkForm(sheet: Boolean) {
        val state = mutableStateOf(BookSearchState())
        var submits = 0
        var retries = 0
        compose.setContent {
            DailySatoriTheme {
                BookAddSearchSheet(
                    state.value, onQueryChange = { state.value = BookSearchState(query = it) },
                    onSearch = { submits++; state.value = state.value.copy(isLoading = true) },
                    onCancel = { state.value = state.value.copy(isLoading = false) },
                    onRetry = { retries++ }, onAdd = {}, onClose = if (sheet) ({}) else null,
                )
            }
        }
        compose.onNodeWithText("搜索").assertIsNotEnabled()
        val input = compose.onNode(hasSetTextAction())
        input.performTextInput("三体")
        compose.mainClock.advanceTimeBy(1200)
        compose.runOnIdle { assertEquals(0, submits) }
        if (sheet) input.performImeAction() else compose.onNodeWithText("搜索").performClick()
        compose.onNodeWithText("取消").assertIsDisplayed().performClick()
        compose.runOnIdle {
            assertEquals(1, submits)
            state.value = state.value.copy(error = "搜索超时")
        }
        compose.onNodeWithText("重新搜索").performClick()
        val book = BookSearchResult("三体", "刘慈欣")
        compose.runOnIdle {
            assertEquals(1, retries)
            state.value = BookSearchState("三体", listOf(book), mode = BookSearchMode.ModelOnly)
        }
        compose.onNodeWithText("查看来源").assertDoesNotExist()
        compose.onNodeWithText("添加并分析").assertIsDisplayed()
        compose.onNodeWithText(bookSearchNotice(null)).assertIsDisplayed()
        compose.onNodeWithText(bookSearchNotice(BookSearchMode.ModelOnly)).assertIsDisplayed()
        compose.runOnIdle {
            state.value = BookSearchState("三体", listOf(book.copy(sourceUrl = "https://example.org/3")), mode = BookSearchMode.Online)
        }
        compose.onNodeWithText("查看来源").assertIsDisplayed()
        compose.onNodeWithText(bookSearchNotice(BookSearchMode.Online)).assertIsDisplayed()
    }
}
