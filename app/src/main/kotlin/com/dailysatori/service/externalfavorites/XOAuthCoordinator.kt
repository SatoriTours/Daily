package com.dailysatori.service.externalfavorites

import android.content.Context
import android.net.Uri
import com.dailysatori.data.repository.ExternalFavoriteSourceRepository
import com.dailysatori.shared.db.External_favorite_source
import io.ktor.client.HttpClient
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.forms.submitForm
import io.ktor.client.request.get
import io.ktor.client.request.parameter
import io.ktor.client.statement.bodyAsText
import io.ktor.http.parameters
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import net.openid.appauth.AuthorizationRequest
import net.openid.appauth.AuthorizationServiceConfiguration
import net.openid.appauth.ResponseTypeValues
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64

data class XOAuthProviderConfig(
    val clientId: String,
    val redirectUri: String,
    val authorizationUrl: String = "https://twitter.com/i/oauth2/authorize",
    val tokenUrl: String = "https://api.x.com/2/oauth2/token",
    val currentUserUrl: String = "https://api.x.com/2/users/me",
)

data class XOAuthCallback(val code: String, val state: String)

data class XOAuthPendingSession(
    val state: String,
    val codeVerifier: String,
    val clientId: String = "",
    val sourceId: Long? = null,
    /** The access intent chosen at the entry; the callback must apply exactly this. */
    val intent: String = ExternalAuthIntent.create.name,
    /** The requested transport for create/switch intents; null for a plain re-authorization. */
    val transport: String? = null,
    /** True only when the user explicitly confirmed that a local RSS row is the same account. */
    val claimLocalAccount: Boolean = false,
    /** Name typed before saving a new source; only a create intent uses it. */
    val displayName: String? = null,
    /** Which feature started this authorization: the bookmark row or one timeline subscription. */
    val purpose: String = XOAuthPURPOSE_FAVORITES,
    /** Timeline only: the row and its configuration generation the callback must still match. */
    val timelineSourceId: Long? = null,
    val timelineGeneration: Long? = null,
)

/** A started authorization: the browser URL plus the request id this app must match on completion. */
data class XOAuthStart(val url: String, val requestId: String)

/** Completion of one authorization, so a page can react to its own callback instead of row counts. */
data class XOAuthCallbackResult(
    val sourceId: Long,
    val requestId: String,
    val intent: ExternalAuthIntent,
    val transportChanged: Boolean,
    val created: Boolean,
    /** "favorites" or "timeline"; the caller must route by this, never by the numeric id alone. */
    val purpose: String = XOAuthPURPOSE_FAVORITES,
    /** Timeline only: true when the verified credential really was stored for that row. */
    val applied: Boolean = true,
)

interface XOAuthSessionStore {
    fun save(session: XOAuthPendingSession)
    fun load(): XOAuthPendingSession?
    fun clear()
}

class SharedPreferencesXOAuthSessionStore(context: Context) : XOAuthSessionStore {
    private val prefs = context.getSharedPreferences("x_oauth_session", Context.MODE_PRIVATE)

    override fun save(session: XOAuthPendingSession) {
        prefs.edit()
            .putString(KEY_STATE, session.state)
            .putString(KEY_CODE_VERIFIER, session.codeVerifier)
            .putString(KEY_CLIENT_ID, session.clientId)
            .putLong(KEY_SOURCE_ID, session.sourceId ?: NO_SOURCE_ID)
            .putString(KEY_INTENT, session.intent)
            .putString(KEY_TRANSPORT, session.transport)
            .putBoolean(KEY_CLAIM, session.claimLocalAccount)
            .putString(KEY_NAME, session.displayName)
            .putString(KEY_PURPOSE, session.purpose)
            .putLong(KEY_TIMELINE_ID, session.timelineSourceId ?: NO_SOURCE_ID)
            .putLong(KEY_TIMELINE_GEN, session.timelineGeneration ?: NO_SOURCE_ID)
            .apply()
    }

