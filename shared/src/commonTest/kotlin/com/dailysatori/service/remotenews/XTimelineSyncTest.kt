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
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * The authorized timeline: fixed reverse_chronological endpoint, the user's own bearer token, since_id
 * from the last complete run, newest-first storage, one copy of a post, and a high-water mark that only
 * advances on a complete run.
 */
class XTimelineSyncTest {

    private fun page(ids: List<Long>, next: String?): String = buildString {
        append("""{"data":[""")
        append(ids.joinToString(",") { """{"id":"$it","text":"post $it"}""" })
        append("]")
        if (next != null) append(""","meta":{"next_token":"$next"}""") else append(""","meta":{}""")
        append("}")
    }

    private class Env(private val pages: (String?, Long?) -> Pair<HttpStatusCode, String>) {
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        val db: DailySatoriDatabase
        val sources: RemoteNewsSourceRepository
        val credentials: XTimelineCredentialRepository
        val syncRepo: RemoteArticleSyncRepository
        val gate: ContentSourceOwnershipGate
        val sourceId: Long
        val requests = mutableListOf<Pair<String, String?>>()
        val http: HttpClient
        val service: XTimelineSyncService

        init {
            DailySatoriDatabase.Schema.create(driver)
            db = DailySatoriDatabase(driver)
            sources = RemoteNewsSourceRepository(db)
            credentials = XTimelineCredentialRepository(db)
            syncRepo = RemoteArticleSyncRepository(db)
            gate = ContentSourceOwnershipGate(db)
            sourceId = sources.saveMode(
                id = null, name = "X 时间轴", mode = ContentTransportMode.API,
                address = "https://api.x.com/2/users/42/timelines/reverse_chronological", token = "",
                enabled = true, purpose = REMOTE_SOURCE_PURPOSE_X_TIMELINE,
            )
            credentials.save(sourceId, "42", "@me", """{"access_token":"fake-user-token"}""", cursor = "")
            http = HttpClient(MockEngine { request ->
                requests += request.url.toString() to request.headers[HttpHeaders.Authorization]
                val (status, body) = pages(request.url.parameters["pagination_token"], request.url.parameters["since_id"]?.toLongOrNull())
                respond(body, status, headersOf(HttpHeaders.ContentType to listOf("application/json")))
            })
            service = XTimelineSyncService(sources, credentials, RemoteArticleSyncService(ArticleRepository(db), syncRepo), XTimelineClient(http), gate)
        }

        fun owner() = assertNotNull(gate.remoteOwnerOf(assertNotNull(gate.remoteSource(sourceId))))
        fun cursor(): String = credentials.get(sourceId)?.cursor.orEmpty()
        fun close() { http.close(); driver.close() }
    }

    @Test
    fun aCompleteRunAdvancesTheHighWaterAndTheNextRunAsksOnlyForNewerPosts() = runBlocking {
        val env = Env { pagination, since ->
            when {
                since == 30L -> HttpStatusCode.OK to page(listOf(31, 32), null)
                pagination == "p2" -> HttpStatusCode.OK to page(listOf(10, 5), null)
                else -> HttpStatusCode.OK to page(listOf(30, 20), "p2")
            }
        }
        try {
            val first = env.service.sync(env.sourceId, "2026-12-07", 1L, env.owner())
            assertTrue(first.entryRead)
            assertEquals(4, first.inserted)
            assertTrue(env.cursor().contains("\"high\":30"))
            assertEquals(2, env.requests.size)

            val second = env.service.sync(env.sourceId, "2026-12-07", 2L, env.owner())
            assertEquals(2, second.inserted, "only the two newer posts are read")
            val last = env.requests.last().first
            assertTrue(last.contains("since_id=30"), "the confirmed high-water is the request boundary: " + last)
            assertTrue(!last.contains("pagination_token="), "a completed run starts a fresh page walk")
            assertEquals(6L, env.syncRepo.countBySource(env.sourceId))
            assertTrue(env.cursor().contains(""""high":32"""))
        } finally {
            env.close()
        }
    }

