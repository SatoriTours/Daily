package com.dailysatori.service.externalfavorites

import com.dailysatori.shared.db.External_favorite_source
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.HttpRedirect
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Public starred repositories are read from GitHub's own endpoint with no credential. The tests use a
 * mock engine only: no user account, token or private data is involved.
 */
class GitHubPublicStarsTest {

    private fun source(configJson: String) = External_favorite_source(
        id = 1, provider = ExternalFavoriteProvider.GITHUB.id, display_name = "GitHub Stars",
        account_id = "4242", account_name = "acme", enabled = 1, sync_interval_minutes = 720,
        last_sync_started_at = null, last_sync_completed_at = null, last_success_at = null,
        last_sync_window_started_at = null, last_items_seen_count = 0, last_pages_seen_count = 0,
        last_error = "", last_error_code = "", last_error_message = "", status = "idle",
        last_sync_mode = "", rate_limit_reset_at = null, auth_json = "", config_json = configJson,
        capabilities_json = "{}", removed_at = 0, created_at = 0, updated_at = 0,
    )

    @Test
    fun publicStarsAreReadWithoutAnyAuthorizationHeader() = runBlocking {
        val requests = mutableListOf<Pair<String, String?>>()
        val client = HttpClient(MockEngine) {
            engine {
                addHandler { request ->
                    requests += request.url.encodedPath to request.headers[HttpHeaders.Authorization]
                    respond(STARS, headers = headersOf(HttpHeaders.ContentType to listOf("application/json")))
                }
            }
        }

        val page = GitHubStarsConnector(client).fetchPage(
            source = source(githubPublicConfigJson("", "acme")),
            cursor = null,
            pageSize = 10,
        )

        assertEquals(listOf("/users/acme/starred"), requests.map { it.first })
        assertEquals(listOf(null), requests.map { it.second }, "a public read never sends a token")
        assertEquals(listOf("acme/rocket"), page.items.map { it.title })
        assertEquals(null, page.nextCursor)
    }

    @Test
    fun aPublicAccountIsResolvedWithoutACredential() = runBlocking {
        val client = HttpClient(MockEngine) {
            engine {
                addHandler { request ->
                    assertEquals("/users/acme", request.url.encodedPath)
                    assertEquals(null, request.headers[HttpHeaders.Authorization])
                    respond("""{"id":4242,"login":"Acme","name":"Acme Inc"}""",
                        headers = headersOf(HttpHeaders.ContentType to listOf("application/json")))
                }
            }
        }

        assertEquals(GitHubAccount("4242", "Acme", "Acme Inc"),
            GitHubStarsConnector(client).resolvePublicAccount("@acme"))
    }

    @Test
    fun publicTransportIsRecognisedFromTheStoredConfigurationOnly() {
        val public = source(githubPublicConfigJson("", "acme"))
        assertTrue(public.usesGitHubPublicTransport())
        assertFalse(public.usesGitHubRssTransport())
        assertEquals("acme", githubPublicLogin(public.config_json))
        assertFalse(source("{}").usesGitHubPublicTransport(), "a token source is not public")
    }

    private companion object {
        const val STARS = """[
          {"starred_at":"2026-01-02T03:04:05Z","repo":{"id":1,"full_name":"acme/rocket",
           "html_url":"https://github.com/acme/rocket","description":"A tiny tool","owner":{"login":"acme"},
           "language":"Kotlin","topics":["cli"],"stargazers_count":12}}
        ]"""
    }
}
