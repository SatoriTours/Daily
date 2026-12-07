package com.dailysatori.service.externalfavorites

import com.dailysatori.data.repository.ExternalFavoriteItemRepository
import com.dailysatori.data.repository.ExternalFavoriteSourceRepository
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.datetime.Clock
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

sealed interface GitHubRssPreviewResult {
    data class Success(
        val newItems: Int,
        val existingItems: Int,
        val feedEntries: Int,
        val unverifiedEntries: Int,
        val duplicateEntries: Int,
        val confirmationToken: String,
        val confirmationExpiresAt: Long,
        val message: String,
    ) : GitHubRssPreviewResult

    data class Failure(val code: GitHubStarsRssErrorCode, val message: String) : GitHubRssPreviewResult
}

sealed interface GitHubRssCreateResult {
    data class Created(val sourceId: Long, val newItems: Int) : GitHubRssCreateResult
    data class Failure(val code: GitHubStarsRssErrorCode, val message: String) : GitHubRssCreateResult
}

sealed interface GitHubTransportSwitchResult {
    data class Success(val newItems: Int, val existingItems: Int) : GitHubTransportSwitchResult
    data class Failure(val code: GitHubStarsRssErrorCode, val message: String) : GitHubTransportSwitchResult
}

/**
 * Read-only preview and atomic transport switch for one provider=github source. The source id,
 * account, API token, saved items and imported articles never change; only config_json and the
 * encrypted auth_json move, in one row update, after a live preview proves the feed is valid.
 */
