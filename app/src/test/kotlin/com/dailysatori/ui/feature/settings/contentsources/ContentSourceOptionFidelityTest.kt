package com.dailysatori.ui.feature.settings.contentsources

import com.dailysatori.service.contentsource.ContentSourceRemovalService
import com.dailysatori.data.repository.ContentSourceLinkRepository

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import app.cash.sqldelight.driver.android.AndroidSqliteDriver
import com.dailysatori.core.worker.AsyncTaskScheduler
import com.dailysatori.data.repository.AsyncTaskRepository
import com.dailysatori.data.repository.ExternalFavoriteItemRepository
import com.dailysatori.data.repository.ExternalFavoriteSourceRepository
import com.dailysatori.data.repository.RemoteArticleSyncRepository
import com.dailysatori.data.repository.RemoteFeedHistoryRepository
import com.dailysatori.data.repository.RemoteFeedSyncStateRepository
import com.dailysatori.data.repository.RemoteNewsSourceRepository
import com.dailysatori.data.repository.REMOTE_NEWS_TRANSPORT_RSS
import com.dailysatori.service.externalfavorites.XFavoritesRssReader
import com.dailysatori.service.externalfavorites.XFavoritesRssSourceService
import com.dailysatori.service.remotenews.RemoteNewsService
import com.dailysatori.shared.db.DailySatoriDatabase
import com.dailysatori.ui.feature.settings.remotenews.RemoteNewsSettingsViewModel
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * The protocol list of one source must only contain what that source can really do right now: a custom
 * feed address has no documented JSON API, and a brand-new X RSS account has nothing to switch yet.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
class ContentSourceOptionFidelityTest {
    @Test
    fun aCustomFeedAddressIsOfferedAndStaysRssOnly() {
        Dispatchers.setMain(Dispatchers.Unconfined)
        try {
            withDb { db ->
                val viewModel = newsViewModel(db)
                viewModel.openAdd("custom-rss")

                assertFalse(viewModel.state.value.editor.apiOptionAvailable, "a custom address has no JSON API")
                assertEquals(REMOTE_NEWS_TRANSPORT_RSS, viewModel.state.value.editor.transport)

                // Asking for the API anyway must not turn the custom feed into an API source.
                viewModel.updateTransport(com.dailysatori.data.repository.REMOTE_NEWS_TRANSPORT_API)
                assertEquals(REMOTE_NEWS_TRANSPORT_RSS, viewModel.state.value.editor.transport)

                // A documented news service keeps both protocols.
                viewModel.openAdd(null)
                assertTrue(viewModel.state.value.editor.apiOptionAvailable)
            }
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun aNewXSubscriptionRefusesAnIdLessApiSwitch() {
        Dispatchers.setMain(Dispatchers.Unconfined)
        try {
            withDb { db ->
                val sources = ExternalFavoriteSourceRepository(db)
                val viewModel = XFavoritesRssSettingsViewModel(
                    sourceId = null,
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

                viewModel.switchToApi()

                val message = assertNotNull(viewModel.state.value.errorMessage)
                assertTrue(message.contains("新建"), "the reason names the real situation: " + message)
                assertEquals(0, sources.getAll().size, "nothing is created or switched")
                assertFalse(viewModel.state.value.isSwitching)
            }
        } finally {
            Dispatchers.resetMain()
        }
    }

    private fun newsViewModel(db: DailySatoriDatabase): RemoteNewsSettingsViewModel {
        val context = ApplicationProvider.getApplicationContext<Application>()
        return RemoteNewsSettingsViewModel(
            sourceRepo = RemoteNewsSourceRepository(db),
            syncRepo = RemoteArticleSyncRepository(db),
            asyncTaskRepo = AsyncTaskRepository(db),
            asyncTaskScheduler = AsyncTaskScheduler(context),
            remoteNewsService = RemoteNewsService(HttpClient(MockEngine { error("settings must not fetch") })),
            historyRepo = RemoteFeedHistoryRepository(db),
            syncStateRepo = RemoteFeedSyncStateRepository(db),
            removalService = ContentSourceRemovalService(db, ExternalFavoriteSourceRepository(db), RemoteNewsSourceRepository(db), ContentSourceLinkRepository(db)),
        )
    }

    private fun withDb(block: suspend (DailySatoriDatabase) -> Unit) = runBlocking {
        AndroidSqliteDriver(
            DailySatoriDatabase.Schema,
            ApplicationProvider.getApplicationContext(),
            null,
        ).use { driver -> block(DailySatoriDatabase(driver)) }
    }
}
