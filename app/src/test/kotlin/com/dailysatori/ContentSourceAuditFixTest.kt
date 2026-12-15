package com.dailysatori

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import com.dailysatori.data.repository.ContentSourceLinkRepository
import com.dailysatori.data.repository.ContentSourceLinkSide
import com.dailysatori.data.repository.ExternalFavoriteItemRepository
import com.dailysatori.data.repository.ExternalFavoriteSourceRepository
import com.dailysatori.data.repository.RemoteArticleSyncRepository
import com.dailysatori.data.repository.RemoteFeedHistoryRepository
import com.dailysatori.data.repository.RemoteNewsSourceRepository
import com.dailysatori.service.contentsource.ContentSourceKind
import com.dailysatori.service.contentsource.ContentSourceLinkService
import com.dailysatori.service.contentsource.ContentSourceRegistry
import com.dailysatori.service.contentsource.ContentSourceRemovalService
import com.dailysatori.service.contentsource.ContentTransportMode
import com.dailysatori.service.contentsource.REMOTE_SOURCE_PURPOSE_NEWS
import com.dailysatori.service.contentsource.REMOTE_SOURCE_PURPOSE_X_TIMELINE
import com.dailysatori.service.externalfavorites.ExternalFavoriteProvider
import com.dailysatori.service.hotnews.HOT_NEWS_MODE_OFFICIAL
import com.dailysatori.service.hotnews.HotNewsPlatform
import com.dailysatori.service.hotnews.HotNewsSourceConfig
import com.dailysatori.service.hotnews.HotNewsSourcePreferences
import com.dailysatori.shared.db.DailySatoriDatabase
import com.dailysatori.ui.feature.settings.contentsources.platformSourceRows
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Regressions for the review: platform editor entry, legacy defaults, timeline isolation, insert ids. */
class ContentSourceAuditFixTest {

    private fun db(): Pair<JdbcSqliteDriver, DailySatoriDatabase> {
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        DailySatoriDatabase.Schema.create(driver)
        return driver to DailySatoriDatabase(driver)
    }

    @Test
    fun aPlatformRowOpensItsOwnEditorInsideContentManagement() {
        val screen = listOf(
            java.io.File("src/main/kotlin/com/dailysatori/ui/feature/settings/contentsources/ContentSourcesSettingsScreen.kt"),
            java.io.File("app/src/main/kotlin/com/dailysatori/ui/feature/settings/contentsources/ContentSourcesSettingsScreen.kt"),
        ).first { it.exists() }.readText()

        assertTrue(screen.contains("HotNewsSettingsScreen("))
        assertTrue(screen.contains("ContentSourceDestination.PLATFORM_EDITOR"))
        assertFalse(screen.contains("onOpenHotNews ="))
        assertFalse(screen.contains("onAddPlatformSource ="))
    }

    @Test
    fun aDefaultRowNameSaysWhatTheSourceIs() {
        val preferences = HotNewsSourcePreferences(
            sources = mapOf(
                HotNewsPlatform.GITHUB.key to HotNewsSourceConfig(
                    enabled = true, feedUrl = "", version = 1, mode = HOT_NEWS_MODE_OFFICIAL,
                ),
            ),
        )

        val row = platformSourceRows(
            platforms = preferences.addedPlatforms(HotNewsPlatform.entries),
            preferences = preferences,
            boards = emptyList(),
        ).single()

        assertEquals("GitHub 热点", row.title)
        assertEquals("content_sources.type_official", row.modeKey)
    }