    override fun load(): XOAuthPendingSession? {
        val state = prefs.getString(KEY_STATE, null)?.takeIf { it.isNotBlank() } ?: return null
        val verifier = prefs.getString(KEY_CODE_VERIFIER, null)?.takeIf { it.isNotBlank() } ?: return null
        val clientId = prefs.getString(KEY_CLIENT_ID, null).orEmpty()
        val sourceId = prefs.getLong(KEY_SOURCE_ID, NO_SOURCE_ID).takeIf { it != NO_SOURCE_ID }
        val intent = prefs.getString(KEY_INTENT, null)
            ?.let { runCatching { ExternalAuthIntent.valueOf(it) }.getOrNull() }
            ?: ExternalAuthIntent.create
        val transport = prefs.getString(KEY_TRANSPORT, null)?.takeIf { it.isNotBlank() }
        val claim = prefs.getBoolean(KEY_CLAIM, false)
        val displayName = prefs.getString(KEY_NAME, null)?.takeIf { it.isNotBlank() }
        val purpose = prefs.getString(KEY_PURPOSE, null) ?: XOAuthPURPOSE_FAVORITES
        val timelineId = prefs.getLong(KEY_TIMELINE_ID, NO_SOURCE_ID).takeIf { it != NO_SOURCE_ID }
        val timelineGeneration = prefs.getLong(KEY_TIMELINE_GEN, NO_SOURCE_ID).takeIf { it != NO_SOURCE_ID }
        return XOAuthPendingSession(
            state, verifier, clientId, sourceId, intent.name, transport, claim, displayName,
            purpose = purpose, timelineSourceId = timelineId, timelineGeneration = timelineGeneration,
        )
    }

    override fun clear() {
        prefs.edit().clear().apply()
    }

    private companion object {
        const val KEY_STATE = "state"
        const val KEY_CODE_VERIFIER = "code_verifier"
        const val KEY_CLIENT_ID = "client_id"
        const val KEY_SOURCE_ID = "source_id"
        const val KEY_INTENT = "intent"
        const val KEY_TRANSPORT = "transport"
        const val KEY_NAME = "display_name"
        const val KEY_PURPOSE = "purpose"
        const val KEY_TIMELINE_ID = "timeline_source_id"
        const val KEY_TIMELINE_GEN = "timeline_generation"
        const val KEY_CLAIM = "claim_local_account"
        const val NO_SOURCE_ID = -1L
    }
}

