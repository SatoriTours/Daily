package com.dailysatori.service.remotenews

import com.dailysatori.config.SettingKeys
import com.dailysatori.data.repository.SettingRepository
import io.ktor.client.HttpClient
import io.ktor.client.plugins.expectSuccess
import io.ktor.client.plugins.timeout
import io.ktor.client.request.forms.submitForm
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.Parameters
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * Refreshes one timeline's own user token with the client id stored on that row (falling back to the
 * configured X OAuth app only when the row has none). A revoked grant asks for a new authorization; any
 * temporary condition keeps the credential and the progress. Cancellation always propagates.
 */
fun xTimelineTokenRefresher(
    http: HttpClient,
    settings: SettingRepository,
): XTimelineTokenRefresher = XTimelineTokenRefresher { refreshToken, rowClientId ->
    val clientId = rowClientId.takeIf { it.isNotBlank() }
        ?: settings.get(SettingKeys.xOAuthClientId)?.takeIf { it.isNotBlank() }.orEmpty()
    // A missing client id is a configuration problem the user can fix, never a revoked authorization.
    if (clientId.isBlank()) return@XTimelineTokenRefresher XTimelineRefreshResult.ConfigurationError
    if (refreshToken.isBlank()) return@XTimelineTokenRefresher XTimelineRefreshResult.Revoked
    try {
        val response = http.submitForm(
            url = "https://api.x.com/2/oauth2/token",
            formParameters = Parameters.build {
                append("grant_type", "refresh_token")
                append("refresh_token", refreshToken)
                append("client_id", clientId)
            },
        ) {
            expectSuccess = false
            timeout { requestTimeoutMillis = 15_000; connectTimeoutMillis = 10_000 }
            header(HttpHeaders.ContentType, "application/x-www-form-urlencoded")
        }
        val body = response.bodyAsText()
        when {
            response.status.value in 200..299 -> {
                val root = Json { ignoreUnknownKeys = true }.parseToJsonElement(body).jsonObject
                val access = root["access_token"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
                    ?: return@XTimelineTokenRefresher XTimelineRefreshResult.Transient
                XTimelineRefreshResult.Success(
                    XTimelineTokens(access, root["refresh_token"]?.jsonPrimitive?.contentOrNull ?: refreshToken),
                )
            }
            body.contains("invalid_grant", ignoreCase = true) -> XTimelineRefreshResult.Revoked
            body.contains("invalid_client", ignoreCase = true) -> XTimelineRefreshResult.ConfigurationError
            response.status.value in setOf(400, 401, 403) ->
                // No revocation is claimed without an explicit invalid_grant answer.
                XTimelineRefreshResult.ConfigurationError
            // Rate limit, server errors and every other transient answer keep the credential for a retry.
            else -> XTimelineRefreshResult.Transient
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        XTimelineRefreshResult.Transient
    }
}