class GitHubStarsRssSwitchService(
    private val sources: ExternalFavoriteSourceRepository,
    private val items: ExternalFavoriteItemRepository,
    private val reader: GitHubStarsRssReader,
    private val sourceLocks: FavoriteSourceLocks = FavoriteSourceLocks(),
    private val nowMs: () -> Long = { Clock.System.now().toEpochMilliseconds() },
    /** Verifies the stored GitHub token and returns its account id. */
    private val verifyApiCredential: (suspend (String) -> String)? = null,
    /** Single write boundary; defaults to the repository-backed service. */
    private val authService: ExternalAccountAuthService? = null,
) {
    private val previewMutex = Mutex()
    private val previews = mutableMapOf<String, PreviewBinding>()
    private val newPreviews = mutableMapOf<String, PreviewBinding>()
    private val registrationMutex = Mutex()
    private var tokenCounter = 0L
    private var localAccountCounter = 0L

    suspend fun preview(
        sourceId: Long,
        url: String,
        token: String = "",
        limit: Int = GITHUB_RSS_MAX_ENTRIES,
    ): GitHubRssPreviewResult {
        val sampleLimit = limit.takeIf { it in 1..GITHUB_RSS_MAX_ENTRIES }
            ?: return GitHubRssPreviewResult.Failure(
                GitHubStarsRssErrorCode.sample_limit_changed,
                "预览窗口必须在 1..$GITHUB_RSS_MAX_ENTRIES 条之间",
            )
        val source = sources.getById(sourceId)
            ?: return GitHubRssPreviewResult.Failure(GitHubStarsRssErrorCode.source_not_found, "收藏来源不存在")
        if (source.provider != ExternalFavoriteProvider.GITHUB.id) {
            return GitHubRssPreviewResult.Failure(
                GitHubStarsRssErrorCode.source_not_github,
                "只有 GitHub Stars 来源可以切换私有订阅",
            )
        }
        val subscription = GitHubStarsRssSubscription(url.trim(), token.trim())
        return when (val read = reader.read(subscription, sampleLimit)) {
            is GitHubStarsRssReadResult.Failure -> GitHubRssPreviewResult.Failure(read.code, read.message)
            is GitHubStarsRssReadResult.Success -> {
                if (read.unverifiedEntries > 0) {
                    return GitHubRssPreviewResult.Failure(
                        GitHubStarsRssErrorCode.unverified_entries,
                        "订阅中有无法确认的条目，未生成确认；请确认该订阅只包含 GitHub Star 链接",
                    )
                }
                val existing = countKnownStars(sourceId, read.entries)
                val issued = issuePreview(
                    sourceId = sourceId,
                    subscription = subscription,
                    fingerprint = feedFingerprint(read.entries),
                    sampleLimit = sampleLimit,
                    transportGeneration = githubTransportGeneration(source.config_json),
                )
                GitHubRssPreviewResult.Success(
                    newItems = read.entries.size - existing,
                    existingItems = existing,
                    feedEntries = read.entryCount,
                    unverifiedEntries = read.unverifiedEntries,
                    duplicateEntries = read.duplicateEntries,
                    confirmationToken = issued.first,
                    confirmationExpiresAt = issued.second,
                    message = "识别到 ${read.entries.size} 条 Star 链接（本次有界检查 ${read.inspectedEntries} 条，订阅共 ${read.entryCount} 条）。" +
                        "切换后只同步该订阅当前窗口，已保存的 Star 与文章都会保留。",
                )
            }
        }
    }

    /** Read-only preview for a brand-new local GitHub stars source; no rows or items are written. */
    suspend fun previewNew(
        url: String,
        token: String = "",
        limit: Int = GITHUB_RSS_MAX_ENTRIES,
    ): GitHubRssPreviewResult {
        val sampleLimit = limit.takeIf { it in 1..GITHUB_RSS_MAX_ENTRIES }
            ?: return GitHubRssPreviewResult.Failure(
                GitHubStarsRssErrorCode.sample_limit_changed,
                "预览窗口必须在 1.." + GITHUB_RSS_MAX_ENTRIES + " 条之间",
            )
        val subscription = GitHubStarsRssSubscription(url.trim(), token.trim())
        return when (val read = reader.read(subscription, sampleLimit)) {
            is GitHubStarsRssReadResult.Failure -> GitHubRssPreviewResult.Failure(read.code, read.message)
            is GitHubStarsRssReadResult.Success -> {
                if (read.unverifiedEntries > 0) {
                    return GitHubRssPreviewResult.Failure(
                        GitHubStarsRssErrorCode.unverified_entries,
                        "订阅中有无法确认的条目，未生成确认；请确认该订阅只包含 GitHub Star 链接",
                    )
                }
                val issued = issueNewPreview(subscription, feedFingerprint(read.entries), sampleLimit)
                GitHubRssPreviewResult.Success(
                    newItems = read.entries.size,
                    existingItems = 0,
                    feedEntries = read.entryCount,
                    unverifiedEntries = read.unverifiedEntries,
                    duplicateEntries = read.duplicateEntries,
                    confirmationToken = issued.first,
                    confirmationExpiresAt = issued.second,
                    message = "识别到 " + read.entries.size + " 条 Star 链接。将新建本地 GitHub Stars 来源，只同步当前窗口。",
                )
            }
        }
    }

    /**
     * Creates a local provider=github source after an explicit confirmation of a live preview. The
     * account identity is a local id, never a repository owner, so linking later keeps the account.
     */
    suspend fun createFromPreview(
        previewToken: String,
        url: String,
        token: String = "",
        confirmed: Boolean,
        displayName: String = "GitHub Stars",
        limit: Int = GITHUB_RSS_MAX_ENTRIES,
    ): GitHubRssCreateResult {
        if (!confirmed) {
            return GitHubRssCreateResult.Failure(
                GitHubStarsRssErrorCode.confirmation_required,
                "请先确认该订阅代表你的 GitHub Star；同步只覆盖当前窗口",
            )
        }
        val requestedToken = previewToken.trim()
        if (requestedToken.isBlank()) {
            return GitHubRssCreateResult.Failure(GitHubStarsRssErrorCode.preview_required, "请先预览当前订阅，再确认新建")
        }
        val sampleLimit = limit.takeIf { it in 1..GITHUB_RSS_MAX_ENTRIES }
            ?: return GitHubRssCreateResult.Failure(
                GitHubStarsRssErrorCode.sample_limit_changed,
                "预览窗口必须在 1.." + GITHUB_RSS_MAX_ENTRIES + " 条之间",
            )
        val subscription = GitHubStarsRssSubscription(url.trim(), token.trim())
        val binding = takeNewPreview(requestedToken) ?: return GitHubRssCreateResult.Failure(
            GitHubStarsRssErrorCode.preview_expired,
            "预览已失效，请重新预览后再确认",
        )
        if (binding.subscriptionHash != subscriptionHash(subscription)) {
            return GitHubRssCreateResult.Failure(
                GitHubStarsRssErrorCode.subscription_changed,
                "预览后订阅地址或凭据已变化，请重新预览",
            )
        }
        if (binding.sampleLimit != sampleLimit) {
            return GitHubRssCreateResult.Failure(
                GitHubStarsRssErrorCode.sample_limit_changed,
                "预览与提交的样本窗口不一致，请重新预览",
            )
        }
        val read = reader.read(subscription, sampleLimit)
        if (read is GitHubStarsRssReadResult.Failure) return GitHubRssCreateResult.Failure(read.code, read.message)
        read as GitHubStarsRssReadResult.Success
        if (feedFingerprint(read.entries) != binding.fingerprint) {
            return GitHubRssCreateResult.Failure(GitHubStarsRssErrorCode.feed_changed, "订阅内容已变化，请重新预览后再确认")
        }
        return registrationMutex.withLock {
            val accountId = "github-rss-local-" + sha256Hex(
                "github-rss-local|" + localAccountCounter + "|" + nowMs(),
            ).take(32)
            localAccountCounter += 1
            val sourceId = sources.save(
                provider = ExternalFavoriteProvider.GITHUB.id,
                displayName = displayName.trim().ifBlank { "GitHub Stars" },
                accountId = accountId,
                accountName = "RSS",
                enabled = true,
                syncIntervalMinutes = 720,
                status = ExternalSourceStatus.idle.name,
                authJson = gitHubStarsRssAuthJson("", subscription.url, subscription.token),
                configJson = gitHubStarsRssConfigJson("", 1),
            )
            GitHubRssCreateResult.Created(sourceId, read.entries.size)
        }
    }

    suspend fun switchToRss(
        sourceId: Long,
        url: String,
        token: String = "",
        confirmed: Boolean,
        previewToken: String,
        limit: Int = GITHUB_RSS_MAX_ENTRIES,
    ): GitHubTransportSwitchResult {
        if (!confirmed) {
            return GitHubTransportSwitchResult.Failure(
                GitHubStarsRssErrorCode.confirmation_required,
                "请先确认该订阅代表你的 GitHub Star；切换只影响拉取方式，不删除已有内容",
            )
        }
        val requestedToken = previewToken.trim()
        if (requestedToken.isBlank()) {
            return GitHubTransportSwitchResult.Failure(
                GitHubStarsRssErrorCode.preview_required,
                "请先预览当前订阅，再确认切换",
            )
        }
        val sampleLimit = limit.takeIf { it in 1..GITHUB_RSS_MAX_ENTRIES }
            ?: return GitHubTransportSwitchResult.Failure(
                GitHubStarsRssErrorCode.sample_limit_changed,
                "预览窗口必须在 1..$GITHUB_RSS_MAX_ENTRIES 条之间",
            )
        return sourceLocks.withLock(sourceId) {
            val source = sources.getById(sourceId)
                ?: return@withLock GitHubTransportSwitchResult.Failure(
                    GitHubStarsRssErrorCode.source_not_found,
                    "收藏来源不存在",
                )
            if (source.provider != ExternalFavoriteProvider.GITHUB.id) {
                return@withLock GitHubTransportSwitchResult.Failure(
                    GitHubStarsRssErrorCode.source_not_github,
                    "只有 GitHub Stars 来源可以切换私有订阅",
                )
            }
            val binding = takePreview(requestedToken) ?: return@withLock GitHubTransportSwitchResult.Failure(
                GitHubStarsRssErrorCode.preview_expired,
                "预览已失效，请重新预览后再确认",
            )
            if (binding.sourceId != sourceId) {
                return@withLock GitHubTransportSwitchResult.Failure(
                    GitHubStarsRssErrorCode.preview_mismatch,
                    "预览属于另一个收藏来源，请重新预览",
                )
            }
            if (binding.sampleLimit != sampleLimit) {
                return@withLock GitHubTransportSwitchResult.Failure(
                    GitHubStarsRssErrorCode.sample_limit_changed,
                    "预览与提交的样本窗口不一致，请使用同一窗口重新预览",
                )
            }
            val subscription = GitHubStarsRssSubscription(url.trim(), token.trim())
            if (binding.subscriptionHash != subscriptionHash(subscription)) {
                return@withLock GitHubTransportSwitchResult.Failure(
                    GitHubStarsRssErrorCode.subscription_changed,
                    "预览后订阅地址或凭据已变化，请重新预览",
                )
            }
            if (binding.transportGeneration != githubTransportGeneration(source.config_json)) {
                return@withLock GitHubTransportSwitchResult.Failure(
                    GitHubStarsRssErrorCode.stale_preview,
                    "预览后该来源的传输设置已变化，请重新预览",
                )
            }
            val read = reader.read(subscription, sampleLimit)
            if (read is GitHubStarsRssReadResult.Failure) {
                return@withLock GitHubTransportSwitchResult.Failure(read.code, read.message)
            }
            read as GitHubStarsRssReadResult.Success
            if (feedFingerprint(read.entries) != binding.fingerprint) {
                return@withLock GitHubTransportSwitchResult.Failure(
                    GitHubStarsRssErrorCode.feed_changed,
                    "订阅内容已变化，请重新预览后再确认",
                )
            }
            if (read.unverifiedEntries > 0) {
                return@withLock GitHubTransportSwitchResult.Failure(
                    GitHubStarsRssErrorCode.unverified_entries,
                    "订阅中有无法确认的条目，未切换；请确认该订阅只包含 GitHub Star 链接",
                )
            }
            val existing = countKnownStars(sourceId, read.entries)
            sources.switchToRssTransport(
                id = sourceId,
                authJson = gitHubStarsRssAuthJson(source.auth_json, subscription.url, subscription.token),
                configJson = gitHubStarsRssConfigJson(
                    source.config_json,
                    githubTransportGeneration(source.config_json) + 1,
                ),
            )
            GitHubTransportSwitchResult.Success(
                newItems = read.entries.size - existing,
                existingItems = existing,
            )
        }
    }

    /** Switches back to the GitHub REST API; the stored API token is required and never replaced here. */
    suspend fun switchToApi(
        sourceId: Long,
        confirmed: Boolean,
        /** Must be true only when the user confirmed a local RSS row is the same account. */
        claimLocalAccount: Boolean = false,
        verifiedAccountName: String? = null,
        /**
         * Token typed for this switch. An RSS subscription never stored one, so the user must be able to
         * supply it here; it is verified before the switch and never persisted on failure.
         */
        apiToken: String? = null,
    ): GitHubTransportSwitchResult {
        if (!confirmed) {
            return GitHubTransportSwitchResult.Failure(
                GitHubStarsRssErrorCode.confirmation_required,
                "请先确认切换；同步将改为 GitHub API，已保存的 Star 与文章都会保留",
            )
        }
        return sourceLocks.withLock(sourceId) {
            val source = sources.getById(sourceId)
                ?: return@withLock GitHubTransportSwitchResult.Failure(
                    GitHubStarsRssErrorCode.source_not_found,
                    "收藏来源不存在",
                )
            if (source.provider != ExternalFavoriteProvider.GITHUB.id) {
                return@withLock GitHubTransportSwitchResult.Failure(
                    GitHubStarsRssErrorCode.source_not_github,
                    "只有 GitHub Stars 来源可以切换 GitHub API",
                )
            }
            if (!source.usesGitHubRssTransport()) {
                return@withLock GitHubTransportSwitchResult.Failure(
                    GitHubStarsRssErrorCode.stale_preview,
                    "该来源当前已是 GitHub API",
                )
            }
            val token = apiToken?.trim()?.takeIf { it.isNotEmpty() } ?: githubAccessToken(source.auth_json)
            if (token.isNullOrBlank()) {
                return@withLock GitHubTransportSwitchResult.Failure(
                    GitHubStarsRssErrorCode.credential_missing,
                    "没有可用的 GitHub Token，请先重新连接后再切换 GitHub API",
                )
            }
            val verifier = verifyApiCredential
                ?: return@withLock GitHubTransportSwitchResult.Failure(
                    GitHubStarsRssErrorCode.credential_missing,
                    "无法验证 GitHub Token，请先重新连接后再切换 GitHub API",
                )
            val verifiedId = try {
                verifier(token)
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                return@withLock GitHubTransportSwitchResult.Failure(
                    GitHubStarsRssErrorCode.auth_failed,
                    "GitHub Token 校验失败，已保留当前 RSS 接入",
                )
            }
            if (verifiedId.isBlank()) {
                return@withLock GitHubTransportSwitchResult.Failure(
                    GitHubStarsRssErrorCode.credential_missing,
                    "无法确认 Token 所属账号，已保留当前 RSS 接入",
                )
            }
            val outcome = (authService ?: ExternalAccountAuthService(sources)).apply(
                intent = ExternalAuthIntent.switchTransport,
                provider = ExternalFavoriteProvider.GITHUB.id,
                sourceId = sourceId,
                verifiedAccountId = verifiedId,
                verifiedAccountName = verifiedAccountName ?: source.account_name,
                authJson = source.auth_json,
                transport = com.dailysatori.service.contentsource.ContentTransportMode.API,
                claimLocalAccount = claimLocalAccount,
            )
            when (outcome) {
                is ExternalAuthOutcome.Completed -> GitHubTransportSwitchResult.Success(newItems = 0, existingItems = 0)
                is ExternalAuthOutcome.Rejected -> GitHubTransportSwitchResult.Failure(
                    GitHubStarsRssErrorCode.credential_missing,
                    outcome.message,
                )
            }
        }
    }

    /**
     * One canonical judgement shared by preview, confirmation and the real sync: a star already stored
     * with another id (the REST API's repository id) is the same item as its canonical repository URL.
     */
    private fun countKnownStars(sourceId: Long, entries: List<GitHubStarsRssEntry>): Int = entries.count { entry ->
        items.getBySourceExternalId(sourceId, entry.entryId) != null ||
            items.findByCanonicalUrl(sourceId, entry.canonicalUrl) != null
    }

    private suspend fun issuePreview(
        sourceId: Long,
        subscription: GitHubStarsRssSubscription,
        fingerprint: String,
        sampleLimit: Int,
        transportGeneration: Long,
    ): Pair<String, Long> = previewMutex.withLock {
        val now = nowMs()
        previews.entries.removeAll { it.value.expiresAt <= now }
        tokenCounter += 1
        val token = sha256Hex(
            "github-rss-preview|$sourceId|$transportGeneration|$sampleLimit|" +
                "${subscriptionHash(subscription)}|$fingerprint|$tokenCounter|$now",
        )
        val expiresAt = now + GITHUB_RSS_PREVIEW_TTL_MS
        previews[token] = PreviewBinding(
            sourceId = sourceId,
            subscriptionHash = subscriptionHash(subscription),
            transportGeneration = transportGeneration,
            fingerprint = fingerprint,
            sampleLimit = sampleLimit,
            expiresAt = expiresAt,
        )
        token to expiresAt
    }

    private suspend fun issueNewPreview(
        subscription: GitHubStarsRssSubscription,
        fingerprint: String,
        sampleLimit: Int,
    ): Pair<String, Long> = previewMutex.withLock {
        val now = nowMs()
        newPreviews.entries.removeAll { it.value.expiresAt <= now }
        tokenCounter += 1
        val token = sha256Hex(
            "github-rss-new-preview|" + sampleLimit + "|" + subscriptionHash(subscription) + "|" +
                fingerprint + "|" + tokenCounter + "|" + now,
        )
        val expiresAt = now + GITHUB_RSS_PREVIEW_TTL_MS
        newPreviews[token] = PreviewBinding(
            sourceId = 0L,
            subscriptionHash = subscriptionHash(subscription),
            transportGeneration = 0L,
            fingerprint = fingerprint,
            sampleLimit = sampleLimit,
            expiresAt = expiresAt,
        )
        token to expiresAt
    }

    private suspend fun takeNewPreview(token: String): PreviewBinding? = previewMutex.withLock {
        val binding = newPreviews.remove(token) ?: return@withLock null
        if (binding.expiresAt <= nowMs()) null else binding
    }

    private suspend fun takePreview(token: String): PreviewBinding? = previewMutex.withLock {
        val binding = previews.remove(token) ?: return@withLock null
        if (binding.expiresAt <= nowMs()) null else binding
    }

    private data class PreviewBinding(
        val sourceId: Long,
        val subscriptionHash: String,
        val transportGeneration: Long,
        val fingerprint: String,
        val sampleLimit: Int,
        val expiresAt: Long,
    )
}

private fun feedFingerprint(entries: List<GitHubStarsRssEntry>): String =
    sha256Hex(entries.joinToString("|") { "${it.entryId}:${it.publishedAt.orEmpty()}" })

private fun subscriptionHash(subscription: GitHubStarsRssSubscription): String =
    sha256Hex(subscription.url + "\u0000" + subscription.token)