    @Test
    fun legacyRecordsWithoutEnabledStayEnabledAndExplicitFalseStaysDisabled() {
        val json = Json { ignoreUnknownKeys = true }
        // Written by a released version: the field was omitted and meant enabled.
        val legacy = json.decodeFromString<HotNewsSourcePreferences>(
            """{"sources":{"github":{"feedUrl":"https://feed.example/gh.rss","version":2}}}""",
        )
        assertTrue(legacy.source(HotNewsPlatform.GITHUB).enabled)
        assertTrue(legacy.isAdded(HotNewsPlatform.GITHUB))

        val disabled = json.decodeFromString<HotNewsSourcePreferences>(
            """{"sources":{"github":{"enabled":false,"feedUrl":"https://feed.example/gh.rss","version":3}}}""",
        )
        assertFalse(disabled.source(HotNewsPlatform.GITHUB).enabled)

        // Absence of a record is still "not added", never "enabled by default".
        assertFalse(HotNewsSourcePreferences().source(HotNewsPlatform.GITHUB).enabled)
        assertFalse(HotNewsSourcePreferences().isAdded(HotNewsPlatform.GITHUB))
    }

    @Test
    fun aTimelineIsNeverLinkedToTheSameAccountsBookmarks() = runBlocking {
        val (driver, db) = db()
        driver.use {
            val favorites = ExternalFavoriteSourceRepository(db)
            val news = RemoteNewsSourceRepository(db)
            val links = ContentSourceLinkRepository(db)
            val favoriteItems = ExternalFavoriteItemRepository(db)
            val remoteItems = RemoteArticleSyncRepository(db)

            val account = favorites.save(
                provider = ExternalFavoriteProvider.X.id,
                displayName = "X 收藏",
                accountId = "@alice",
                accountName = "@alice",
                authJson = """{"access_token":"t"}""",
                enabled = true,
                configJson = """{"transport":"rss"}""",
            )
            val timeline = news.saveMode(
                id = null, name = "我的时间轴", mode = ContentTransportMode.RSS,
                address = "https://feed.example/timeline", token = "", enabled = true,
                purpose = REMOTE_SOURCE_PURPOSE_X_TIMELINE,
            )
            val subscription = news.saveMode(
                id = null, name = "新闻订阅", mode = ContentTransportMode.RSS,
                address = "https://feed.example/news", token = "", enabled = true,
            )

            val rejected = ContentSourceLinkService(links).link(account, timeline, ContentSourceLinkSide.REMOTE)
            assertTrue(rejected is com.dailysatori.data.repository.ContentSourceLinkResult.Rejected)
            assertNull(links.byRemote(timeline), "a timeline never becomes a link target")

            // A link row written by an older build cannot fold the timeline into another account either.
            val other = favorites.save(
                provider = ExternalFavoriteProvider.X.id, displayName = "X 收藏 2",
                accountId = "@bob", accountName = "@bob", authJson = """{"access_token":"t"}""",
                enabled = true, configJson = """{"transport":"rss"}""",
            )
            db.dailySatoriQueries.insertContentSourceLink(other, timeline, "remote", 1, 1)
            val beforeLink = ContentSourceRegistry(favorites, favoriteItems, news, remoteItems, links).load()
            assertEquals(1, beforeLink.count { it.kind == ContentSourceKind.X_TIMELINE },
                "the timeline is never hidden by a stored link")
            assertTrue(
                beforeLink.single { it.kind == ContentSourceKind.X_TIMELINE }.itemCount == 0L,
                "no account's counts are shown on the timeline",
            )

            assertNotNull(ContentSourceLinkService(links).link(account, subscription, ContentSourceLinkSide.REMOTE)
                .let { it as? com.dailysatori.data.repository.ContentSourceLinkResult.Linked })
            val linked = ContentSourceRegistry(favorites, favoriteItems, news, remoteItems, links).load()
            assertEquals(1, linked.count { it.externalSourceId == account && it.remoteSourceId != null },
                "the real subscription is folded into its own account row")
        }
    }