class XOAuthCoordinator(
    clientId: String,
    redirectUri: String,
    private val httpClient: HttpClient? = null,
    private val sourceRepo: ExternalFavoriteSourceRepository? = null,
    private val sessionStore: XOAuthSessionStore? = null,
    private val config: XOAuthProviderConfig = XOAuthProviderConfig(clientId, redirectUri),
    private val clientIdProvider: () -> String = { clientId },
    /** Single write boundary for verified authorizations; defaults to the repository-backed service. */
    private val authService: ExternalAccountAuthService? = null,
    /** Timeline authorizations write only the timeline credential, never a bookmark row. */
    private val timelineAuthorization: com.dailysatori.service.remotenews.XTimelineAuthorizationService? = null,
) {
    /** One local owner for the pending authorization: identity, commit and consumption share it. */
    private val pendingLock = Any()

    /**
     * Starts an authorization for one explicit intent. The intent, the requested transport and the
     * same-account confirmation travel with the pending state, so the callback writes exactly what the
     * user asked for and nothing else.
     */
    fun startAuthorization(
        sourceId: Long?,
        intent: ExternalAuthIntent,
        transport: com.dailysatori.service.contentsource.ContentTransportMode? = null,
        claimLocalAccount: Boolean = false,
        displayName: String? = null,
        purpose: String = XOAuthPURPOSE_FAVORITES,
        timelineGeneration: Long? = null,
        scopes: List<String> = X_OAUTH_SCOPES,
    ): XOAuthStart {
        val resolvedClientId = currentClientId()
        val sessionIntent = if (sourceId == null) ExternalAuthIntent.create else intent
        return runCatching {
            val request = appAuthAuthorizationRequest(resolvedClientId, scopes)
            val state = request.state.orEmpty()
            replacePending(
                XOAuthPendingSession(
                    state = state,
                    codeVerifier = request.codeVerifier.orEmpty(),
                    clientId = resolvedClientId,
                    sourceId = sourceId,
                    intent = sessionIntent.name,
                    transport = transport?.name,
                    claimLocalAccount = claimLocalAccount,
                    displayName = displayName?.trim()?.takeIf { it.isNotBlank() },
                    purpose = purpose,
                    timelineSourceId = if (purpose == XOAuthPURPOSE_TIMELINE) sourceId else null,
                    timelineGeneration = timelineGeneration,
                ),
            )
            XOAuthStart(request.toUri().toString(), state)
        }.getOrElse {
            val verifier = xOAuthCodeVerifier()
            val state = xOAuthState()
            replacePending(
                XOAuthPendingSession(
                    state = state,
                    codeVerifier = verifier,
                    clientId = resolvedClientId,
                    sourceId = sourceId,
                    intent = sessionIntent.name,
                    transport = transport?.name,
                    claimLocalAccount = claimLocalAccount,
                    displayName = displayName?.trim()?.takeIf { it.isNotBlank() },
                    purpose = purpose,
                    timelineSourceId = if (purpose == XOAuthPURPOSE_TIMELINE) sourceId else null,
                    timelineGeneration = timelineGeneration,
                ),
            )
            XOAuthStart(
                authorizationUrl(
                    state = state,
                    codeChallenge = xOAuthCodeChallenge(verifier),
                    clientId = resolvedClientId,
                    scopes = scopes,
                ),
                state,
            )
        }
    }

    fun beginAuthorization(sourceId: Long? = null): String {
        val intent = if (sourceId == null) ExternalAuthIntent.create else ExternalAuthIntent.reauthorize
        return startAuthorization(sourceId, intent).url
    }

    /** Starts a timeline authorization with the minimal scopes (no bookmark access). */
    fun startTimelineAuthorization(sourceId: Long, generation: Long): XOAuthStart =
        startAuthorization(
            sourceId = sourceId,
            intent = ExternalAuthIntent.reauthorize,
            transport = com.dailysatori.service.contentsource.ContentTransportMode.API,
            purpose = XOAuthPURPOSE_TIMELINE,
            timelineGeneration = generation,
            scopes = X_TIMELINE_OAUTH_SCOPES,
        )

    /** Cancels one timeline authorization that has not been consumed by its callback yet. */
    fun cancelTimelineAuthorization(requestId: String) {
        clearPendingIfMatches(requestId, XOAuthPURPOSE_TIMELINE)
    }

    private fun replacePending(session: XOAuthPendingSession) = synchronized(pendingLock) {
        sessionStore?.save(session)
    }

    /** Only the request that still owns the pending state may clear it; a replacement is untouched. */
    private fun clearPendingIfMatches(state: String, purpose: String) = synchronized(pendingLock) {
        val current = sessionStore?.load()
        if (current != null && current.state == state && current.purpose == purpose) sessionStore.clear()
    }

    /**
     * The verified answer is applied and its pending state consumed under one local monitor. The network
     * and the browser never run inside it, and a callback that lost its pending entry writes nothing.
     */
    private fun <T> consumeTimelinePending(pending: XOAuthPendingSession, action: () -> T): Pair<Boolean, T?> =
        synchronized(pendingLock) {
            val current = sessionStore?.load()
            if (current == null || current.state != pending.state || current.purpose != pending.purpose) {
                false to null
            } else {
                val result = action()
                sessionStore?.clear()
                true to result
            }
        }

    /** Starts a timeline authorization for a draft that has no stored row yet. */
    fun startTimelineDraftAuthorization(name: String): XOAuthStart =
        startAuthorization(
            sourceId = null,
            intent = ExternalAuthIntent.create,
            transport = com.dailysatori.service.contentsource.ContentTransportMode.API,
            displayName = name,
            purpose = XOAuthPURPOSE_TIMELINE,
            timelineGeneration = null,
            scopes = X_TIMELINE_OAUTH_SCOPES,
        )

    fun authorizationUrl(
        state: String,
        codeChallenge: String,
        clientId: String = currentClientId(),
        scopes: List<String> = X_OAUTH_SCOPES,
    ): String {
        require(clientId.isNotBlank()) { "X OAuth client id is not configured" }
        val params = linkedMapOf(
            "response_type" to "code",
            "client_id" to clientId,
            "redirect_uri" to config.redirectUri,
            "scope" to scopes.joinToString(" "),
            "state" to state,
            "code_challenge" to codeChallenge,
            "code_challenge_method" to "S256",
        )
        return config.authorizationUrl + "?" + params.entries.joinToString("&") { (key, value) ->
            "${key.urlEncoded()}=${value.urlEncoded()}"
        }
    }

    suspend fun handleCallbackUrl(callbackUrl: String): Long = handleCallback(callbackUrl).sourceId

    suspend fun handleCallback(callbackUrl: String): XOAuthCallbackResult {
        val pending = sessionStore?.load() ?: error("X OAuth session was not started")
        try {
            val callback = parseXOAuthCallback(callbackUrl, pending.state)
            val clientId = pending.clientId.ifBlank { currentClientId() }
            val token = exchangeCodeForToken(callback.code, pending.codeVerifier, clientId)
            val user = fetchCurrentUser(token.accessToken)
            val accountName = user.username.ifBlank { user.name }.let { if (it.startsWith("@")) it else "@" + it }
            if (pending.purpose == XOAuthPURPOSE_TIMELINE) {
                // Identity check, the synchronous store write and consuming the pending entry share one
                // local monitor; the network and the browser already finished above.
                val (owned, outcome) = consumeTimelinePending(pending) {
                    val service = timelineAuthorization ?: error("时间轴授权服务未配置")
                    val authJson = xOAuthAuthJson(token, clientId)
                    if (pending.timelineSourceId == null) {
                        service.create(
                            name = pending.displayName.orEmpty(),
                            accountId = user.id,
                            accountName = accountName,
                            authJson = authJson,
                        )
                    } else {
                        service.apply(
                            sourceId = pending.timelineSourceId,
                            expectedGeneration = pending.timelineGeneration ?: -1L,
                            accountId = user.id,
                            accountName = accountName,
                            authJson = authJson,
                        )
                    }
                }
                val applied = outcome as? com.dailysatori.service.remotenews.XTimelineAuthOutcome.Applied
                return XOAuthCallbackResult(
                    sourceId = applied?.sourceId ?: pending.timelineSourceId ?: 0L,
                    requestId = pending.state,
                    intent = if (pending.timelineSourceId == null) ExternalAuthIntent.create
                    else ExternalAuthIntent.reauthorize,
                    transportChanged = owned && applied != null,
                    created = owned && pending.timelineSourceId == null && applied != null,
                    purpose = XOAuthPURPOSE_TIMELINE,
                    applied = owned && applied != null,
                )
            }
            val repo = sourceRepo ?: error("X OAuth source repository is not configured")
            val intent = runCatching { ExternalAuthIntent.valueOf(pending.intent) }
                .getOrDefault(if (pending.sourceId == null) ExternalAuthIntent.create else ExternalAuthIntent.reauthorize)
            val transport = pending.transport?.let { name ->
                runCatching { com.dailysatori.service.contentsource.ContentTransportMode.valueOf(name) }.getOrNull()
            }
            val service = authService ?: ExternalAccountAuthService(repo)
            val outcome = service.apply(
                intent = intent,
                provider = ExternalFavoriteProvider.X.id,
                sourceId = pending.sourceId,
                verifiedAccountId = user.id,
                verifiedAccountName = user.username.ifBlank { user.name }.let { if (it.startsWith("@")) it else "@" + it },
                authJson = xOAuthAuthJson(token, clientId),
                transport = transport,
                claimLocalAccount = pending.claimLocalAccount,
                displayName = pending.displayName,
            )
            when (outcome) {
                is ExternalAuthOutcome.Completed -> {
                    clearPendingIfMatches(pending.state, pending.purpose)
                    return XOAuthCallbackResult(
                        sourceId = outcome.sourceId,
                        requestId = pending.state,
                        intent = intent,
                        transportChanged = outcome.transportChanged,
                        created = outcome.created,
                    )
                }
                is ExternalAuthOutcome.Rejected -> throw IllegalArgumentException(outcome.message)
            }
        } catch (error: Throwable) {
            if (xOAuthCallbackHasMatchingProviderError(callbackUrl, pending.state) ||
                xOAuthCallbackHasMatchingCode(callbackUrl, pending.state)
            ) {
                clearPendingIfMatches(pending.state, pending.purpose)
            }
            throw error
        }
    }

    suspend fun exchangeCodeForToken(
        code: String,
        codeVerifier: String,
        clientId: String = currentClientId(),
    ): XOAuthTokenPayload {
        val client = httpClient ?: error("X OAuth coordinator requires an HttpClient to exchange tokens")
        val response = client.submitForm(
            url = config.tokenUrl,
            formParameters = parameters {
                append("grant_type", "authorization_code")
                append("code", code)
                append("client_id", clientId)
                append("redirect_uri", config.redirectUri)
                append("code_verifier", codeVerifier)
            },
        )
        val body = response.bodyAsText()
        if (response.status.value !in 200..299) {
            error("X OAuth token exchange failed with HTTP ${response.status.value}")
        }
        return parseXOAuthTokenPayload(body)
    }

    suspend fun fetchCurrentUser(accessToken: String): XOAuthUser {
        val client = httpClient ?: error("X OAuth coordinator requires an HttpClient to fetch the current user")
        val response = client.get(config.currentUserUrl) {
            bearerAuth(accessToken)
            parameter("user.fields", "username,name")
        }
        val body = response.bodyAsText()
        if (response.status.value !in 200..299) {
            error("X OAuth current user request failed with HTTP ${response.status.value}")
        }
        return parseXOAuthUser(body)
    }

    private fun currentClientId(): String =
        clientIdProvider().ifBlank { config.clientId }.trim()

    private fun appAuthAuthorizationRequest(
        clientId: String,
        scopes: List<String> = X_OAUTH_SCOPES,
    ): AuthorizationRequest {
        require(clientId.isNotBlank()) { "X OAuth client id is not configured" }
        val serviceConfig = AuthorizationServiceConfiguration(
            Uri.parse(config.authorizationUrl),
            Uri.parse(config.tokenUrl),
        )
        return AuthorizationRequest.Builder(
            serviceConfig,
            clientId,
            ResponseTypeValues.CODE,
            Uri.parse(config.redirectUri),
        )
            .setScope(scopes.joinToString(" "))
            .build()
    }
}

