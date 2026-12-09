package com.dailysatori.service.externalfavorites

import com.dailysatori.service.contentsource.normalizeContentUrl
import com.dailysatori.service.remotenews.RemoteFeedPreview
import com.dailysatori.service.remotenews.RemoteNewsConfigValues
import com.dailysatori.service.remotenews.RemoteNewsResult
import com.dailysatori.service.remotenews.RemoteNewsService
import com.dailysatori.shared.db.External_favorite_source
import kotlinx.datetime.Instant
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

const val GITHUB_RSS_TRANSPORT_SCHEMA_KEY = "transport"
const val GITHUB_RSS_TRANSPORT = "rss"
const val GITHUB_RSS_TRANSPORT_GENERATION_KEY = "github_transport_generation"
const val GITHUB_RSS_URL_SECRET_KEY = "github_rss_url"
const val GITHUB_RSS_TOKEN_SECRET_KEY = "github_rss_token"

internal const val GITHUB_RSS_MAX_ENTRIES = 100
internal const val GITHUB_RSS_TIMEOUT_MS = 20_000L
internal const val GITHUB_RSS_MAX_BYTES = 2_000_000
internal const val GITHUB_RSS_PREVIEW_TTL_MS = 10 * 60 * 1000L

/** The private feed subscription is stored only in the encrypted auth_json column. */
data class GitHubStarsRssSubscription(val url: String, val token: String)

enum class GitHubStarsRssErrorCode {
    source_not_found,
    source_not_github,
    invalid_url,
    insecure_url,
    not_feed,
    not_github_feed,
    unverified_entries,
    no_entries,
    auth_failed,
    rate_limited,
    not_found,
    too_large,
    timeout,
    server_error,
    redirect_refused,
    network,
    preview_required,
    preview_expired,
    preview_mismatch,
    subscription_changed,
    feed_changed,
    sample_limit_changed,
    stale_preview,
    confirmation_required,
    credential_missing,
}

/**
 * One entry of a GitHub stars feed. The feed names repositories or pages, never the account: the
 * account identity always stays on the source row, so a repository owner can never become the login.
 */
data class GitHubStarsRssEntry(
    val entryId: String,
    val canonicalUrl: String,
    val title: String,
    val text: String,
    val publishedAt: String?,
) {
    fun toDraft(): ExternalFavoriteItemDraft = ExternalFavoriteItemDraft(
        provider = ExternalFavoriteProvider.GITHUB.id,
        externalId = entryId,
        canonicalUrl = canonicalUrl,
        title = title,
        text = text,
        // An entry's author is at most a repository owner; it is not the stars account.
        authorName = "",
        sourceCreatedAt = publishedAt?.let { runCatching { Instant.parse(it).toEpochMilliseconds() }.getOrNull() },
        // A feed never proves when the star happened, so no synthetic time is invented.
        favoritedAt = null,
        normalizedJson = buildJsonObject {
            put("source", "github_rss")
            put("canonical_repo_url", canonicalUrl)
        }.toString(),
        // Deliberately no feed address, query, token or raw document here.
        debugJson = "",
        contentHash = sha256Hex("github-rss|$entryId|$title|$text"),
        aiInputHash = sha256Hex("github-rss-ai|$entryId|$title|$text"),
    )
}

sealed interface GitHubStarsRssReadResult {
    data class Success(
        val entries: List<GitHubStarsRssEntry>,
        val entryCount: Int,
        val inspectedEntries: Int,
        val unverifiedEntries: Int,
        val duplicateEntries: Int,
    ) : GitHubStarsRssReadResult

    data class Failure(val code: GitHubStarsRssErrorCode, val message: String) : GitHubStarsRssReadResult
}

/**
 * Reads one bounded private RSS/Atom document as a GitHub stars window. A feed is accepted only when
 * every inspected entry is an http(s) repository/page address; an X timeline or favorites document is
 * refused rather than being relabelled as GitHub stars.
 */