    @Test
    fun removingALogicalSourceUnlinksInTheSameTransaction() = runBlocking {
        val (driver, db) = db()
        driver.use {
            val favorites = ExternalFavoriteSourceRepository(db)
            val news = RemoteNewsSourceRepository(db)
            val links = ContentSourceLinkRepository(db)
            val removal = ContentSourceRemovalService(db, favorites, news, links)

            val account = favorites.save(
                provider = ExternalFavoriteProvider.GITHUB.id, displayName = "Stars",
                accountId = "42", accountName = "acme", authJson = """{"access_token":"t"}""",
                enabled = true, configJson = "{}",
            )
            val subscription = news.saveMode(
                id = null, name = "订阅", mode = ContentTransportMode.RSS,
                address = "https://feed.example/news", token = "", enabled = true,
            )
            ContentSourceLinkService(links).link(account, subscription, ContentSourceLinkSide.REMOTE)

            removal.remove(account, subscription)

            assertNull(links.byExternal(account))
            assertNull(links.byRemote(subscription))
            assertTrue(favorites.getAll().isEmpty())
            assertTrue(news.getAll().isEmpty())
            assertNotNull(favorites.getById(account), "the stored side survives so its items stay readable")
            assertEquals(REMOTE_SOURCE_PURPOSE_NEWS, news.getById(subscription)?.purpose)
        }
    }

    @Test
    fun addingPublicStarsNeverOverwritesAnExistingAccountSource() = runBlocking {
        val (driver, db) = db()
        driver.use {
            val favorites = ExternalFavoriteSourceRepository(db)
            val seeded = favorites.save(
                provider = ExternalFavoriteProvider.GITHUB.id,
                displayName = "我的 Stars",
                accountId = "42",
                accountName = "acme",
                authJson = """{"access_token":"kept-token"}""",
                enabled = true,
                syncIntervalMinutes = 90,
                configJson = """{"transport":"rss"}""",
            )
            // What a plain save() of the same account does: it rewrites that row. This is why the public
            // add must not use save().
            val before = favorites.getById(seeded)!!
            val result = favorites.createGithubPublicOnly(
                displayName = "GitHub Stars",
                accountId = "42",
                accountName = "acme",
                configJson = """{"transport":"public","public_login":"acme"}""",
            )

            assertTrue(result is ExternalFavoriteSourceRepository.CreateOnlyResult.Existing)
            val after = favorites.getById(seeded)!!
            assertEquals(before.auth_json, after.auth_json, "the stored token is never replaced")
            assertEquals(before.config_json, after.config_json, "the RSS configuration is never replaced")
            assertEquals(before.display_name, after.display_name)
            assertEquals(90L, after.sync_interval_minutes, "the existing schedule is kept")
            assertEquals(1, favorites.getAll().size, "no second source appears for the account")
        }
    }

    @Test
    fun aTrulyNewPublicAccountIsCreatedOnce() = runBlocking {
        val (driver, db) = db()
        driver.use {
            val favorites = ExternalFavoriteSourceRepository(db)
            val first = favorites.createGithubPublicOnly(
                displayName = "公开 Stars", accountId = "77", accountName = "newbie",
                configJson = com.dailysatori.service.externalfavorites.githubPublicConfigJson("", "newbie"),
            )
            val second = favorites.createGithubPublicOnly(
                displayName = "公开 Stars", accountId = "77", accountName = "newbie",
                configJson = com.dailysatori.service.externalfavorites.githubPublicConfigJson("", "newbie"),
            )

            assertTrue(first is ExternalFavoriteSourceRepository.CreateOnlyResult.Created)
            assertTrue(second is ExternalFavoriteSourceRepository.CreateOnlyResult.Existing)
            assertEquals(1, favorites.getAll().size)
            assertEquals("", favorites.getById((first as ExternalFavoriteSourceRepository.CreateOnlyResult.Created).id)?.auth_json,
                "a public source stores no credential at all")
            assertEquals("官方公开 · 无需 Token", ContentSourceRegistry(favorites, ExternalFavoriteItemRepository(db),
                RemoteNewsSourceRepository(db), RemoteArticleSyncRepository(db), ContentSourceLinkRepository(db))
                .load().single().modeLabel)
        }
    }

