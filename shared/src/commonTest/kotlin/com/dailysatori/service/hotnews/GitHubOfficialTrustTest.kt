package com.dailysatori.service.hotnews

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.HttpRedirect
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.http.HttpHeaders
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertEquals

/**
 * The official trending entry is trusted only on its own https origin. The mock engine redirects to a
 * different host, which the reader must refuse instead of parsing whatever came back.
 */
class GitHubOfficialTrustTest {

    private val page = """
        <article class="Box-row"><h2><a href="/acme/rocket">rocket</a></h2>
        <span class="d-inline-block float-sm-right">7 stars today</span></article>
    """.trimIndent()

    @Test
    fun aRedirectToAnotherHostIsRefused() = runBlocking {
        var requests = 0
        val client = HttpClient(MockEngine) {
            followRedirects = false
            install(HttpRedirect) { checkHttpMethod = false }
            engine {
                addHandler { request ->
                    requests += 1
                    when (request.url.host) {
                        "github.com" -> respond("", HttpStatusCode.Found,
                            headersOf(HttpHeaders.Location to listOf("https://mirror.example/trending")))
                        else -> respond(page, headers = headersOf(HttpHeaders.ContentType to listOf("text/html")))
                    }
                }
            }
        }

        assertFailsWith<IllegalArgumentException> { HotNewsClient(client).fetchOfficial(HotNewsPlatform.GITHUB) }
        assertEquals(2, requests, "the redirect was followed and the final origin was rejected")
    }

    @Test
    fun theSameOriginIsStillAccepted() = runBlocking {
        val client = HttpClient(MockEngine) {
            engine { addHandler { respond(page, headers = headersOf(HttpHeaders.ContentType to listOf("text/html"))) } }
        }

        assertEquals(listOf("acme/rocket"), HotNewsClient(client).fetchOfficial(HotNewsPlatform.GITHUB).map { it.id })
    }
}
