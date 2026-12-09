package com.dailysatori.service.externalfavorites

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import androidx.work.testing.WorkManagerTestInitHelper
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import com.dailysatori.core.worker.ExternalFavoriteSyncScheduler
import com.dailysatori.data.repository.AsyncTaskRepository
import com.dailysatori.data.repository.ExternalFavoriteItemRepository
import com.dailysatori.data.repository.ExternalFavoriteSourceRepository
import com.dailysatori.data.repository.SettingRepository
import com.dailysatori.service.externalfavorites.ExternalFavoriteProvider
import com.dailysatori.shared.db.DailySatoriDatabase
import com.dailysatori.ui.feature.settings.externalfavorites.ExternalFavoritesSettingsViewModel
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Reconnecting a GitHub subscription from the real settings ViewModel must add or replace the PAT while
 * keeping the stored RSS subscription intact: the same row, the same RSS address/token, the same
 * transport. Only the API credential changes, and only after the token resolves to the same account.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class GitHubReconnectKeepsRssTest {

    private lateinit var driver: JdbcSqliteDriver
    private lateinit var db: DailySatoriDatabase
    private lateinit var sources: ExternalFavoriteSourceRepository
    private lateinit var items: ExternalFavoriteItemRepository
    private lateinit var scheduler: ExternalFavoriteSyncScheduler

    @Before
    fun setUp() {
        val app: Application = ApplicationProvider.getApplicationContext()
        WorkManagerTestInitHelper.initializeTestWorkManager(app)
        // Robolectric's sandbox does not always run driver service loading; register it explicitly.
        val jdbcDriver = Class.forName("org.sqlite.JDBC", true, javaClass.classLoader)
            .getDeclaredConstructor()
            .newInstance() as java.sql.Driver
        java.sql.DriverManager.registerDriver(jdbcDriver)
        driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        DailySatoriDatabase.Schema.create(driver)
        db = DailySatoriDatabase(driver)
        sources = ExternalFavoriteSourceRepository(db)
        items = ExternalFavoriteItemRepository(db)
        scheduler = ExternalFavoriteSyncScheduler(app)
        Dispatchers.setMain(UnconfinedTestDispatcher())
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
        driver.close()
    }

    @Test
    fun editingConnectionFromTheSettingsViewModelKeepsTheRssSubscription() = runBlocking {
        val sourceId = createGitHubRss()
        val viewModel = viewModel(accountId = "9001", login = "octocat")
        viewModel.beginEdit(sourceId)
        viewModel.updateGitHubToken("ghp_synthetic_pat")
        viewModel.updateClaimLocalAccount(true)
        viewModel.connectGitHub(
            intent = ExternalAuthIntent.reauthorize,
            claimLocalAccount = true,
            onConnected = {},
        )
        awaitState(viewModel) { it.editingSourceId == null && it.connectingGitHub.not() }

        val source = assertNotNull(sources.getById(sourceId), "the claim updates the existing row")
        assertEquals(sourceId, source.id)
        assertEquals("9001", source.account_id)
        assertEquals("octocat", source.account_name)
        assertTrue(source.usesGitHubRssTransport(), "reconnecting must not switch the active transport")
        assertEquals("https://private.example.com/gh", gitHubStarsRssSubscription(source.auth_json)?.url)
        assertEquals("rss-secret", gitHubStarsRssSubscription(source.auth_json)?.token)
        assertEquals(
            "ghp_synthetic_pat",
            kotlinx.serialization.json.Json.parseToJsonElement(source.auth_json)
                .let { it as kotlinx.serialization.json.JsonObject }["access_token"]
                .let { it as kotlinx.serialization.json.JsonPrimitive }.content,
        )
        assertEquals(1L, items.countBySource(sourceId), "saved stars stay attached to the same row")

        // Switching to the API keeps the subscription for a later return.
        viewModel.switchGitHubToApi(sourceId, claimLocalAccount = false)
        awaitState(viewModel) { it.switchingTransport.not() }
        val switched = assertNotNull(sources.getById(sourceId))
        assertTrue(!switched.usesGitHubRssTransport())
        assertEquals("https://private.example.com/gh", gitHubStarsRssSubscription(switched.auth_json)?.url)
        assertEquals("rss-secret", gitHubStarsRssSubscription(switched.auth_json)?.token)
    }

    @Test
    fun aTokenForAnotherAccountIsRejectedAndTheStoredSubscriptionIsUntouched() = runBlocking {
        val sourceId = createGitHubRss()
        val before = assertNotNull(sources.getById(sourceId))

        // Another row already owns the verified account: claiming it must be refused.
        val ownerId = sources.save(
            provider = ExternalFavoriteProvider.GITHUB.id,
            displayName = "GitHub Stars",
            accountId = "9009",
            accountName = "owner",
            authJson = "{\"access_token\":\"ghp_owner\",\"github_rss_url\":\"https://private.example.com/owner\",\"github_rss_token\":\"owner-secret\"}",
            enabled = true,
            configJson = "{\"transport\":\"rss\"}",
        )
        val conflict = viewModel(accountId = "9009", login = "owner")
        conflict.beginEdit(sourceId)
        conflict.updateGitHubToken("ghp_synthetic_conflict")
        conflict.updateClaimLocalAccount(true)
        conflict.connectGitHub(intent = ExternalAuthIntent.reauthorize, claimLocalAccount = true, onConnected = {})
        awaitState(conflict) { it.connectingGitHub.not() && it.message != null }
        val unchanged = assertNotNull(sources.getById(sourceId))
        assertEquals(before.account_id, unchanged.account_id)
        assertEquals(before.auth_json, unchanged.auth_json)
        assertEquals(before.config_json, unchanged.config_json)
        assertEquals("owner-secret", gitHubStarsRssSubscription(assertNotNull(sources.getById(ownerId)).auth_json)?.token)

        // A bound account cannot be taken over by a different verified account either.
        val boundId = sources.save(
            provider = ExternalFavoriteProvider.GITHUB.id,
            displayName = "GitHub Stars",
            accountId = "9001",
            accountName = "octocat",
            authJson = "{\"access_token\":\"ghp_existing\",\"github_rss_url\":\"https://private.example.com/gh\",\"github_rss_token\":\"rss-secret\"}",
            enabled = true,
            configJson = "{\"transport\":\"rss\"}",
        )
        val mismatch = viewModel(accountId = "9002", login = "other")
        mismatch.beginEdit(boundId)
        mismatch.updateGitHubToken("ghp_synthetic_third")
        mismatch.connectGitHub(intent = ExternalAuthIntent.reauthorize, claimLocalAccount = false, onConnected = {})
        awaitState(mismatch) { it.connectingGitHub.not() }
        val kept = assertNotNull(sources.getById(boundId))
        assertEquals("9001", kept.account_id)
        assertEquals("rss-secret", gitHubStarsRssSubscription(kept.auth_json)?.token)
        assertEquals("https://private.example.com/gh", gitHubStarsRssSubscription(kept.auth_json)?.url)
    }

    private fun createGitHubRss(): Long {
        val id = sources.save(
            provider = ExternalFavoriteProvider.GITHUB.id,
            displayName = "GitHub Stars",
            accountId = "github-rss-local-1",
            accountName = "RSS",
            authJson = "{\"access_token\":\"ghp_old\",\"github_rss_url\":\"https://private.example.com/gh\",\"github_rss_token\":\"rss-secret\"}",
            enabled = true,
            configJson = "{\"transport\":\"rss\"}",
        )
        items.upsertDraft(
            id,
            ExternalFavoriteItemDraft(
                provider = ExternalFavoriteProvider.GITHUB.id,
                externalId = "https://github.com/o/r",
                canonicalUrl = "https://github.com/o/r",
                title = "o/r",
                text = "",
                authorName = "",
                sourceCreatedAt = null,
                favoritedAt = null,
                normalizedJson = "{}",
                contentHash = "h",
                aiInputHash = "a",
            ),
        )
        return id
    }

    private fun viewModel(accountId: String, login: String): ExternalFavoritesSettingsViewModel {
        val engine = MockEngine { request ->
            if (request.url.toString().endsWith("/user")) {
                val numericId = accountId.filter { it.isDigit() }.ifBlank { "0" }
                respond(
                    content = "{\"id\":\"" + numericId + "\",\"login\":\"" + login + "\",\"name\":\"" + login + "\"}",
                    status = HttpStatusCode.OK,
                    headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                )
            } else {
                respond(content = "{}", status = HttpStatusCode.OK)
            }
        }
        val connector = GitHubStarsConnector(HttpClient(engine))
        val switchService = GitHubStarsRssSwitchService(
            sources,
            items,
            GitHubStarsRssReader(),
            verifyApiCredential = { accountId },
            authService = ExternalAccountAuthService(sources),
        )
        return ExternalFavoritesSettingsViewModel(
            sourceRepo = sources,
            itemRepo = items,
            scheduler = scheduler,
            asyncTaskRepo = AsyncTaskRepository(db),
            xOAuthCoordinator = XOAuthCoordinator(
                clientId = "",
                redirectUri = "dailysatori://oauth/x",
                httpClient = null,
                sourceRepo = sources,
                sessionStore = null,
            ),
            settingRepo = SettingRepository(db),
            gitHubConnector = connector,
            gitHubRssSwitchService = switchService,
            removalService = com.dailysatori.service.contentsource.ContentSourceRemovalService(
                db,
                sources,
                com.dailysatori.data.repository.RemoteNewsSourceRepository(db),
                com.dailysatori.data.repository.ContentSourceLinkRepository(db),
            ),
        )
    }

    private suspend fun awaitState(
        viewModel: ExternalFavoritesSettingsViewModel,
        predicate: (com.dailysatori.ui.feature.settings.externalfavorites.ExternalFavoritesSettingsState) -> Boolean,
    ) {
        withTimeout(5_000) {
            while (!predicate(viewModel.state.value)) delay(10)
        }
    }
}
