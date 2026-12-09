package com.dailysatori.service.remotenews

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import com.dailysatori.data.repository.ExternalFavoriteSourceRepository
import com.dailysatori.data.repository.RemoteNewsSourceRepository
import com.dailysatori.data.repository.XTimelineCredentialRepository
import com.dailysatori.service.contentsource.ContentTransportMode
import com.dailysatori.service.contentsource.REMOTE_SOURCE_PURPOSE_X_TIMELINE
import com.dailysatori.service.externalfavorites.ExternalFavoriteProvider
import com.dailysatori.shared.db.DailySatoriDatabase
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * A verified authorization writes exactly one timeline row's own credential. The same account's bookmark
 * row is a different table row with a different credential and must stay untouched; a stale generation
 * writes nothing and never switches the transport.
 */
class XTimelineAuthorizationTest {

    private fun fixture(block: (DailySatoriDatabase, Long, Long) -> Unit) {
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        try {
            DailySatoriDatabase.Schema.create(driver)
            val db = DailySatoriDatabase(driver)
            val sources = RemoteNewsSourceRepository(db)
            val favorites = ExternalFavoriteSourceRepository(db)
            val timeline = sources.saveMode(
                id = null, name = "X 时间轴", mode = ContentTransportMode.RSS,
                address = "https://feed.example/my-timeline", token = "kept-rss-token",
                enabled = true, purpose = REMOTE_SOURCE_PURPOSE_X_TIMELINE,
            )
            val bookmark = favorites.save(
                provider = ExternalFavoriteProvider.X.id, displayName = "X 收藏",
                accountId = "42", accountName = "@me", authJson = """{"access_token":"bookmark-token"}""",
                enabled = true, configJson = """{"transport":"api"}""",
            )
            block(db, timeline, bookmark)
        } finally {
            driver.close()
        }
    }

    @Test
    fun aVerifiedAuthorizationBindsOnlyThatTimelineRowAndKeepsItsRss() = fixture { db, timeline, bookmark ->
        val sources = RemoteNewsSourceRepository(db)
        val favorites = ExternalFavoriteSourceRepository(db)
        val credentials = XTimelineCredentialRepository(db)
        val service = XTimelineAuthorizationService(sources, credentials, db)
        val before = assertNotNull(sources.getById(timeline))

        val outcome = service.apply(
            sourceId = timeline,
            expectedGeneration = before.config_generation,
            accountId = "42",
            accountName = "@me",
            authJson = """{"access_token":"timeline-token","refresh_token":"r"}""",
        )

        assertEquals(XTimelineAuthOutcome.Applied(timeline), outcome)
        val after = assertNotNull(sources.getById(timeline))
        assertEquals("https://feed.example/my-timeline", after.rss_url, "the self-provided RSS address stays")
        assertEquals("kept-rss-token", after.rss_token, "the RSS credential stays")
        assertEquals(ContentTransportMode.API.name.lowercase(), after.transport)
        assertEquals(REMOTE_SOURCE_PURPOSE_X_TIMELINE, after.purpose, "the row stays a timeline")
        assertTrue(after.config_generation > before.config_generation, "switching transport is a new generation")
        val credential = assertNotNull(credentials.get(timeline))
        assertEquals("42", credential.account_id)
        assertEquals("""{"access_token":"timeline-token","refresh_token":"r"}""", credential.auth_json)
        assertEquals("""{"access_token":"bookmark-token"}""",
            favorites.getById(bookmark)?.auth_json, "the bookmark credential is not borrowed or rewritten")
        assertEquals("""{"transport":"api"}""", favorites.getById(bookmark)?.config_json)
    }

    @Test
    fun aStaleAuthorizationWritesNothingAndDoesNotSwitchTheTransport() = fixture { db, timeline, _ ->
        val sources = RemoteNewsSourceRepository(db)
        val credentials = XTimelineCredentialRepository(db)
        val service = XTimelineAuthorizationService(sources, credentials, db)
        val before = assertNotNull(sources.getById(timeline))

        val outcome = service.apply(
            sourceId = timeline,
            expectedGeneration = before.config_generation - 1,
            accountId = "42",
            accountName = "@me",
            authJson = """{"access_token":"stale-token"}""",
        )

        assertEquals(XTimelineAuthOutcome.Stale, outcome)
        assertEquals(null, credentials.get(timeline), "no credential is written for a stale callback")
        val after = assertNotNull(sources.getById(timeline))
        assertEquals(before.transport, after.transport, "the transport is not switched")
        assertEquals(before.config_generation, after.config_generation)
    }

    @Test
    fun aRemovedOrNonTimelineRowIsNeverRecreated() = fixture { db, timeline, _ ->
        val sources = RemoteNewsSourceRepository(db)
        val credentials = XTimelineCredentialRepository(db)
        val service = XTimelineAuthorizationService(sources, credentials, db)
        val generation = assertNotNull(sources.getById(timeline)).config_generation
        sources.remove(timeline)

        assertEquals(
            XTimelineAuthOutcome.Unavailable,
            service.apply(timeline, generation, "42", "@me", """{"access_token":"x"}"""),
        )
        assertEquals(null, credentials.get(timeline))
        assertTrue(sources.getAll().none { it.id == timeline })
    }
}