class GitHubStarsRssReader(
    private val remoteNews: RemoteNewsService? = null,
    /** Test seam: the same bounded preview read the production path performs. */
    private val readPreview: (suspend (RemoteNewsConfigValues, Int) -> RemoteNewsResult<RemoteFeedPreview>)? = null,
) {
    suspend fun read(
        subscription: GitHubStarsRssSubscription,
        limit: Int = GITHUB_RSS_MAX_ENTRIES,
        timeoutMillis: Long = GITHUB_RSS_TIMEOUT_MS,
        maxBytes: Int = GITHUB_RSS_MAX_BYTES,
    ): GitHubStarsRssReadResult {
        val url = subscription.url.trim()
        if (url.isBlank() || url.any(Char::isWhitespace)) {
            return GitHubStarsRssReadResult.Failure(GitHubStarsRssErrorCode.invalid_url, "请填写有效的订阅地址")
        }
        if (!url.startsWith("https://")) {
            return GitHubStarsRssReadResult.Failure(GitHubStarsRssErrorCode.insecure_url, "私有订阅必须使用 HTTPS 地址")
        }
        val boundedLimit = limit.coerceIn(1, GITHUB_RSS_MAX_ENTRIES)
        val config = RemoteNewsConfigValues(url, subscription.token.trim())
        val fetch = readPreview ?: remoteNews?.let { service ->
            { cfg: RemoteNewsConfigValues, bounded: Int ->
                service.fetchSourceFeedPreview(cfg, bounded, timeoutMillis, maxBytes)
            }
        } ?: return GitHubStarsRssReadResult.Failure(
            GitHubStarsRssErrorCode.network,
            "订阅读取器未配置",
        )
        return when (val result = fetch(config, boundedLimit)) {
            is RemoteNewsResult.Success -> fromPreview(result.value)
            is RemoteNewsResult.Failure -> GitHubStarsRssReadResult.Failure(
                code = result.code.toGitHubRssErrorCode(),
                message = result.code.toGitHubRssErrorMessage(),
            )
        }
    }

    private fun fromPreview(preview: RemoteFeedPreview): GitHubStarsRssReadResult {
        val seen = HashSet<String>()
        val entries = ArrayList<GitHubStarsRssEntry>()
        var unverified = 0
        var duplicates = 0
        for (entry in preview.entries) {
            val normalized = entry.link?.let(::normalizeContentUrl)
            if (normalized == null) {
                unverified += 1
                continue
            }
            if (isXPostUrl(normalized)) {
                // The document is an X feed, not a stars feed; relabelling it would invert identity.
                return GitHubStarsRssReadResult.Failure(
                    GitHubStarsRssErrorCode.not_github_feed,
                    "订阅里是 X 帖子链接，不是 GitHub Star；请选择 GitHub Stars 的订阅地址",
                )
            }
            if (!isGitHubRepositoryUrl(normalized)) {
                // A blog post, commit, issue, pull request or a user's activity is not a starred
                // repository; accepting it would present unrelated content as GitHub Stars.
                return GitHubStarsRssReadResult.Failure(
                    GitHubStarsRssErrorCode.not_github_feed,
                    "订阅条目不是 GitHub 仓库链接，不是 Star 订阅；请换用只包含 Star 仓库的订阅地址",
                )
            }
            if (!seen.add(normalized)) {
                duplicates += 1
                continue
            }
            val article = entry.article
            entries += GitHubStarsRssEntry(
                entryId = normalized,
                canonicalUrl = normalized,
                title = article?.title?.trim().orEmpty(),
                text = article?.content?.trim()?.takeIf(String::isNotBlank)
                    ?: article?.summary?.trim().orEmpty(),
                publishedAt = article?.publishedAt,
            )
        }
        if (entries.isEmpty() && unverified == 0) {
            return GitHubStarsRssReadResult.Failure(
                GitHubStarsRssErrorCode.no_entries,
                "订阅中没有可识别的条目链接，未切换",
            )
        }
        return GitHubStarsRssReadResult.Success(
            entries = entries,
            entryCount = preview.entryCount,
            inspectedEntries = preview.entries.size,
            unverifiedEntries = unverified,
            duplicateEntries = duplicates,
        )
    }
}

/** Pull generation of any external source; bumped when a removed source is added again. */
const val SOURCE_PULL_GENERATION_KEY = "pull_generation"

fun sourcePullGeneration(configJson: String): Long = runCatching {
    Json.parseToJsonElement(configJson).jsonObject[SOURCE_PULL_GENERATION_KEY]
        ?.jsonPrimitive?.contentOrNull?.toLongOrNull()
}.getOrNull() ?: 0L

