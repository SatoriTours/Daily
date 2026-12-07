package com.dailysatori.ui.feature.settings.contentsources

import android.app.Application
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.assertIsDisplayed
import androidx.test.core.app.ApplicationProvider
import app.cash.sqldelight.driver.android.AndroidSqliteDriver
import com.dailysatori.data.repository.ExternalFavoriteItemRepository
import com.dailysatori.data.repository.ExternalFavoriteSourceRepository
import com.dailysatori.service.externalfavorites.ExternalFavoriteProvider
import com.dailysatori.service.externalfavorites.XFavoritesRssReader
import com.dailysatori.service.externalfavorites.XFavoritesRssSourceService
import com.dailysatori.service.externalfavorites.usesXRssTransport
import com.dailysatori.service.remotenews.RemoteNewsService
import com.dailysatori.shared.db.DailySatoriDatabase
import com.dailysatori.ui.theme.DailySatoriTheme
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * A stored API source opens the RSS draft only when the user asks for it, the draft is visibly separate
 * from the current protocol, and cancelling it restores the stored API state without writing anything.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class, qualifiers = "zh-rCN-w360dp-h800dp-xhdpi")
class XFavoritesRssDraftTest {
    @get:Rule val composeRule = createComposeRule()

    @Before fun setUp() = Dispatchers.setMain(Dispatchers.Unconfined)

    @After fun tearDown() = Dispatchers.resetMain()

    @Test
    fun tappingRssOnAStoredApiSourceOpensAVisibleDraftThatCancelRestores() {
        AndroidSqliteDriver(DailySatoriDatabase.Schema, ApplicationProvider.getApplicationContext(), null).use { driver ->
            val db = DailySatoriDatabase(driver)
            val sources = ExternalFavoriteSourceRepository(db)
            val sourceId = sources.save(
                provider = ExternalFavoriteProvider.X.id,
                displayName = "X 收藏",
                accountId = "x-user-42",
                accountName = "@tester",
                authJson = """{"access_token":"tok"}""",
                configJson = """{"transport":"api"}""",
            )
            val viewModel = XFavoritesRssSettingsViewModel(
                sourceId = sourceId,
                sourceRepo = sources,
                rssService = XFavoritesRssSourceService(
                    sources = sources,
                    items = ExternalFavoriteItemRepository(db),
                    reader = XFavoritesRssReader(RemoteNewsService(HttpClient(MockEngine { error("no read") }))),
                    nowMs = { 1_000_000L },
                ),
                ioDispatcher = Dispatchers.Unconfined,
                nowMs = { 1_000_000L },
            )

            composeRule.setContent {
                val state by viewModel.state.collectAsState()
                DailySatoriTheme(darkTheme = false) {
                    XFavoritesRssSettingsContent(
                        state = state,
                        onBack = {},
                        onUrlChange = viewModel::updateUrl,
                        onPrimaryAction = viewModel::runPrimaryAction,
                        onImeDone = viewModel::runPrimaryAction,
                        onClearDraft = viewModel::clearSession,
                    )
                }
            }

            // Stored API: no RSS form is shown and nothing pretends otherwise.
            composeRule.onNodeWithText("收藏 RSS 地址").assertDoesNotExist()
            composeRule.onNodeWithText("配置 RSS 草稿 · 当前接入仍是 X 官方 API").assertDoesNotExist()
            composeRule.onNodeWithTag("content-transport-rss").assertIsDisplayed()

            // Asking for RSS really opens the existing address/preview area as a draft.
            composeRule.onNodeWithTag("content-transport-rss").performClick()
            composeRule.onNodeWithText("配置 RSS 草稿 · 当前接入仍是 X 官方 API").assertIsDisplayed()
            composeRule.onNodeWithText("收藏 RSS 地址").assertIsDisplayed()

            // Cancel drops the draft and restores the stored API view without touching the database.
            composeRule.onNodeWithText("取消").performClick()
            composeRule.onNodeWithText("收藏 RSS 地址").assertDoesNotExist()
            composeRule.onNodeWithText("配置 RSS 草稿 · 当前接入仍是 X 官方 API").assertDoesNotExist()
            assertEquals("", viewModel.state.value.urlInput, "the draft address is dropped with the draft")
            assertTrue(!viewModel.state.value.isAlreadyRss, "the stored protocol never changed")
            val stored = sources.getById(sourceId)!!
            assertTrue(!stored.usesXRssTransport())
        }
    }
}
