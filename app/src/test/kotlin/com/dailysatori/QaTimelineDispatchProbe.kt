package com.dailysatori
import android.app.Application
import android.content.Intent
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import androidx.work.testing.WorkManagerTestInitHelper
import androidx.lifecycle.viewModelScope
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import com.dailysatori.core.worker.AsyncTaskScheduler
import com.dailysatori.core.worker.ExternalFavoriteSyncScheduler
import com.dailysatori.core.worker.externalFavoriteSyncUniqueKey
import com.dailysatori.data.repository.*
import com.dailysatori.service.contentsource.ContentSourceRemovalService
import com.dailysatori.service.externalfavorites.*
import com.dailysatori.service.remotenews.*
import com.dailysatori.shared.db.DailySatoriDatabase
import com.dailysatori.ui.feature.settings.remotenews.RemoteNewsSettingsViewModel
import com.dailysatori.ui.feature.settings.remotenews.X_TIMELINE_API_TRANSPORT
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.headersOf
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.*

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = QaTimelineProbeApplication::class)
class QaTimelineDispatchProbe {
    @Test fun timelineCompletionMustNotQueueBookmarksWithSameLocalId() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<Application>()
        WorkManagerTestInitHelper.initializeTestWorkManager(app)
        java.sql.DriverManager.registerDriver(Class.forName("org.sqlite.JDBC", true, javaClass.classLoader)
            .getDeclaredConstructor().newInstance() as java.sql.Driver)
        val sql = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        DailySatoriDatabase.Schema.create(sql)
        val db = DailySatoriDatabase(sql)
        val tasks = AsyncTaskRepository(db)
        val sources = RemoteNewsSourceRepository(db)
        val bookmarks = ExternalFavoriteSourceRepository(db)
        val credentials = XTimelineCredentialRepository(db)
        val links = ContentSourceLinkRepository(db)
        val favoriteId = bookmarks.save(provider = "x", displayName = "Keeps bookmarks", accountId = "42",
            accountName = "@fixture", authJson = "{\"access_token\":\"fake-bookmark\"}", configJson = """{"transport":"api"}""")
        var pending: XOAuthPendingSession? = null
        val session = object : XOAuthSessionStore {
            override fun save(session: XOAuthPendingSession) { pending = session }
            override fun load() = pending
            override fun clear() { pending = null }
        }
        val http = HttpClient(MockEngine { request ->
            assertEquals("api.x.com", request.url.host)
            val body = when (request.url.encodedPath) {
                "/2/oauth2/token" -> """{"access_token":"fake-timeline","refresh_token":"fake-refresh","expires_in":7200}"""
                "/2/users/me" -> """{"data":{"id":"42","username":"fixture","name":"Fixture"}}"""
                else -> error("Unexpected mock request path")
            }
            respond(body, headers = headersOf(HttpHeaders.ContentType, "application/json"))
        })
        val scheduler = AsyncTaskScheduler(app)
        val favoriteScheduler = ExternalFavoriteSyncScheduler(app, tasks, scheduler, bookmarks)
        val oauth = XOAuthCoordinator("fake-client", "dailysatori://oauth/x", http, bookmarks, session,
            timelineAuthorization = XTimelineAuthorizationService(sources, credentials, db))
        startKoin { modules(module {
            single { oauth }; single { tasks }; single { bookmarks }; single { scheduler }; single { favoriteScheduler }
        }) }
        Dispatchers.setMain(UnconfinedTestDispatcher())
        val vm = RemoteNewsSettingsViewModel(sources, RemoteArticleSyncRepository(db), tasks, scheduler,
            RemoteNewsService(http), RemoteFeedHistoryRepository(db), RemoteFeedSyncStateRepository(db), links,
            ContentSourceRemovalService(db, bookmarks, sources, links), oauth, credentials)
        val activity = Robolectric.buildActivity(MainActivity::class.java).get()
        try {
            vm.openAdd(X_TIMELINE_API_TRANSPORT)
            val url = assertNotNull(vm.startTimelineAuthorization())
            assertFalse(url.contains("bookmark.read"))
            val state = assertNotNull(pending).state
            val uri = Uri.parse("dailysatori://oauth/x?code=fake-code&state=" + state)
            MainActivity::class.java.getDeclaredMethod("handleOAuthIntent", Intent::class.java).apply {
                isAccessible = true
            }.invoke(activity, Intent(Intent.ACTION_VIEW, uri))
            withTimeout(4_000) {
                while (vm.state.value.editor.timelineAccount != "@fixture" ||
                    tasks.getLatestByUniqueKey("remote_article_sync:source:" + favoriteId) == null) delay(15)
            }
            assertEquals(favoriteId, vm.state.value.editor.editingId, "remote and bookmarks IDs deliberately collide")
            val accidental = withTimeoutOrNull(1_800) {
                while (true) {
                    val job = tasks.getLatestByUniqueKey(externalFavoriteSyncUniqueKey(favoriteId, "sync"))
                    if (job != null) return@withTimeoutOrNull job.id
                    delay(15)
                }
                @Suppress("UNREACHABLE_CODE")
                null
            }
            assertNull(accidental, "An authorized timeline already reached the right VM and scheduled remote sync, but queued bookmarks too")
        } finally {
            vm.viewModelScope.cancel()
            Dispatchers.resetMain()
            stopKoin()
            http.close()
            sql.close()
        }
    }
}

class QaTimelineProbeApplication : DailySatoriApplication() { override fun onCreate() = Unit }