internal fun requireXEditedSource(
    sourceId: Long?,
    source: External_favorite_source?,
    authorizedAccountId: String,
): External_favorite_source? {
    if (sourceId == null) return null
    require(source != null) { "正在编辑的 X 来源不存在" }
    require(source.provider == ExternalFavoriteProvider.X.id) { "正在编辑的来源不是 X" }
    require(source.account_id == authorizedAccountId) { "该授权账号与当前 X 来源不一致" }
    return source
}

data class XOAuthTokenPayload(
    val accessToken: String,
    val refreshToken: String,
    val expiresInSeconds: Long?,
    val scope: String,
    val tokenType: String,
)

data class XOAuthUser(val id: String, val username: String, val name: String)

fun parseXOAuthCallback(callbackUrl: String, expectedState: String): XOAuthCallback {
    val params = xOAuthCallbackParams(callbackUrl)
    val code = params["code"].orEmpty()
    val state = params["state"].orEmpty()
    require(state == expectedState) { "X OAuth callback state mismatch" }
    val error = params["error"].orEmpty()
    require(error.isBlank()) { "X OAuth callback returned error: $error" }
    require(code.isNotBlank()) { "X OAuth callback missing code" }
    return XOAuthCallback(code = code, state = state)
}

fun xOAuthCodeVerifier(seed: String? = null): String =
    if (seed == null) {
        val bytes = ByteArray(32)
        SecureRandom().nextBytes(bytes)
        bytes.base64Url()
    } else {
        MessageDigest.getInstance("SHA-256").digest(seed.toByteArray()).base64Url()
    }.padEnd(43, 'A')

