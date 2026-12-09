package com.dailysatori.service.remotenews

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import com.dailysatori.data.repository.SettingRepository
import com.dailysatori.shared.db.DailySatoriDatabase
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.http.HttpHeaders
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

/**
 * The token endpoint answer decides the user's next step: a revoked grant asks for a new authorization,
 * a client-id problem is a configuration fix, and a temporary failure keeps everything for a retry.
 */
class XTimelineRefreshClassificationTest {

    private fun refresher(status: HttpStatusCode, body: String): XTimelineTokenRefresher {
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        DailySatoriDatabase.Schema.create(driver)
        val settings = SettingRepository(DailySatoriDatabase(driver))
        val http = HttpClient(MockEngine {
            respond(body, status, headersOf(HttpHeaders.ContentType, "application/json"))
        })
        return xTimelineTokenRefresher(http, settings)
    }

    @Test
    fun anInvalidClientIsAConfigurationProblemNotARevocation(): Unit = runBlocking {
        val result = refresher(HttpStatusCode.BadRequest, """{"error":"invalid_client"}""")
            .refresh("r1", "row-client")
        assertIs<XTimelineRefreshResult.ConfigurationError>(result)
    }

    @Test
    fun onlyAnInvalidGrantAsksForANewAuthorization(): Unit = runBlocking {
        val result = refresher(HttpStatusCode.BadRequest, """{"error":"invalid_grant"}""")
            .refresh("r1", "row-client")
        assertIs<XTimelineRefreshResult.Revoked>(result)
    }

    @Test
    fun aServerErrorIsTemporaryAndKeepsTheCredential(): Unit = runBlocking {
        val result = refresher(HttpStatusCode.ServiceUnavailable, "{}").refresh("r1", "row-client")
        assertIs<XTimelineRefreshResult.Transient>(result)
    }

    @Test
    fun aSuccessfulAnswerReturnsTheNewTokens(): Unit = runBlocking {
        val result = refresher(
            HttpStatusCode.OK,
            """{"access_token":"new","refresh_token":"r2"}""",
        ).refresh("r1", "row-client")
        assertEquals(XTimelineRefreshResult.Success(XTimelineTokens("new", "r2")), result)
    }

    @Test
    fun aMissingClientIdIsConfigurationRatherThanARevocation(): Unit = runBlocking {
        val result = refresher(HttpStatusCode.OK, "{}").refresh("r1", clientId = "")
        assertIs<XTimelineRefreshResult.ConfigurationError>(result)
    }
}