/** Keeps the stored transport markers and only advances the pull generation. */
fun bumpedPullGenerationConfigJson(configJson: String): String {
    val values = runCatching { Json.parseToJsonElement(configJson).jsonObject }
        .getOrNull()
        ?.toMutableMap()
        ?: mutableMapOf()
    values[SOURCE_PULL_GENERATION_KEY] = JsonPrimitive(sourcePullGeneration(configJson) + 1)
    return JsonObject(values).toString()
}

fun githubTransportGeneration(configJson: String): Long = runCatching {
    Json.parseToJsonElement(configJson).jsonObject[GITHUB_RSS_TRANSPORT_GENERATION_KEY]
        ?.jsonPrimitive?.contentOrNull?.toLongOrNull()
}.getOrNull() ?: 0L

fun githubFavoriteTransport(configJson: String): String? = runCatching {
    Json.parseToJsonElement(configJson).jsonObject[GITHUB_RSS_TRANSPORT_SCHEMA_KEY]
        ?.jsonPrimitive?.contentOrNull
}.getOrNull()

fun External_favorite_source.usesGitHubRssTransport(): Boolean =
    provider == ExternalFavoriteProvider.GITHUB.id && githubFavoriteTransport(config_json) == GITHUB_RSS_TRANSPORT

/**
 * Public starred repositories are readable from GitHub's own endpoint without any credential. The
 * login lives in the non-secret config and stays the account identity; no token is stored or read.
 */
const val GITHUB_PUBLIC_TRANSPORT = "public"
const val GITHUB_PUBLIC_LOGIN_KEY = "public_login"

fun githubPublicLogin(configJson: String): String? = runCatching {
    Json.parseToJsonElement(configJson).jsonObject[GITHUB_PUBLIC_LOGIN_KEY]
        ?.jsonPrimitive?.contentOrNull?.trim()?.takeIf(String::isNotBlank)
}.getOrNull()

fun githubPublicConfigJson(existingConfigJson: String, login: String): String {
    val values = runCatching { Json.parseToJsonElement(existingConfigJson).jsonObject }
        .getOrNull()
        ?.toMutableMap()
        ?: mutableMapOf()
    values[GITHUB_RSS_TRANSPORT_SCHEMA_KEY] = JsonPrimitive(GITHUB_PUBLIC_TRANSPORT)
    values[GITHUB_PUBLIC_LOGIN_KEY] = JsonPrimitive(login.trim())
    return JsonObject(values).toString()
}

fun External_favorite_source.usesGitHubPublicTransport(): Boolean =
    provider == ExternalFavoriteProvider.GITHUB.id && githubFavoriteTransport(config_json) == GITHUB_PUBLIC_TRANSPORT

fun gitHubStarsRssSubscription(authJson: String): GitHubStarsRssSubscription? {
    val root = runCatching { Json.parseToJsonElement(authJson).jsonObject }.getOrNull() ?: return null
    val url = root[GITHUB_RSS_URL_SECRET_KEY]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
    if (url.isBlank()) return null
    return GitHubStarsRssSubscription(
        url = url,
        token = root[GITHUB_RSS_TOKEN_SECRET_KEY]?.jsonPrimitive?.contentOrNull?.trim().orEmpty(),
    )
}

/** Adds the private subscription to auth_json while preserving the GitHub API token. */
internal fun gitHubStarsRssAuthJson(existingAuthJson: String, url: String, token: String): String {
    val values = runCatching { Json.parseToJsonElement(existingAuthJson).jsonObject }
        .getOrNull()
        ?.toMutableMap()
        ?: mutableMapOf()
    values[GITHUB_RSS_URL_SECRET_KEY] = JsonPrimitive(url.trim())
    if (token.isBlank()) values.remove(GITHUB_RSS_TOKEN_SECRET_KEY)
    else values[GITHUB_RSS_TOKEN_SECRET_KEY] = JsonPrimitive(token.trim())
    return JsonObject(values).toString()
}

/** Marks the source as RSS-backed and drops API paging facts that belong to the old transport. */
internal fun gitHubStarsRssConfigJson(existingConfigJson: String, generation: Long): String {
    val values = runCatching { Json.parseToJsonElement(existingConfigJson).jsonObject }
        .getOrNull()
        ?.toMutableMap()
        ?: mutableMapOf()
    values[GITHUB_RSS_TRANSPORT_SCHEMA_KEY] = JsonPrimitive(GITHUB_RSS_TRANSPORT)
    values[GITHUB_RSS_TRANSPORT_GENERATION_KEY] = JsonPrimitive(generation)
    GITHUB_RSS_OLD_CURSOR_KEYS.forEach(values::remove)
    return JsonObject(values).toString()
}