fun xOAuthCodeChallenge(verifier: String): String =
    MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray()).base64Url()

private fun xOAuthState(): String {
    val bytes = ByteArray(24)
    SecureRandom().nextBytes(bytes)
    return bytes.base64Url()
}

internal fun parseXOAuthTokenPayload(body: String): XOAuthTokenPayload {
    val root = xOAuthJson.parseToJsonElement(body).jsonObject
    return XOAuthTokenPayload(
        accessToken = root.string("access_token"),
        refreshToken = root["refresh_token"]?.jsonPrimitive?.contentOrNull.orEmpty(),
        expiresInSeconds = root["expires_in"]?.jsonPrimitive?.contentOrNull?.toLongOrNull(),
        scope = root["scope"]?.jsonPrimitive?.contentOrNull.orEmpty(),
        tokenType = root["token_type"]?.jsonPrimitive?.contentOrNull.orEmpty(),
    )
}

private fun parseXOAuthUser(body: String): XOAuthUser {
    val data = xOAuthJson.parseToJsonElement(body).jsonObject["data"]?.jsonObject ?: error("X user response missing data")
    return XOAuthUser(
        id = data.string("id"),
        username = data["username"]?.jsonPrimitive?.contentOrNull.orEmpty(),
        name = data["name"]?.jsonPrimitive?.contentOrNull.orEmpty(),
    )
}

