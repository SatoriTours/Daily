package com.dailysatori.service.remotenews

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import com.dailysatori.data.repository.ArticleRepository
import com.dailysatori.data.repository.RemoteArticleSyncRepository
import com.dailysatori.data.repository.RemoteNewsSourceRepository
import com.dailysatori.data.repository.XTimelineCredentialRepository
import com.dailysatori.service.contentsource.ContentSourceOwnershipGate
import com.dailysatori.service.contentsource.ContentTransportMode
import com.dailysatori.service.contentsource.REMOTE_SOURCE_PURPOSE_X_TIMELINE
import com.dailysatori.shared.db.DailySatoriDatabase
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** One safe refresh with the source's own refresh token; a rejected grant asks for a new authorization. */
class XTimelineRefreshTest {

    private class Env(val firstStatus: HttpStatusCode) {
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        val db: DailySatoriDatabase
        val sources: RemoteNewsSourceRepository
        val credentials: XTimelineCredentialRepository
        val gate: ContentSourceOwnershipGate
        val sourceId: Long
        val tokens = mutableListOf<String?>()
        val requests = mutableListOf<String>()
        val http: HttpClient

        init {
            DailySatoriDatabase.Schema.create(driver)
            db = DailySatoriDatabase(driver)
            sources = RemoteNewsSourceRepository(db)
            credentials = XTimelineCredentialRepository(db)
            gate = ContentSourceOwnershipGate(db)
            sourceId = sources.saveMode(
                id = null, name = "X 时间轴", mode = ContentTransportMode.API,
                address = "https://api.x.com/2/users/42/timelines/reverse_chronological", token = "",
                enabled = true, purpose = REMOTE_SOURCE_PURPOSE_X_TIMELINE,
            )
            credentials.save(sourceId, "42", "@me", ""
                + "{\"access_token\":\"old-token\",\"refresh_token\":\"r1\",\"client_id\":\"row-client\"}", cursor = "")
            http = HttpClient(MockEngine { request ->
                requests += request.url.toString()
                tokens += request.headers[HttpHeaders.Authorization]
                when {
                    request.headers[HttpHeaders.Authorization] == "Bearer new-token" ->
                        respond("""{"data":[{"id":"5","text":"new"}],"meta":{}}""", HttpStatusCode.OK,
                            headersOf(HttpHeaders.ContentType to listOf("application/json")))
                    else -> respond("{}", firstStatus, headersOf(HttpHeaders.ContentType to listOf("application/json")))
                }
            })
        }

        fun owner() = assertNotNull(gate.remoteOwnerOf(assertNotNull(gate.remoteSource(sourceId))))
        fun close() { http.close(); driver.close() }
    }

    @Test
    fun anExpiredAccessTokenIsRefreshedOnceAndTheSameRequestIsRetried() = runBlocking {
        val env = Env(HttpStatusCode.Unauthorized)
        try {
            val service = XTimelineSyncService(
                env.sources, env.credentials,
                RemoteArticleSyncService(ArticleRepository(env.db), RemoteArticleSyncRepository(env.db)),
                XTimelineClient(env.http), env.gate,
                refresher = XTimelineTokenRefresher { refreshToken, clientId ->
                    assertEquals("r1", refreshToken, "only this source's refresh token is used")
                    assertEquals("row-client", clientId, "the client id stored on this row is used")
                    XTimelineRefreshResult.Success(XTimelineTokens("new-token", "r2"))
                },
            )

            val result = service.sync(env.sourceId, "2026-12-07", 1L, env.owner())

            assertTrue(result.entryRead)
            assertEquals(1, result.inserted)
            assertEquals(listOf("Bearer old-token", "Bearer new-token"), env.tokens.take(2))
            assertEquals(2, env.requests.size, "the same page is retried once, no extra page")
            val stored = assertNotNull(env.credentials.get(env.sourceId))
            assertTrue(stored.auth_json.contains("new-token") && stored.auth_json.contains("r2"))
        } finally {
            env.close()
        }
    }

    @Test
    fun aRevokedGrantAsksForANewAuthorizationInsteadOfLooping() = runBlocking {
        val env = Env(HttpStatusCode.Unauthorized)
        try {
            val service = XTimelineSyncService(
                env.sources, env.credentials,
                RemoteArticleSyncService(ArticleRepository(env.db), RemoteArticleSyncRepository(env.db)),
                XTimelineClient(env.http), env.gate,
                refresher = XTimelineTokenRefresher { _, _ -> XTimelineRefreshResult.Revoked },
            )

            val result = service.sync(env.sourceId, "2026-12-07", 1L, env.owner())

            assertEquals(false, result.entryRead)
            assertEquals(false, result.transient, "a revoked grant is not a transient retry")
            assertTrue(result.failures.single().contains("重新授权"))
            assertEquals(1, env.requests.size, "no retry after a rejected refresh")
        } finally {
            env.close()
        }
    }

    @Test
    fun aForbiddenOrRateLimitedResponseNeverTriggersARefresh() = runBlocking {
        for (status in listOf(HttpStatusCode.Forbidden, HttpStatusCode.TooManyRequests)) {
            val env = Env(status)
            try {
                var refreshes = 0
                val service = XTimelineSyncService(
                    env.sources, env.credentials,
                    RemoteArticleSyncService(ArticleRepository(env.db), RemoteArticleSyncRepository(env.db)),
                    XTimelineClient(env.http), env.gate,
                    refresher = XTimelineTokenRefresher { _, _ -> refreshes++; XTimelineRefreshResult.Success(XTimelineTokens("new-token", "r2")) },
                )
                val result = service.sync(env.sourceId, "2026-12-07", 1L, env.owner())
                assertEquals(0, refreshes, status.value.toString() + " must not be treated as a login problem")
                assertEquals(false, result.entryRead)
                assertNull(env.credentials.get(env.sourceId)?.auth_json?.takeIf { it.contains("new-token") })
            } finally {
                env.close()
            }
        }
    }
}
