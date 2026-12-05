package com.dailysatori.ui.feature.settings.contentsources

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import com.dailysatori.data.repository.ExternalFavoriteItemRepository
import com.dailysatori.data.repository.ExternalFavoriteSourceRepository
import com.dailysatori.data.repository.RemoteNewsSourceRepository
import com.dailysatori.service.externalfavorites.ExternalFavoriteProvider
import com.dailysatori.shared.db.DailySatoriDatabase
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class ContentSourcesSettingsViewModelTest {
    private fun newDb(): Pair<JdbcSqliteDriver, DailySatoriDatabase> {
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        DailySatoriDatabase.Schema.create(driver)
        return driver to DailySatoriDatabase(driver)
    }

    private fun runVmTest(block: suspend kotlinx.coroutines.test.TestScope.(kotlinx.coroutines.test.TestDispatcher) -> Unit) = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        try {
            block(dispatcher)
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun groupsSourcesByActualTransportWithoutFalselyLabelingLegacyApisAsRss() = runVmTest { dispatcher ->
        val (driver, db) = newDb()
        driver.use {
            val favSources = ExternalFavoriteSourceRepository(db)
            val favItems = ExternalFavoriteItemRepository(db)
            val remoteSources = RemoteNewsSourceRepository(db)

            val xId = favSources.save(
                provider = ExternalFavoriteProvider.X.id,
                displayName = "X 收藏",
                accountId = "x-1",
                accountName = "@alice",
                authJson = """{"access_token":"tok"}""",
                configJson = """{"history_complete":true}""",
            )
            favSources.save(
                provider = ExternalFavoriteProvider.GITHUB.id,
                displayName = "GitHub Stars",
                accountId = "gh-1",
                accountName = "octocat",
                authJson = """{"token":"ghp_secret"}""",
                configJson = "",
            )
            remoteSources.save(
                id = null,
                name = "科技订阅",
                baseUrl = "https://feeds.example.test/private?key=dont-leak",
                apiToken = "secret-bearer",
                enabled = true,
            )

            val vm = ContentSourcesSettingsViewModel(
                favoriteSourceRepo = favSources,
                favoriteItemRepo = favItems,
                remoteNewsSourceRepo = remoteSources,
                ioDispatcher = dispatcher,
            )
            vm.load()
            advanceUntilIdle()

            val before = vm.state.value
            // Legacy X has no active transport; offer migration alongside RSS sources, not direct accounts.
            val legacyX = before.rssRows.single { it.kind == ContentSourceRowKind.X_FAVORITES }
            assertEquals(xId, legacyX.sourceId)
            assertTrue(legacyX.subtitle.contains("待配置 RSS"))
            assertTrue(legacyX.needsAttention)
            assertFalse(before.directRows.any { it.kind == ContentSourceRowKind.X_FAVORITES })

            // GitHub Stars is always under direct account connection as GitHub API
            val github = before.directRows.single { it.kind == ContentSourceRowKind.GITHUB_STARS }
            assertTrue(github.subtitle.contains("GitHub API"))
            assertFalse(github.subtitle.contains("ghp_secret"))

            // Remote RSS source is under RSS group and never leaks URL/query/token
            val remote = before.rssRows.single { it.kind == ContentSourceRowKind.REMOTE_RSS }
            assertEquals("科技订阅", remote.title)
            assertFalse(remote.subtitle.contains("dont-leak"))
            assertFalse(remote.subtitle.contains("secret-bearer"))
            assertFalse(remote.subtitle.contains("feeds.example.test"))

            // Migration updates the same X row; GitHub stays unchanged
            favSources.switchToRssTransport(
                id = xId,
                authJson = """{"rss_url":"https://rss.example.test/secret?k=999"}""",
                configJson = """{"transport":"rss","x_rss_scope":"current_window","x_transport_generation":1}""",
            )
            vm.load()
            advanceUntilIdle()

            val after = vm.state.value
            val switchedX = after.rssRows.single { it.kind == ContentSourceRowKind.X_FAVORITES }
            assertEquals(xId, switchedX.sourceId)
            assertTrue(switchedX.subtitle.contains("私有 RSS"))
            assertFalse(switchedX.subtitle.contains("已完成"))
            assertFalse(switchedX.subtitle.contains("rss.example.test"))
            assertFalse(switchedX.subtitle.contains("999"))
            assertFalse(switchedX.needsAttention)
            assertFalse(after.directRows.any { it.kind == ContentSourceRowKind.X_FAVORITES })

            // GitHub Stars remains in direct group untouched
            val githubAfter = after.directRows.single { it.kind == ContentSourceRowKind.GITHUB_STARS }
            assertTrue(githubAfter.subtitle.contains("GitHub API"))
        }
    }

    @Test
    fun emptyWorkspaceShowsRealRssAndGitHubEntriesWithoutFakeXCreation() = runVmTest { dispatcher ->
        val (driver, db) = newDb()
        driver.use {
            val vm = ContentSourcesSettingsViewModel(
                favoriteSourceRepo = ExternalFavoriteSourceRepository(db),
                favoriteItemRepo = ExternalFavoriteItemRepository(db),
                remoteNewsSourceRepo = RemoteNewsSourceRepository(db),
                ioDispatcher = dispatcher,
            )
            vm.load()
            advanceUntilIdle()

            val state = vm.state.value
            assertTrue(state.rssRows.any { it.kind == ContentSourceRowKind.REMOTE_RSS_EMPTY })
            assertTrue(state.directRows.any { it.kind == ContentSourceRowKind.GITHUB_STARS_EMPTY })
            assertFalse(state.rssRows.any { it.kind == ContentSourceRowKind.X_FAVORITES })
            assertFalse(state.directRows.any { it.kind == ContentSourceRowKind.X_FAVORITES })
        }
    }

    @Test
    fun v6ScreensAreFullScreenWithoutDialogsBottomSheetsOrLegacyGroupTabs() {
        val xScreen = java.io.File(
            "src/main/kotlin/com/dailysatori/ui/feature/settings/contentsources/XFavoritesRssSettingsScreen.kt",
        ).readText()
        val listScreen = java.io.File(
            "src/main/kotlin/com/dailysatori/ui/feature/settings/contentsources/ContentSourcesSettingsScreen.kt",
        ).readText()
        val navHost = java.io.File(
            "src/main/kotlin/com/dailysatori/core/navigation/NavHost.kt",
        ).readText()

        assertFalse(xScreen.contains("AlertDialog("))
        assertFalse(xScreen.contains("ModalBottomSheet("))
        assertFalse(xScreen.contains("useGroupNavigation = true"))
        assertFalse(listScreen.contains("AlertDialog("))
        assertFalse(listScreen.contains("ModalBottomSheet("))
        assertFalse(listScreen.contains("useGroupNavigation = true"))
        assertTrue(xScreen.contains("确认为收藏并切换"))
        assertTrue(xScreen.contains("statusBarsPadding()"))
        assertTrue(xScreen.contains("imePadding()"))
        // X settings uses a dedicated typed Navigation route, not parent rememberSaveable destination branches
        assertFalse(listScreen.contains("X_RSS"))
        assertFalse(xScreen.contains("key = \"x-favorites-rss-"))
        val routes = java.io.File("src/main/kotlin/com/dailysatori/core/navigation/Routes.kt").readText()
        val externalFavScreen = java.io.File(
            "src/main/kotlin/com/dailysatori/ui/feature/settings/externalfavorites/ExternalFavoritesSettingsScreen.kt",
        ).readText()
        assertTrue(routes.contains("data class XFavoritesRssSettingsRoute(val sourceId: Long? = null)"))
        assertTrue(navHost.contains("measuredDestination<XFavoritesRssSettingsRoute>"))
        assertFalse(externalFavScreen.contains("xRssSourceId"))
        // AddContentSourceScreen offers RSS news, X favorites RSS, and GitHub Stars direct connection
        assertTrue(listScreen.contains("新闻 RSS"))
        assertTrue(listScreen.contains("X 收藏 RSS"))
        assertTrue(listScreen.contains("GitHub Stars"))
        assertFalse(listScreen.contains("将在后续版本支持"))
        // Original deep links preserved
        assertTrue(navHost.contains("measuredDestination<ProfileExternalFavoritesRoute>"))
        assertTrue(navHost.contains("measuredDestination<RemoteNewsSettingsRoute>"))
    }
}