    @Test
    fun editingIntoAnotherRowsIdentityIsRefusedWithoutChangingAnything() = runBlocking {
        val (driver, db) = db()
        driver.use {
            val news = RemoteNewsSourceRepository(db)
            val a = news.saveMode(
                id = null, name = "A", mode = ContentTransportMode.RSS,
                address = "https://feed.example/a", token = "t1", enabled = true,
            )
            val b = news.saveMode(
                id = null, name = "B", mode = ContentTransportMode.RSS,
                address = "https://feed.example/b", token = "t1", enabled = true,
            )
            val bBefore = news.getById(b)!!

            val collided = news.saveModeChecked(
                id = b, name = "B", mode = ContentTransportMode.RSS,
                address = "https://feed.example/a", token = "t1", enabled = true,
            )
            assertTrue(collided is com.dailysatori.data.repository.RemoteNewsSaveResult.Duplicate,
                "changing B into A's identity must be refused")
            assertEquals(a, (collided as com.dailysatori.data.repository.RemoteNewsSaveResult.Duplicate).id)
            val bAfter = news.getById(b)!!
            assertEquals(bBefore.base_url, bAfter.base_url, "B keeps its stored address")
            assertEquals(bBefore.rss_token, bAfter.rss_token)
            assertEquals(bBefore.name, bAfter.name)
            assertEquals(2, news.getAll().size)

            // Renaming B alone is a normal edit, not a duplicate.
            val renamed = news.saveModeChecked(
                id = b, name = "B 改名", mode = ContentTransportMode.RSS,
                address = "https://feed.example/b", token = "t1", enabled = true,
            )
            assertTrue(renamed is com.dailysatori.data.repository.RemoteNewsSaveResult.Updated)
            assertEquals("B 改名", news.getById(b)?.name)

            // The same address with another credential is a real second source.
            val otherCredential = news.saveModeChecked(
                id = b, name = "B", mode = ContentTransportMode.RSS,
                address = "https://feed.example/a", token = "t2", enabled = true,
            )
            assertTrue(otherCredential is com.dailysatori.data.repository.RemoteNewsSaveResult.Updated,
                "a different credential never collides with t1")
            assertEquals("https://feed.example/a", news.getById(b)?.base_url)
            assertEquals("t2", news.getById(b)?.rss_token)
        }
    }

    @Test
    fun deletingOneSideKeepsTheOtherAndReleasesTheLink() = runBlocking {
        val (driver, db) = db()
        driver.use {
            val favorites = ExternalFavoriteSourceRepository(db)
            val news = RemoteNewsSourceRepository(db)
            val links = ContentSourceLinkRepository(db)
            val removal = ContentSourceRemovalService(db, favorites, news, links)
            val account = favorites.save(
                provider = ExternalFavoriteProvider.GITHUB.id, displayName = "Stars",
                accountId = "42", accountName = "acme", authJson = """{"access_token":"t"}""",
                enabled = true, configJson = "{}",
            )
            val subscription = news.saveMode(
                id = null, name = "订阅", mode = ContentTransportMode.RSS,
                address = "https://feed.example/news", token = "", enabled = true,
            )
            ContentSourceLinkService(links).link(account, subscription, ContentSourceLinkSide.REMOTE)

            // The news detail deletes only its side.
            removal.remove(externalSourceId = null, remoteSourceId = subscription)

            assertNull(links.validByRemote(subscription))
            assertTrue(news.getAll().isEmpty())
            assertTrue(favorites.getAll().map { it.id } == listOf(account), "the account side is untouched")
            assertFalse(ContentSourceLinkService(links).suppressesExternalSync(account),
                "no stale link keeps the surviving side paused")

            // Re-adding a subscription starts with no inherited association.
            val again = news.saveMode(
                id = null, name = "订阅", mode = ContentTransportMode.RSS,
                address = "https://feed.example/news", token = "", enabled = true,
            )
            assertNull(links.validByRemote(again))
        }
    }

