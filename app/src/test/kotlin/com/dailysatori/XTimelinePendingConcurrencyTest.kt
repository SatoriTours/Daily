package com.dailysatori

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import com.dailysatori.data.repository.ExternalFavoriteSourceRepository
import com.dailysatori.data.repository.RemoteNewsSourceRepository
import com.dailysatori.data.repository.XTimelineCredentialRepository
import com.dailysatori.service.externalfavorites.XOAuthCoordinator
import com.dailysatori.service.externalfavorites.XOAuthPendingSession
import com.dailysatori.service.externalfavorites.XOAuthSessionStore
import com.dailysatori.service.remotenews.XTimelineAuthOutcome
import com.dailysatori.service.remotenews.XTimelineAuthorizationService
import com.dailysatori.shared.db.DailySatoriDatabase
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.headersOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * One local owner for the timeline pending authorization: a cancelled or replaced draft writes nothing,
 * and two late answers of the same request apply exactly once. No sleeps: both answers meet a barrier.
 */
class XTimelinePendingConcurrencyTest {

    private class Sessions : XOAuthSessionStore {
        var pending: XOAuthPendingSession? = null
        override fun save(session: XOAuthPendingSession) { pending = session }
        override fun load() = pending
        override fun clear() { pending = null }
        fun state(): String? = pending?.state
    }

    private fun fixture(block: suspend kotlinx.coroutines.CoroutineScope.(XOAuthCoordinator, Sessions, RemoteNewsSourceRepository, ContentSourceOwnershipCounter) -> Unit) = runBlocking {
        // The shared test JVM may not have registered the SQLite driver yet when classes run in another order.
        runCatching {
            java.sql.DriverManager.registerDriver(
                Class.forName("org.sqlite.JDBC", true, javaClass.classLoader)
                    .getDeclaredConstructor().newInstance() as java.sql.Driver,
            )
        }
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        DailySatoriDatabase.Schema.create(driver)
        val db = DailySatoriDatabase(driver)
        val sources = RemoteNewsSourceRepository(db)
        val credentials = XTimelineCredentialRepository(db)
        val sessions = Sessions()
        val barrier = CompletableDeferred<Unit>()
        val arrived = CompletableDeferred<Unit>()
        val http = HttpClient(MockEngine { request ->
            when (request.url.encodedPath) {
                "/2/oauth2/token" -> respond(
                    """{"access_token":"fake","refresh_token":"r"}""",
                    headers = headersOf(HttpHeaders.ContentType, "application/json"),
                )
                "/2/users/me" -> {
                    arrived.complete(Unit)
                    barrier.await()
                    respond(
                        """{"data":{"id":"42","username":"fixture","name":"Fixture"}}""",
                        headers = headersOf(HttpHeaders.ContentType, "application/json"),
                    )
                }
                else -> error("unexpected path " + request.url.encodedPath)
            }
        })
        val coordinator = XOAuthCoordinator(
            clientId = "fake-client",
            redirectUri = "dailysatori://oauth/x",
            httpClient = http,
            sourceRepo = ExternalFavoriteSourceRepository(db),
            sessionStore = sessions,
            clientIdProvider = { "fake-client" },
            timelineAuthorization = XTimelineAuthorizationService(sources, credentials, db),
        )
        try {
            block(this, coordinator, sessions, sources, ContentSourceOwnershipCounter(http, barrier, arrived))
        } finally {
            http.close()
            driver.close()
        }
    }

    /** Test-only access to the barrier so each answer waits for the same release point. */
    private class ContentSourceOwnershipCounter(
        val http: HttpClient,
        val barrier: CompletableDeferred<Unit>,
        val arrived: CompletableDeferred<Unit>,
    )

    @Test
    fun cancellingOneDraftAndStartingAnotherNeverCreatesTheOldRow() = fixture { coordinator, sessions, sources, gate ->
        val a = coordinator.startTimelineDraftAuthorization("草稿 A")
        assertEquals(a.requestId, sessions.state())
        val callbackA = async { runCatching { coordinator.handleCallback(uri(a.requestId)) } }
        withTimeout(5_000) { gate.arrived.await() }

        coordinator.cancelTimelineAuthorization(a.requestId)
        val b = coordinator.startTimelineDraftAuthorization("草稿 B")
        assertEquals(b.requestId, sessions.state(), "the new draft owns the pending state")

        gate.barrier.complete(Unit)
        val resultA = withTimeout(5_000) { callbackA.await() }.getOrNull()
        assertFalse(resultA?.applied ?: false, "a late answer of the cancelled draft is never applied")
        assertTrue(sources.getAll().isEmpty(), "nothing is created for the cancelled draft")
        assertEquals(b.requestId, sessions.state(), "the other draft's pending state is untouched")

        val resultB = coordinator.handleCallback(uri(b.requestId))
        assertTrue(resultB.applied)
        assertEquals("草稿 B", sources.getAll().single().name)
    }

    @Test
    fun twoLateAnswersOfTheSameRequestApplyExactlyOnce() = fixture { coordinator, sessions, sources, gate ->
        val a = coordinator.startTimelineDraftAuthorization("草稿 A")
        val first = async { runCatching { coordinator.handleCallback(uri(a.requestId)) } }
        withTimeout(5_000) { gate.arrived.await() }
        // The second answer starts while the first is still waiting on the same barrier.
        val second = async { runCatching { coordinator.handleCallback(uri(a.requestId)) } }
        gate.barrier.complete(Unit)

        val results = listOf(
            withTimeout(5_000) { first.await() }.getOrNull(),
            withTimeout(5_000) { second.await() }.getOrNull(),
        )
        assertEquals(1, results.count { it?.applied == true }, "only one answer may apply")
        assertEquals(1, sources.getAll().size, "exactly one timeline row is created")
    }

    private fun uri(state: String) = "dailysatori://oauth/x?code=fake-code&state=" + state
}