private fun xOAuthCallbackHasMatchingProviderError(callbackUrl: String, expectedState: String): Boolean {
    val params = xOAuthCallbackParams(callbackUrl)
    return params["state"] == expectedState && params["error"].orEmpty().isNotBlank()
}

private fun xOAuthCallbackHasMatchingCode(callbackUrl: String, expectedState: String): Boolean {
    val params = xOAuthCallbackParams(callbackUrl)
    return params["state"] == expectedState && params["code"].orEmpty().isNotBlank()
}

private fun xOAuthCallbackParams(callbackUrl: String): Map<String, String> =
    URI(callbackUrl).rawQuery.orEmpty().split("&")
        .filter { it.isNotBlank() }
        .mapNotNull { part ->
            val pieces = part.split("=", limit = 2)
            val key = pieces.getOrNull(0)?.urlDecoded() ?: return@mapNotNull null
            val value = pieces.getOrNull(1)?.urlDecoded().orEmpty()
            key to value
        }
        .toMap()

private fun xOAuthAuthJson(token: XOAuthTokenPayload, clientId: String): String {
    val issuedAt = System.currentTimeMillis()
    val expiresAt = token.expiresInSeconds?.let { issuedAt + it * 1_000L }
    return xOAuthJson.encodeToString(
    buildJsonObject {
        put("client_id", clientId)
        put("access_token", token.accessToken)
        if (token.refreshToken.isNotBlank()) put("refresh_token", token.refreshToken)
        token.expiresInSeconds?.let { put("expires_in", it) }
        expiresAt?.let { put("expires_at", it) }
        put("issued_at", issuedAt)
        if (token.scope.isNotBlank()) put("scope", token.scope)
        if (token.tokenType.isNotBlank()) put("token_type", token.tokenType)
    },
    )
}

private fun kotlinx.serialization.json.JsonObject.string(key: String): String =
    this[key]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() } ?: error("X OAuth response missing $key")

private fun ByteArray.base64Url(): String =
    Base64.getUrlEncoder().withoutPadding().encodeToString(this)

private fun String.urlEncoded(): String =
    URLEncoder.encode(this, Charsets.UTF_8.name()).replace("+", "%20")

private fun String.urlDecoded(): String =
    URLDecoder.decode(this, Charsets.UTF_8.name())

private val xOAuthJson = Json { ignoreUnknownKeys = true; isLenient = true }

private val X_OAUTH_SCOPES = listOf("users.read", "tweet.read", "bookmark.read", "offline.access")

/** The timeline needs the following feed and a refresh token; it never asks for bookmark access. */
internal val X_TIMELINE_OAUTH_SCOPES = listOf("users.read", "tweet.read", "offline.access")
internal const val XOAuthPURPOSE_FAVORITES = "favorites"
internal const val XOAuthPURPOSE_TIMELINE = "timeline"
