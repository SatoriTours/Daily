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
class V64PendingFailureProbe {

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
                        status = io.ktor.http.HttpStatusCode.ServiceUnavailable,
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
    fun aFailedOldCallbackCannotClearTheNewDraft() = fixture { coordinator, sessions, sources, gate ->
        val a = coordinator.startTimelineDraftAuthorization("A")
        val callback = async { runCatching { coordinator.handleCallback(uri(a.requestId)) } }
        withTimeout(5_000) { gate.arrived.await() }
        coordinator.cancelTimelineAuthorization(a.requestId)
        val b = coordinator.startTimelineDraftAuthorization("B")
        gate.barrier.complete(Unit)
        assertTrue(withTimeout(5_000) { callback.await() }.isFailure)
        assertTrue(sources.getAll().isEmpty())
        assertEquals(b.requestId, sessions.state(), "the old HTTP failure must not clear the live pending state")
    }
    private fun uri(state: String) = "dailysatori://oauth/x?code=fake-code&state=" + state
}
