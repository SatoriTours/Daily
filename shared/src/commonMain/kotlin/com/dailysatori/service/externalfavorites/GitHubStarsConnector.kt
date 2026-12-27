package com.dailysatori.service.externalfavorites

import com.dailysatori.shared.db.External_favorite_source
import io.ktor.client.HttpClient
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.parameter
import io.ktor.client.request.prepareGet
import io.ktor.client.statement.bodyAsChannel
import io.ktor.client.statement.bodyAsText
import io.ktor.utils.io.readBuffer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.datetime.Clock
import kotlinx.datetime.Instant
import kotlinx.io.readByteArray
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import com.dailysatori.service.diagnostics.DiagnosticLog

data class GitHubAccount(val id: String, val login: String, val name: String)
data class GitHubReplacementAuth(val authJson: String, val accountName: String)

class GitHubStarsConnector(
    private val client: HttpClient? = null,
    private val apiBaseUrl: String = "https://api.github.com",
    /** Set when the source is configured to pull its stars from a private RSS/Atom subscription. */
    private val rssReader: GitHubStarsRssReader? = null,
) : FavoriteConnector {
    override val provider: String = ExternalFavoriteProvider.GITHUB.id
    override val capabilities = FavoriteConnectorCapabilities(
        maxPageSize = 100,
        defaultBackoffMinutes = 15,
        maxPagesPerRun = 50,
        maxItemsPerRun = 5_000,
        supportsFolders = false,
        supportsFavoritedAt = true,
        supportsWriteBack = false,
        supportsRefreshToken = false,
    )

    /**
     * Resolves a public GitHub account without a credential. Only public profile fields are read, so a
     * mistyped or private-only identity is refused instead of creating a source that can never sync.
     */
    suspend fun resolvePublicAccount(login: String): GitHubAccount {
        val clean = login.trim().removePrefix("@")
        require(clean.isNotBlank()) { "请填写 GitHub 用户名" }
        val response = httpClient().get("$apiBaseUrl/users/$clean") { githubHeaders(null) }
        val body = response.bodyAsText()
        validateResponse(response.status.value, body, response.headers[GITHUB_RATE_LIMIT_RESET])
        val root = json.parseToJsonElement(body).jsonObject
        return GitHubAccount(
            id = root.string("id") ?: error("GitHub 用户响应缺少 id"),
            login = root.string("login") ?: error("GitHub 用户响应缺少 login"),
            name = root.string("name").orEmpty(),
        )
    }

    suspend fun resolveAccount(accessToken: String): GitHubAccount {
        val token = accessToken.trim().takeIf(String::isNotBlank)
            ?: throw IllegalArgumentException("GitHub Token 不能为空")
        val response = httpClient().get("$apiBaseUrl/user") { githubHeaders(token) }
        val body = response.bodyAsText()
        validateResponse(response.status.value, body, response.headers[GITHUB_RATE_LIMIT_RESET])
        val root = json.parseToJsonElement(body).jsonObject
        return GitHubAccount(
            id = root.string("id") ?: error("GitHub 用户响应缺少 id"),
            login = root.string("login") ?: error("GitHub 用户响应缺少 login"),
            name = root.string("name").orEmpty(),
        )
    }

    suspend fun validatedReplacementAuth(
        source: External_favorite_source,
        accessToken: String,
    ): GitHubReplacementAuth {
        val token = accessToken.trim()
        require(!token.looksLikeInternalTaskValue()) { "Token 格式无效，请重新填写 GitHub Token" }
        val account = resolveAccount(token)
        require(account.id == source.account_id) { "该 Token 不属于当前账号 ${source.account_name}" }
        return GitHubReplacementAuth(githubAuthJson(token), account.login)
    }

    override suspend fun fetchPage(
        source: External_favorite_source,
        cursor: String?,
        pageSize: Int,
        httpLogger: FavoriteSyncHttpLogger,
        taskId: Long?,
        shouldFetchDetail: FavoriteFetchDetailPolicy,
        sinceExternalId: String?,
    ): FavoriteFetchPage {
        if (source.usesGitHubRssTransport()) return fetchRssPage(source)
        // A public source reads another account's public stars through the same official endpoint
        // shape, without any credential. No token is required, and no private data is requested.
        val publicLogin = if (source.usesGitHubPublicTransport()) {
            githubPublicLogin(source.config_json) ?: error("GitHub 公开收藏缺少账号名")
        } else {
            null
        }
        val token = if (publicLogin != null) {
            ""
        } else {
            githubAccessToken(source.auth_json) ?: throw FavoriteAuthException(401, "GitHub Token 缺失，请重新连接")
        }
        val page = cursor?.toIntOrNull()?.coerceAtLeast(1) ?: 1
        val size = pageSize.coerceIn(1, capabilities.maxPageSize)
        val url = if (publicLogin != null) "$apiBaseUrl/users/$publicLogin/starred" else "$apiBaseUrl/user/starred"
        val requestId = DiagnosticLog.newId()
        httpLogger.logRequest(taskId, "github_stars", "GET", url, mapOf("page" to page.toString(), "per_page" to size.toString()),
            requestId = requestId, attempt = 1)
        val response = httpClient().get(url) {
            githubHeaders(token.takeIf { it.isNotBlank() }, GITHUB_STAR_ACCEPT)
            parameter("page", page)
            parameter("per_page", size)
            parameter("sort", "created")
            parameter("direction", "desc")
        }
        val body = response.bodyAsText()
        httpLogger.logResponse(taskId, "github_stars", response.status.value, emptyMap(), body,
            requestId = requestId, attempt = 1)
        validateResponse(response.status.value, body, response.headers[GITHUB_RATE_LIMIT_RESET])
        val items = json.parseToJsonElement(body).jsonArray
            .map { it.jsonObject }
            .map { parseStar(it) }
            .filterNotNull()
        val hasNext = response.headers["Link"]?.contains("rel=\"next\"") == true
        return FavoriteFetchPage(
            items = items,
            nextCursor = if (hasNext) (page + 1).toString() else null,
            rateLimitResetAt = response.headers[GITHUB_RATE_LIMIT_RESET]?.toResetMillis(),
        )
    }

    /**
     * Reads the configured private subscription as one bounded window. The feed names starred
     * repositories or pages, so the account identity stays on the source row and no cursor from the
     * REST API is reused.
     */
    private suspend fun fetchRssPage(source: External_favorite_source): FavoriteFetchPage {
        val subscription = gitHubStarsRssSubscription(source.auth_json)
            ?: throw FavoriteAuthException(428, "GitHub Stars 订阅地址缺失，请重新配置 RSS")
        val reader = rssReader
            ?: throw FavoriteProviderException(428, "GitHub Stars 订阅读取器未配置")
        return when (val read = reader.read(subscription, GITHUB_RSS_MAX_ENTRIES)) {
            is GitHubStarsRssReadResult.Failure -> when (read.code) {
                GitHubStarsRssErrorCode.auth_failed -> throw FavoriteAuthException(401, read.message)
                GitHubStarsRssErrorCode.rate_limited -> throw FavoriteRateLimitException(429, null, read.message)
                else -> throw FavoriteProviderException(422, read.message)
            }
            is GitHubStarsRssReadResult.Success -> {
                if (read.unverifiedEntries > 0) {
                    throw FavoriteProviderException(422, "订阅中有无法确认的条目，已停止同步")
                }
                FavoriteFetchPage(items = read.entries.map { it.toDraft() }, nextCursor = null)
            }
        }
    }

    private fun parseStar(starred: JsonObject): ExternalFavoriteItemDraft? {
        val repo = (starred["repo"] as? JsonObject) ?: starred
        val id = repo.string("id") ?: return null
        val fullName = repo.string("full_name") ?: return null
        val url = repo.string("html_url") ?: "https://github.com/$fullName"
        val description = repo.string("description").orEmpty()
        val owner = (repo["owner"] as? JsonObject)?.string("login").orEmpty()
        return draft(id, url, fullName, description, owner, starred, repo)
    }

    private fun draft(
        id: String,
        url: String,
        fullName: String,
        description: String,
        owner: String,
        starred: JsonObject,
        repo: JsonObject,
    ): ExternalFavoriteItemDraft {
        val language = repo.string("language").orEmpty()
        val topics = (repo["topics"] as? JsonArray).orEmpty().mapNotNull { it.jsonPrimitive.contentOrNull }
        val text = buildList {
            if (description.isNotBlank()) add(description)
            if (language.isNotBlank()) add("主要语言：$language")
            if (topics.isNotEmpty()) add("主题：${topics.joinToString(", ")}")
        }.joinToString("\n\n")
        val normalized = buildJsonObject {
            put("ai_processing_version", GITHUB_AI_PROCESSING_VERSION)
            put("full_name", fullName)
            put("description", description)
            if ((repo["private"] as? JsonPrimitive)?.content == "true") put("private", true)
            put("language", language)
            put("stars", repo.long("stargazers_count") ?: 0)
            putJsonArray("topics") { topics.forEach { add(JsonPrimitive(it)) } }
        }.toString()
        val starredAt = starred.string("starred_at").toEpochMillisOrNull()
        val sourceTime = repo.string("updated_at").toEpochMillisOrNull()
        return ExternalFavoriteItemDraft(
            provider = provider,
            externalId = id,
            canonicalUrl = url,
            title = fullName,
            text = text,
            authorName = owner,
            sourceCreatedAt = sourceTime,
            favoritedAt = starredAt,
            normalizedJson = normalized,
            contentHash = sha256Hex("$id\n$url\n$text\n$normalized"),
            aiInputHash = githubAiInputHash(id, fullName, text, owner),
        )
    }

    private fun httpClient(): HttpClient = client ?: error("GitHubStarsConnector requires an HttpClient")

    private val projectBackoffUntil = MutableStateFlow(0L)
    private val projectLock = Mutex()
    private val recentProjects = linkedMapOf<String, Pair<Long, GitHubProject?>>()

    internal suspend fun publicProject(url: String, force: Boolean = false): GitHubProject? {
        val name = githubProjectName(url) ?: return null
        val key = name.lowercase()
        val requestedAt = Clock.System.now().toEpochMilliseconds()
        return withTimeoutOrNull(12_000) {
            projectLock.withLock {
                val cached = recentProjects[key]
                val now = Clock.System.now().toEpochMilliseconds()
                if (cached != null && ((!force && now - cached.first < 60_000) || cached.first > requestedAt)) {
                    return@withLock cached.second
                }
                val project = withTimeoutOrNull(8_000) { fetchPublicProject(name) }
                recentProjects.remove(key)
                recentProjects[key] = Clock.System.now().toEpochMilliseconds() to project
                if (recentProjects.size > 24) recentProjects.remove(recentProjects.keys.first())
                project
            }
        }
    }

    private suspend fun fetchPublicProject(name: String): GitHubProject? {
        val entry = projectJson(name, "/readme")
        val readme = entry?.let { githubReadme(it.string("content"), it.string("encoding")) }.orEmpty()
        val description = if (readme.isBlank()) projectJson(name, "")
            ?.takeUnless { (it["private"] as? JsonPrimitive)?.content == "true" }?.string("description").orEmpty() else ""
        if (readme.isBlank() && description.isBlank()) return null
        return githubProject(name, description, readme, entry?.string("path"), entry?.string("download_url"),
            entry?.string("html_url"))
    }

    private suspend fun projectJson(name: String, suffix: String): JsonObject? {
        val now = Clock.System.now().toEpochMilliseconds()
        if (now < projectBackoffUntil.value) return null
        return try {
            httpClient().prepareGet("$apiBaseUrl/repos/$name$suffix") { githubHeaders(null) }.execute { response ->
                if (response.status.value in setOf(403, 429) || response.headers["x-ratelimit-remaining"] == "0") {
                    projectBackoffUntil.value = response.headers[GITHUB_RATE_LIMIT_RESET].toResetMillis()
                        ?.coerceAtLeast(now + 60_000) ?: (now + 15 * 60_000)
                }
                if (response.status.value != 200 || response.call.request.url.host != io.ktor.http.Url(apiBaseUrl).host) {
                    return@execute null
                }
                val bytes = response.bodyAsChannel().readBuffer(256_001L).readByteArray()
                if (bytes.size > 256_000) null else json.parseToJsonElement(bytes.decodeToString()).jsonObject
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            null
        }
    }
}

private fun String.looksLikeInternalTaskValue(): Boolean =
    equals("batch_id", ignoreCase = true) ||
        equals("task_id", ignoreCase = true) ||
        all(Char::isDigit) ||
        startsWith("reminder_ai_", ignoreCase = true) ||
        startsWith("{") || startsWith("[")

internal fun githubAiInputHash(id: String, fullName: String, text: String, owner: String): String =
    sha256Hex("$GITHUB_AI_PROCESSING_VERSION\n$id\n$fullName\n$text\n$owner")

internal fun hasCurrentGitHubAiProcessingVersion(normalizedJson: String): Boolean = runCatching {
    json.parseToJsonElement(normalizedJson).jsonObject.string("ai_processing_version") == GITHUB_AI_PROCESSING_VERSION
}.getOrDefault(false)

fun githubAuthJson(accessToken: String): String = buildJsonObject {
    put("access_token", accessToken.trim())
}.toString()

internal fun githubAccessToken(authJson: String): String? = runCatching {
    json.parseToJsonElement(authJson).jsonObject.string("access_token")?.takeIf(String::isNotBlank)
}.getOrNull()

/** An absent token is a real unauthenticated read, used only for public starred repositories. */
private fun io.ktor.client.request.HttpRequestBuilder.githubHeaders(token: String?, accept: String = GITHUB_JSON_ACCEPT) {
    if (token != null) bearerAuth(token)
    header("Accept", accept)
}

private fun validateResponse(status: Int, body: String, reset: String?) {
    if (status == 401 || status == 403 && !body.contains("rate limit", ignoreCase = true)) {
        throw FavoriteAuthException(status, "GitHub 授权失败（HTTP $status），请检查 Token 权限")
    }
    if (status == 429 || status == 403 && body.contains("rate limit", ignoreCase = true)) {
        throw FavoriteRateLimitException(status, reset.toResetMillis(), "GitHub API 已达到速率限制")
    }
    if (status !in 200..299) throw FavoriteProviderException(status, "GitHub API 请求失败（HTTP $status）")
}

private fun JsonObject.string(key: String): String? = this[key]?.jsonPrimitive?.contentOrNull
private fun JsonObject.long(key: String): Long? = string(key)?.toLongOrNull()
private fun String?.toEpochMillisOrNull(): Long? = this?.let { runCatching { Instant.parse(it).toEpochMilliseconds() }.getOrNull() }
private fun String?.toResetMillis(): Long? = this?.toLongOrNull()?.times(1_000L)

private val json = Json { ignoreUnknownKeys = true; isLenient = true; explicitNulls = false }
private const val GITHUB_JSON_ACCEPT = "application/vnd.github+json"
private const val GITHUB_STAR_ACCEPT = "application/vnd.github.star+json"
private const val GITHUB_RATE_LIMIT_RESET = "x-ratelimit-reset"
private const val GITHUB_AI_PROCESSING_VERSION = "github-ai-v2-general-article-prompt"