/** Marks the source as API-backed again; the feed subscription stays stored but unused. */
internal fun gitHubStarsApiConfigJson(existingConfigJson: String, generation: Long): String {
    val values = runCatching { Json.parseToJsonElement(existingConfigJson).jsonObject }
        .getOrNull()
        ?.toMutableMap()
        ?: mutableMapOf()
    values[GITHUB_RSS_TRANSPORT_SCHEMA_KEY] = JsonPrimitive("api")
    values[GITHUB_RSS_TRANSPORT_GENERATION_KEY] = JsonPrimitive(generation)
    GITHUB_RSS_OLD_CURSOR_KEYS.forEach(values::remove)
    return JsonObject(values).toString()
}

internal val GITHUB_RSS_OLD_CURSOR_KEYS = setOf(
    "history_cursor",
    "history_complete",
    "history_complete_anchor_cursor",
    "last_added_items",
    "last_existing_items",
)

private val xPostUrlPattern = Regex(
    pattern = """^https://x\.com/(?:i/)?(?:status|[^/]+/status)/""",
    option = RegexOption.IGNORE_CASE,
)

private fun isXPostUrl(url: String): Boolean = xPostUrlPattern.containsMatchIn(url)

/** Routes under github.com that are never a repository item. */
private val GITHUB_NON_REPO_SEGMENTS = setOf(
    "about", "apps", "codespaces", "collections", "contact", "dashboard", "events", "explore",
    "features", "issues", "join", "login", "marketplace", "new", "notifications", "organizations",
    "orgs", "pricing", "pulls", "search", "security", "settings", "site", "sponsors", "team",
    "topics", "trending", "users",
)

/**
 * True only for an https://github.com/{owner}/{repo} address. Anything deeper (commit, compare,
 * issues, pull, tree, releases, profile activity) or a reserved site route is not a starred
 * repository, so it cannot stand in for one.
 */
internal fun isGitHubRepositoryUrl(normalizedUrl: String): Boolean {
    if (!normalizedUrl.startsWith("https://github.com/")) return false
    val path = normalizedUrl.removePrefix("https://github.com/")
    val segments = path.split('/').filter { it.isNotBlank() }
    if (segments.size != 2) return false
    if (segments[0].lowercase() in GITHUB_NON_REPO_SEGMENTS) return false
    if (segments[1].lowercase() in setOf("commit", "compare", "issues", "pulls", "tree", "blob", "releases", "tags", "actions")) return false
    return segments.all { segment -> segment.none(Char::isWhitespace) }
}

private fun String.toGitHubRssErrorCode(): GitHubStarsRssErrorCode = when (this) {
    "auth_failed" -> GitHubStarsRssErrorCode.auth_failed
    "rate_limited" -> GitHubStarsRssErrorCode.rate_limited
    "not_found" -> GitHubStarsRssErrorCode.not_found
    "not_feed" -> GitHubStarsRssErrorCode.not_feed
    "too_large" -> GitHubStarsRssErrorCode.too_large
    "timeout" -> GitHubStarsRssErrorCode.timeout
    "server_error" -> GitHubStarsRssErrorCode.server_error
    "redirect" -> GitHubStarsRssErrorCode.redirect_refused
    else -> GitHubStarsRssErrorCode.network
}

private fun String.toGitHubRssErrorMessage(): String = when (this) {
    "auth_failed" -> "订阅需要有效凭据或当前凭据已失效，未切换，也未回退到 GitHub 接口"
    "rate_limited" -> "订阅服务请求过于频繁，请稍后重试"
    "not_found" -> "订阅地址不存在，请检查完整地址"
    "not_feed" -> "返回内容不是有效的 RSS/Atom 订阅，未切换"
    "too_large" -> "订阅文档超过读取上限，未切换"
    "timeout" -> "读取订阅超时，请稍后重试"
    "server_error" -> "订阅服务暂时不可用，请稍后重试"
    "redirect" -> "私有订阅返回了重定向，已拒绝，未发送到其他地址"
    else -> "无法读取订阅，请检查地址与网络后重试"
}