    @Test
    fun overlappingPagesNeverStopTheWalkEarly() = runBlocking {
        val env = Env { pagination, _ ->
            when (pagination) {
                "p2" -> HttpStatusCode.OK to page(listOf(20, 10), "p3")
                "p3" -> HttpStatusCode.OK to page(listOf(5, 1), null)
                else -> HttpStatusCode.OK to page(listOf(30, 20), "p2")
            }
        }
        try {
            val result = env.service.sync(env.sourceId, "2026-12-07", 1L, env.owner(), maxPages = 5)

            assertEquals(5, result.inserted, "the overlapping post is stored once, the walk still reaches p3")
            assertEquals(3, env.requests.size)
            assertEquals(5L, env.syncRepo.countBySource(env.sourceId))
            assertTrue(env.cursor().contains("\"high\":30"))
        } finally {
            env.close()
        }
    }

    @Test
    fun aFailedPageKeepsTheConfirmedHighWaterAndTheContinuation() = runBlocking {
        var failSecondPage = true
        val env = Env { pagination, _ ->
            when {
                pagination == "p2" && failSecondPage -> HttpStatusCode.InternalServerError to "{}"
                pagination == "p2" -> HttpStatusCode.OK to page(listOf(10), null)
                else -> HttpStatusCode.OK to page(listOf(30, 20), "p2")
            }
        }
        try {
            val failed = env.service.sync(env.sourceId, "2026-12-07", 1L, env.owner(), maxPages = 3)
            assertTrue(failed.transient)
            assertTrue(env.cursor().contains("high\":0"), "a failed run never advances the mark")
            assertTrue(env.cursor().contains("next\":\"p2"), "the continuation of the same configuration is kept")
            assertTrue(env.service.hasPendingContinuation(env.sourceId))

            failSecondPage = false
            val retried = env.service.sync(env.sourceId, "2026-12-07", 2L, env.owner(), maxPages = 3)
            assertTrue(retried.entryRead)
            assertEquals(3L, env.syncRepo.countBySource(env.sourceId), "the retry stores only what is missing")
            assertTrue(env.cursor().contains("\"high\":30"))
            assertFalse(env.service.hasPendingContinuation(env.sourceId))
        } finally {
            env.close()
        }
    }

    @Test
    fun aSecondPageRateLimitIsRetryableAndKeepsThatPageCursor() = runBlocking {
        val env = Env { pagination, _ ->
            when (pagination) {
                "p2" -> HttpStatusCode.TooManyRequests to "{}"
                else -> HttpStatusCode.OK to page(listOf(30, 20), "p2")
            }
        }
        try {
            val result = env.service.sync(env.sourceId, "2026-12-07", 1L, env.owner(), maxPages = 3)

            assertEquals(XTimelineSyncStatus.RETRYABLE, result.status)
            assertTrue(result.transient)
            assertTrue(env.cursor().contains("p2"), "the failed page stays as the continuation")
            assertEquals(2L, env.syncRepo.countBySource(env.sourceId), "only the stored first page")
        } finally { env.close() }
    }

    @Test
    fun aBoundedRunReportsPartialAndKeepsItsContinuation() = runBlocking {
        val env = Env { pagination, _ ->
            when (pagination) {
                "p2" -> HttpStatusCode.OK to page(listOf(10), "p3")
                else -> HttpStatusCode.OK to page(listOf(30, 20), "p2")
            }
        }
        try {
            val result = env.service.sync(env.sourceId, "2026-12-07", 1L, env.owner(), maxPages = 2)

            assertEquals(XTimelineSyncStatus.PARTIAL, result.status)
            assertTrue(env.cursor().contains("p3"), "the next batch is stored for a bounded continuation")
        } finally { env.close() }
    }

    @Test
    fun anAuthFailureNeverAdvancesAnything() = runBlocking {
        val env = Env { _, _ -> HttpStatusCode.Unauthorized to "{}" }
        try {
            val result = env.service.sync(env.sourceId, "2026-12-07", 1L, env.owner())
            assertEquals(false, result.entryRead)
            assertEquals(false, result.transient)
            assertTrue(result.failures.single().contains("重新授权"))
            assertEquals("", env.cursor())
            assertEquals(0L, env.syncRepo.countBySource(env.sourceId))
        } finally {
            env.close()
        }
    }
}