    @Test
    fun aLegacyInvalidLinkCannotSuppressTheLiveSide() = runBlocking {
        val (driver, db) = db()
        driver.use {
            val favorites = ExternalFavoriteSourceRepository(db)
            val news = RemoteNewsSourceRepository(db)
            val links = ContentSourceLinkRepository(db)
            val account = favorites.save(
                provider = ExternalFavoriteProvider.X.id, displayName = "X 收藏",
                accountId = "@alice", accountName = "@alice", authJson = """{"access_token":"t"}""",
                enabled = true, configJson = """{"transport":"rss"}""",
            )
            val timeline = news.saveMode(
                id = null, name = "时间轴", mode = ContentTransportMode.RSS,
                address = "https://feed.example/timeline", token = "", enabled = true,
                purpose = REMOTE_SOURCE_PURPOSE_X_TIMELINE,
            )
            db.dailySatoriQueries.insertContentSourceLink(account, timeline, "remote", 1, 1)

            assertNull(links.validByExternal(account), "an association with a timeline is not usable")
            assertFalse(ContentSourceLinkService(links).suppressesExternalSync(account),
                "history associations never pause the live side")
        }
    }

    @Test
    fun aNewSubscriptionReturnsItsOwnRowAndRefusesADuplicatePull() = runBlocking {
        val (driver, db) = db()
        driver.use {
            val news = RemoteNewsSourceRepository(db)
            val first = news.saveMode(
                id = null, name = "订阅", mode = ContentTransportMode.RSS,
                address = "https://feed.example/news", token = "", enabled = true,
                purpose = REMOTE_SOURCE_PURPOSE_NEWS,
            )
            assertEquals("https://feed.example/news", news.getById(first)?.base_url)
            assertEquals(REMOTE_SOURCE_PURPOSE_NEWS, news.getById(first)?.purpose)

            val duplicate = news.liveSourcesWithAddress(REMOTE_SOURCE_PURPOSE_NEWS, "https://feed.example/news", "rss")
            assertEquals(listOf(first), duplicate.map { it.id }, "the same identity is one source")
            val refused = news.saveModeChecked(
                id = null, name = "同名", mode = ContentTransportMode.RSS,
                address = "https://feed.example/news", token = "", enabled = true,
            )
            assertTrue(refused is com.dailysatori.data.repository.RemoteNewsSaveResult.Duplicate)
            assertEquals(first, (refused as com.dailysatori.data.repository.RemoteNewsSaveResult.Duplicate).id)
            assertEquals(1, news.getAll().size)

            val otherCredential = news.saveModeChecked(
                id = null, name = "同一地址不同凭据", mode = ContentTransportMode.RSS,
                address = "https://feed.example/news", token = "other-token", enabled = true,
            )
            assertTrue(otherCredential is com.dailysatori.data.repository.RemoteNewsSaveResult.Created,
                "a different credential is a real second source")

            val edited = news.saveModeChecked(
                id = first, name = "改过的订阅", mode = ContentTransportMode.RSS,
                address = "https://feed.example/news", token = "", enabled = true,
            )
            assertTrue(edited is com.dailysatori.data.repository.RemoteNewsSaveResult.Updated,
                "editing a source is never treated as its own duplicate")

            // A different purpose or address is a real second source, never merged by name.
            val timeline = news.saveMode(
                id = null, name = "订阅", mode = ContentTransportMode.RSS,
                address = "https://feed.example/news", token = "", enabled = true,
                purpose = REMOTE_SOURCE_PURPOSE_X_TIMELINE,
            )
            assertTrue(timeline != first)
            assertTrue(news.liveSourcesWithAddress(REMOTE_SOURCE_PURPOSE_X_TIMELINE, "https://feed.example/other", "rss").isEmpty())
        }
    }
}
