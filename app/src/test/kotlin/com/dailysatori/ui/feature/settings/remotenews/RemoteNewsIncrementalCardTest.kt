package com.dailysatori.ui.feature.settings.remotenews

import android.app.Application
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.test.core.app.ApplicationProvider
import app.cash.sqldelight.driver.android.AndroidSqliteDriver
import com.dailysatori.core.worker.AsyncTaskScheduler
import com.dailysatori.data.repository.AsyncTaskRepository
import com.dailysatori.data.repository.ContentSourceLinkRepository
import com.dailysatori.service.contentsource.ContentSourceLinkService
import com.dailysatori.data.repository.ContentSourceLinkSide
import com.dailysatori.data.repository.ExternalFavoriteSourceRepository
import com.dailysatori.data.repository.RemoteArticleSyncRepository
import com.dailysatori.data.repository.RemoteFeedHistoryRepository
import com.dailysatori.data.repository.RemoteFeedSyncStateRepository
import com.dailysatori.data.repository.RemoteNewsSourceRepository
import com.dailysatori.service.externalfavorites.ExternalFavoriteProvider
import com.dailysatori.service.remotenews.RemoteFeedPagingMode
import com.dailysatori.service.remotenews.RemoteFeedSyncState
import com.dailysatori.service.remotenews.RemoteNewsService
import com.dailysatori.shared.db.DailySatoriDatabase
import com.dailysatori.shared.db.Remote_news_source
import com.dailysatori.ui.theme.DailySatoriTheme
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import androidx.lifecycle.viewModelScope
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Continuation belongs to the source that really pulls. The same stored gap is actionable while the
 * news side owns the pull, and offers no action once the linked favorites account owns it — decided by
 * the production view model (enabled + the link's active side) and only mirrored by the card.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class, qualifiers = "zh-rCN-w360dp-h800dp-xhdpi")
class RemoteNewsIncrementalCardTest {
    @get:Rule val composeRule = createComposeRule()

    @Before fun setUp() = Dispatchers.setMain(Dispatchers.Unconfined)

    @After fun tearDown() = Dispatchers.resetMain()

    @Test
    fun theNewsSideOwningThePullShowsContinue() {
        withLinkedGap(ContentSourceLinkSide.REMOTE) { source, ui ->
            assertTrue(ui.canContinue, "the pulling side may continue its own stored round")
            showCard(source, ui)
            composeRule.onNodeWithText("增量：可从上次继续").assertIsDisplayed()
            composeRule.onNodeWithText("继续").assertIsDisplayed()
        }
    }

    @Test
    fun aFavoritesOwnedSourceKeepsTheGapWithoutAnAction() {
        withLinkedGap(ContentSourceLinkSide.EXTERNAL) { source, ui ->
            assertFalse(ui.canContinue, "the paused side keeps its cursor but offers no action")
            showCard(source, ui)
            composeRule.onNodeWithText("增量：可从上次继续").assertIsDisplayed()
            composeRule.onNodeWithText("继续").assertDoesNotExist()
        }
    }

    /** Renders the card from immutable values only, so recomposition never touches the database. */
    private fun showCard(source: Remote_news_source, ui: RemoteNewsIncrementalUi) {
        composeRule.setContent {
            DailySatoriTheme(darkTheme = false) {
                RemoteNewsSourceRow(
                    source = source,
                    syncedCountText = "一共同步 0 条",
                    syncWork = null,
                    historyUi = null,
                    incrementalUi = ui,
                    onClick = {},
                    onSync = {},
                    onCancelSync = {},
                    onStartHistory = {},
                    onPauseHistory = {},
                    onResumeHistory = {},
                )
            }
        }
    }

    /**
     * One stored open gap, a linked favorites account, and the production view model's per-source state.
     * The state is awaited deterministically (the view model loads on an IO dispatcher), the row values are
     * read once, and every long-lived view-model job is cancelled before the database is closed.
     */
    private fun withLinkedGap(
        side: ContentSourceLinkSide,
        block: (Remote_news_source, RemoteNewsIncrementalUi) -> Unit,
    ) = runBlocking {
        AndroidSqliteDriver(DailySatoriDatabase.Schema, ApplicationProvider.getApplicationContext(), null).use { driver ->
            val db = DailySatoriDatabase(driver)
            val news = RemoteNewsSourceRepository(db)
            news.save(null, "远程新闻", "https://news.example.test/rss", "", enabled = true)
            val remoteId = news.getAll().single().id
            val favorites = ExternalFavoriteSourceRepository(db)
            val externalId = favorites.save(
                provider = ExternalFavoriteProvider.X.id,
                displayName = "X 收藏",
                accountId = "x-user-42",
                accountName = "@tester",
                authJson = """{"access_token":"tok"}""",
                configJson = """{"transport":"api"}""",
            )
            RemoteFeedSyncStateRepository(db).save(
                remoteId,
                RemoteFeedSyncState(mode = RemoteFeedPagingMode.PAGED, gapOpen = true, scanPages = 3),
                1_000L,
            )
            runBlocking {
                ContentSourceLinkService(ContentSourceLinkRepository(db))
                    .link(externalId, remoteId, side)
            }

            val viewModel = newsViewModel(db)
            try {
                val loaded = withTimeout(10_000) {
                    viewModel.state.first { it.sync.incrementalBySourceId.containsKey(remoteId) }
                }
                val ui = assertNotNull(loaded.sync.incrementalBySourceId[remoteId])
                block(assertNotNull(news.getById(remoteId)), ui)
            } finally {
                // No long-lived collector keeps the database open after this test.
                viewModel.viewModelScope.cancel()
            }
        }
    }

    private fun newsViewModel(db: DailySatoriDatabase): RemoteNewsSettingsViewModel {
        val context = ApplicationProvider.getApplicationContext<Application>()
        return RemoteNewsSettingsViewModel(
            sourceRepo = RemoteNewsSourceRepository(db),
            syncRepo = RemoteArticleSyncRepository(db),
            asyncTaskRepo = AsyncTaskRepository(db),
            asyncTaskScheduler = AsyncTaskScheduler(context),
            remoteNewsService = RemoteNewsService(HttpClient(MockEngine { error("no fetch") })),
            historyRepo = RemoteFeedHistoryRepository(db),
            syncStateRepo = RemoteFeedSyncStateRepository(db),
            linkRepo = ContentSourceLinkRepository(db),
            removalService = com.dailysatori.service.contentsource.ContentSourceRemovalService(db, com.dailysatori.data.repository.ExternalFavoriteSourceRepository(db), RemoteNewsSourceRepository(db), com.dailysatori.data.repository.ContentSourceLinkRepository(db)),
        )
    }
}
