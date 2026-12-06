package com.dailysatori.service.externalfavorites

import com.dailysatori.data.repository.ExternalFavoriteItemRepository
import com.dailysatori.data.repository.ExternalFavoriteSourceRepository
import com.dailysatori.shared.db.External_favorite_source
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.datetime.Clock
import kotlinx.datetime.Instant
import kotlin.random.Random

sealed interface XFavoritesRssPreviewResult {
    data class Success(
        val newItems: Int,
        val existingItems: Int,
        val linkedArticles: Int,
        val feedEntries: Int,
        val unverifiedEntries: Int,
        val duplicateEntries: Int,
        val newestPublishedAt: String?,
        val oldestPublishedAt: String?,
        /** One-time opaque token binding source, subscription identity, transport generation and sample. */
        val confirmationToken: String,
        val confirmationExpiresAt: Long,
        val scope: String = X_FAVORITES_RSS_SCOPE,
        /** Feed semantics cannot be proven automatically; the UI must ask the user to confirm. */
        val requiresConfirmation: Boolean = true,
        val message: String,
    ) : XFavoritesRssPreviewResult

    data class Failure(
        val code: XFavoritesRssErrorCode,
        val message: String,
    ) : XFavoritesRssPreviewResult
}

sealed interface XFavoritesRssPreviewNewResult {
    data class Success(
        val newItems: Int,
        val existingItems: Int,
        val feedEntries: Int,
        val unverifiedEntries: Int,
        val duplicateEntries: Int,
        val newestPublishedAt: String?,
        val oldestPublishedAt: String?,
        val confirmationToken: String,
        val confirmationExpiresAt: Long,
        val existingSourceId: Long?,
        val scope: String = X_FAVORITES_RSS_SCOPE,
        val requiresConfirmation: Boolean = true,
        val message: String,
    ) : XFavoritesRssPreviewNewResult

    data class Failure(
        val code: XFavoritesRssErrorCode,
        val message: String,
    ) : XFavoritesRssPreviewNewResult
}

sealed interface XFavoritesRssCreateResult {
    data class Created(
        val sourceId: Long,
        val newItems: Int,
        val existingItems: Int,
        val scope: String = X_FAVORITES_RSS_SCOPE,
    ) : XFavoritesRssCreateResult

    data class Existing(val sourceId: Long) : XFavoritesRssCreateResult

    data class Failure(
        val code: XFavoritesRssErrorCode,
        val message: String,
    ) : XFavoritesRssCreateResult
}

sealed interface XFavoritesRssSwitchResult {
    data class Success(
        val newItems: Int,
        val existingItems: Int,
        val linkedArticles: Int,
        val scope: String = X_FAVORITES_RSS_SCOPE,
    ) : XFavoritesRssSwitchResult

    data class Failure(
        val code: XFavoritesRssErrorCode,
        val message: String,
    ) : XFavoritesRssSwitchResult
}

/**
 * Read-only preview and atomic transport switch for one existing provider=x source. The source id,
 * account and every saved item/article stay the same; only config_json and the encrypted auth_json
 * change, in one repository update. A preview never writes, imports, queues AI or calls X.
 *
 * The switch shares [FavoriteSourceLocks] with FavoriteSyncService, so an in-flight official sync
 * either finishes before the switch or starts after it with the RSS row. A confirmation token is
 * one-time, short-lived and bound to the source, submitted subscription and transport generation.
 */
class XFavoritesRssSourceService(
    private val sources: ExternalFavoriteSourceRepository,
    private val items: ExternalFavoriteItemRepository,
    private val reader: XFavoritesRssReader,
    private val sourceLocks: FavoriteSourceLocks = FavoriteSourceLocks(),
    private val nowMs: () -> Long = { Clock.System.now().toEpochMilliseconds() },
    /** Verifies the stored OAuth credential and returns the authorized X user id. */
    private val verifyApiCredential: (suspend (External_favorite_source) -> String)? = null,
    /** Single write boundary; defaults to the repository-backed service. */
    private val authService: ExternalAccountAuthService? = null,
) {
    private val previewMutex = Mutex()
    private val previews = mutableMapOf<String, PreviewBinding>()
    private val newPreviews = mutableMapOf<String, NewPreviewBinding>()
    private val registrationMutex = Mutex()
    private var tokenCounter = 0L
    private var localAccountCounter = 0L

    suspend fun preview(
        sourceId: Long,
        url: String,
        token: String = "",
        limit: Int = X_RSS_MAX_ENTRIES,
    ): XFavoritesRssPreviewResult {
        val sampleLimit = limit.takeIf { it in 1..X_RSS_MAX_ENTRIES }
            ?: return XFavoritesRssPreviewResult.Failure(
                XFavoritesRssErrorCode.invalid_limit,
                "预览窗口必须在 1..${X_RSS_MAX_ENTRIES} 条之间",
            )
        val source = sources.getById(sourceId)
            ?: return XFavoritesRssPreviewResult.Failure(
                XFavoritesRssErrorCode.source_not_found,
                "收藏来源不存在",
            )
        if (source.provider != ExternalFavoriteProvider.X.id) {
            return XFavoritesRssPreviewResult.Failure(
                XFavoritesRssErrorCode.source_not_x,
                "只有 X 收藏来源可以切换到私有 RSS",
            )
        }
        val subscription = XFavoritesRssSubscription(url.trim(), token.trim())
        return when (val read = reader.read(subscription, sampleLimit)) {
            is XFavoritesRssReadResult.Failure -> XFavoritesRssPreviewResult.Failure(read.code, read.message)
            is XFavoritesRssReadResult.Success -> {
                if (read.unverifiedEntries > 0) {
                    return XFavoritesRssPreviewResult.Failure(
                        XFavoritesRssErrorCode.unverified_entries,
                        "订阅样本中有无法确认身份的条目，未生成确认；请确认该订阅只包含 X 帖子",
                    )
                }
                val assessment = assess(sourceId, read)
                val now = nowMs()
                val issued = issuePreview(
                    sourceId = sourceId,
                    subscription = subscription,
                    transportGeneration = xTransportGeneration(source.config_json),
                    feedFingerprint = assessment.fingerprint,
                    sampleLimit = sampleLimit,
                    now = now,
                )
                XFavoritesRssPreviewResult.Success(
                    newItems = assessment.newItems,
                    existingItems = assessment.existingItems,
                    linkedArticles = assessment.linkedArticles,
                    feedEntries = read.entryCount,
                    unverifiedEntries = read.unverifiedEntries,
                    duplicateEntries = read.duplicateEntries,
                    newestPublishedAt = assessment.newest,
                    oldestPublishedAt = assessment.oldest,
                    confirmationToken = issued.first,
                    confirmationExpiresAt = issued.second,
                    message = previewMessage(read, assessment.newest, assessment.oldest),
                )
            }
        }
    }

    /** Read-only preview for a brand-new local X favorites source; no rows or items are written. */
    suspend fun previewNew(
        url: String,
        token: String = "",
        limit: Int = X_RSS_MAX_ENTRIES,
    ): XFavoritesRssPreviewNewResult {
        val sampleLimit = limit.takeIf { it in 1..X_RSS_MAX_ENTRIES }
            ?: return XFavoritesRssPreviewNewResult.Failure(
                XFavoritesRssErrorCode.invalid_limit,
                "预览窗口必须在 1..${X_RSS_MAX_ENTRIES} 条之间",
            )
        val subscription = XFavoritesRssSubscription(url.trim(), token.trim())
        val existingSourceId = existingRssSourceId(subscription.url)
        return when (val read = reader.read(subscription, sampleLimit)) {
            is XFavoritesRssReadResult.Failure -> XFavoritesRssPreviewNewResult.Failure(read.code, read.message)
            is XFavoritesRssReadResult.Success -> {
                if (read.unverifiedEntries > 0) {
                    return XFavoritesRssPreviewNewResult.Failure(
                        XFavoritesRssErrorCode.unverified_entries,
                        "订阅样本中有无法确认身份的条目，未生成确认；请确认该订阅只包含 X 帖子",
                    )
                }
                val times = read.entries.mapNotNull { it.publishedAt }
                val newest = times.maxByOrNull { instantOrNull(it) ?: Instant.DISTANT_PAST }
                val oldest = times.minByOrNull { instantOrNull(it) ?: Instant.DISTANT_FUTURE }
                val issued = issueNewPreview(
                    subscription = subscription,
                    feedFingerprint = bestEffortFingerprint(read.entries),
                    sampleLimit = sampleLimit,
                    now = nowMs(),
                )
                XFavoritesRssPreviewNewResult.Success(
                    newItems = read.entries.size,
                    existingItems = 0,
                    feedEntries = read.entryCount,
                    unverifiedEntries = read.unverifiedEntries,
                    duplicateEntries = read.duplicateEntries,
                    newestPublishedAt = newest,
                    oldestPublishedAt = oldest,
                    confirmationToken = issued.first,
                    confirmationExpiresAt = issued.second,
                    existingSourceId = existingSourceId,
                    message = previewNewMessage(read, newest, oldest, existingSourceId),
                )
            }
        }
    }

    /**
     * Creates a local provider=x source only after an explicit confirmation of a live new-source
     * preview. URL/token identity and the bounded sample are revalidated. The registration mutex makes
     * the duplicate check and insert one serial boundary; an existing RSS source (including an
     * in-place migrated X source) returns its id without changing credentials or history.
     */
    suspend fun createFromPreview(
        previewToken: String,
        url: String,
        token: String = "",
        confirmed: Boolean,
        displayName: String = "X 收藏",
        limit: Int = X_RSS_MAX_ENTRIES,
    ): XFavoritesRssCreateResult {
        if (!confirmed) {
            return XFavoritesRssCreateResult.Failure(
                XFavoritesRssErrorCode.confirmation_required,
                "请先确认该订阅确实代表你的 X 收藏；同步只覆盖当前窗口，不补历史",
            )
        }
        val requestedToken = previewToken.trim()
        if (requestedToken.isBlank()) {
            return XFavoritesRssCreateResult.Failure(
                XFavoritesRssErrorCode.preview_required,
                "请先预览当前订阅，再确认新建",
            )
        }
        val sampleLimit = limit.takeIf { it in 1..X_RSS_MAX_ENTRIES }
            ?: return XFavoritesRssCreateResult.Failure(
                XFavoritesRssErrorCode.invalid_limit,
                "预览窗口必须在 1..${X_RSS_MAX_ENTRIES} 条之间",
            )
        val subscription = XFavoritesRssSubscription(url.trim(), token.trim())
        val binding = when (val lookup = takeNewPreview(requestedToken, nowMs())) {
            is NewPreviewLookup.Found -> lookup.binding
            NewPreviewLookup.Expired -> return XFavoritesRssCreateResult.Failure(
                XFavoritesRssErrorCode.preview_expired,
                "预览已过期，请重新预览后再确认",
            )
            NewPreviewLookup.Missing -> return XFavoritesRssCreateResult.Failure(
                XFavoritesRssErrorCode.preview_required,
                "预览无效或已使用，请重新预览后再确认",
            )
        }
        if (binding.subscriptionHash != subscriptionHash(subscription)) {
            return XFavoritesRssCreateResult.Failure(
                XFavoritesRssErrorCode.subscription_changed,
                "预览后订阅地址或凭据已变化，请重新预览",
            )
        }
        if (binding.sampleLimit != sampleLimit) {
            return XFavoritesRssCreateResult.Failure(
                XFavoritesRssErrorCode.sample_limit_changed,
                "预览与提交的样本窗口不一致，请使用同一窗口重新预览",
            )
        }
        // An existing exact RSS URL is a duplicate, not a new source. Do not overwrite its auth,
        // enabled flag or history; return its real id for the UI.
        existingRssSourceId(subscription.url)?.let { return XFavoritesRssCreateResult.Existing(it) }

        val read = reader.read(subscription, sampleLimit)
        if (read is XFavoritesRssReadResult.Failure) {
            return XFavoritesRssCreateResult.Failure(read.code, read.message)
        }
        read as XFavoritesRssReadResult.Success
        if (bestEffortFingerprint(read.entries) != binding.feedFingerprint) {
            return XFavoritesRssCreateResult.Failure(
                XFavoritesRssErrorCode.feed_changed,
                "订阅内容已变化，请重新预览后再确认",
            )
        }
        if (read.unverifiedEntries > 0) {
            return XFavoritesRssCreateResult.Failure(
                XFavoritesRssErrorCode.unverified_entries,
                "订阅中有无法确认身份的条目，未创建；请确认该订阅只包含 X 帖子",
            )
        }

        return registrationMutex.withLock {
            existingRssSourceId(subscription.url)?.let { return@withLock XFavoritesRssCreateResult.Existing(it) }
            localAccountCounter += 1
            val accountId = "x-rss-local-" + sha256Hex(
                "x-rss-local|" + localAccountCounter + "|" + nowMs() + "|" + Random.nextLong(),
            ).take(32)
            // The row insert is the linearization point: cancellation observed before this line
            // creates nothing; cancellation after it is an already-committed save and is not rolled back.
            currentCoroutineContext().ensureActive()
            val sourceId = sources.save(
                provider = ExternalFavoriteProvider.X.id,
                displayName = displayName.trim().ifBlank { "X 收藏" },
                accountId = accountId,
                accountName = "RSS",
                authJson = xFavoritesRssAuthJson("", subscription.url, subscription.token),
                enabled = true,
                configJson = xFavoritesRssConfigJson("", 1),
            )
            XFavoritesRssCreateResult.Created(
                sourceId = sourceId,
                newItems = read.entries.size,
                existingItems = 0,
            )
        }
    }

    /**
     * Re-reads the source and feed under the shared source lock. The switch is accepted only when the
     * user confirmed, the one-time preview token still binds this source/subscription/transport
     * generation, and the sample still matches. Any failure leaves the source untouched.
     */
    suspend fun switchToRss(
        sourceId: Long,
        url: String,
        token: String = "",
        confirmed: Boolean,
        previewToken: String,
        limit: Int = X_RSS_MAX_ENTRIES,
    ): XFavoritesRssSwitchResult {
        if (!confirmed) {
            return XFavoritesRssSwitchResult.Failure(
                XFavoritesRssErrorCode.confirmation_required,
                "请先确认该订阅确实代表你的 X 收藏；同步只覆盖当前窗口，不补历史",
            )
        }
        val requestedToken = previewToken.trim()
        if (requestedToken.isBlank()) {
            return XFavoritesRssSwitchResult.Failure(
                XFavoritesRssErrorCode.preview_required,
                "请先预览当前订阅，再确认切换",
            )
        }
        val sampleLimit = limit.takeIf { it in 1..X_RSS_MAX_ENTRIES }
            ?: return XFavoritesRssSwitchResult.Failure(
                XFavoritesRssErrorCode.invalid_limit,
                "预览窗口必须在 1..${X_RSS_MAX_ENTRIES} 条之间",
            )
        return sourceLocks.withLock(sourceId) {
            val source = sources.getById(sourceId)
                ?: return@withLock XFavoritesRssSwitchResult.Failure(
                    XFavoritesRssErrorCode.source_not_found,
                    "收藏来源不存在",
                )
            if (source.provider != ExternalFavoriteProvider.X.id) {
                return@withLock XFavoritesRssSwitchResult.Failure(
                    XFavoritesRssErrorCode.source_not_x,
                    "只有 X 收藏来源可以切换到私有 RSS",
                )
            }
            val binding = when (val lookup = takePreview(requestedToken, nowMs())) {
                is PreviewLookup.Found -> lookup.binding
                PreviewLookup.Expired -> return@withLock XFavoritesRssSwitchResult.Failure(
                    XFavoritesRssErrorCode.preview_expired,
                    "预览已过期，请重新预览后再确认",
                )
                PreviewLookup.Missing -> return@withLock XFavoritesRssSwitchResult.Failure(
                    XFavoritesRssErrorCode.preview_required,
                    "预览无效或已使用，请重新预览后再确认",
                )
            }
            if (binding.sourceId != sourceId) {
                return@withLock XFavoritesRssSwitchResult.Failure(
                    XFavoritesRssErrorCode.preview_mismatch,
                    "预览属于另一个收藏来源，请重新预览",
                )
            }
            if (binding.sampleLimit != sampleLimit) {
                return@withLock XFavoritesRssSwitchResult.Failure(
                    XFavoritesRssErrorCode.sample_limit_changed,
                    "预览与提交的样本窗口不一致，请使用同一窗口重新预览",
                )
            }
            val subscription = XFavoritesRssSubscription(url.trim(), token.trim())
            if (binding.subscriptionHash != subscriptionHash(subscription)) {
                return@withLock XFavoritesRssSwitchResult.Failure(
                    XFavoritesRssErrorCode.subscription_changed,
                    "预览后订阅地址或凭据已变化，请重新预览",
                )
            }
            val generation = xTransportGeneration(source.config_json)
            if (binding.transportGeneration != generation) {
                return@withLock XFavoritesRssSwitchResult.Failure(
                    XFavoritesRssErrorCode.stale_preview,
                    "预览后该来源的传输设置已变化，请重新预览",
                )
            }
            val read = reader.read(subscription, sampleLimit)
            if (read is XFavoritesRssReadResult.Failure) {
                return@withLock XFavoritesRssSwitchResult.Failure(read.code, read.message)
            }
            read as XFavoritesRssReadResult.Success
            val assessment = assess(sourceId, read)
            if (bestEffortFingerprint(read.entries) != binding.feedFingerprint) {
                return@withLock XFavoritesRssSwitchResult.Failure(
                    XFavoritesRssErrorCode.feed_changed,
                    "订阅内容已变化，请重新预览后再确认",
                )
            }
            if (read.unverifiedEntries > 0) {
                return@withLock XFavoritesRssSwitchResult.Failure(
                    XFavoritesRssErrorCode.unverified_entries,
                    "订阅中有无法确认身份的条目，未切换；请确认该订阅只包含 X 帖子",
                )
            }
            // Commit with the same official outbound gate as OAuth/lookup. An official request that
            // already started finishes first; one queued behind it re-reads this RSS row and aborts.
            val commitFailure = sourceLocks.withOfficialGate(sourceId) {
                registrationMutex.withLock registration@{
                    val latest = sources.getById(sourceId)
                        ?: return@registration XFavoritesRssSwitchResult.Failure(
                            XFavoritesRssErrorCode.source_not_found,
                            "收藏来源不存在",
                        )
                    if (latest.provider != ExternalFavoriteProvider.X.id) {
                        return@registration XFavoritesRssSwitchResult.Failure(
                            XFavoritesRssErrorCode.source_not_x,
                            "只有 X 收藏来源可以切换到私有 RSS",
                        )
                    }
                    if (xTransportGeneration(latest.config_json) != generation) {
                        return@registration XFavoritesRssSwitchResult.Failure(
                            XFavoritesRssErrorCode.stale_preview,
                            "预览后该来源的传输设置已变化，请重新预览",
                        )
                    }
                    val duplicate = existingRssSourceId(url)
                    if (duplicate != null && duplicate != sourceId) {
                        return@registration XFavoritesRssSwitchResult.Failure(
                            XFavoritesRssErrorCode.duplicate_source,
                            "该 RSS 订阅已用于另一个 X 收藏来源 #$duplicate",
                        )
                    }
                    sources.switchToRssTransport(
                        id = sourceId,
                        authJson = xFavoritesRssAuthJson(latest.auth_json, url, token),
                        configJson = xFavoritesRssConfigJson(latest.config_json, generation + 1),
                    )
                    null
                }
            }
            if (commitFailure != null) return@withLock commitFailure
            XFavoritesRssSwitchResult.Success(
                newItems = assessment.newItems,
                existingItems = assessment.existingItems,
                linkedArticles = assessment.linkedArticles,
            )
        }
    }

    /**
     * Switches an RSS-backed X source back to the official Bookmarks API. The stored OAuth credential
     * is required; the switch is a single row update under the same source lock as every sync, so a
     * failure leaves the RSS transport (and its history) untouched.
     */
    suspend fun switchToApi(
        sourceId: Long,
        confirmed: Boolean,
        /** Must be true only when the user confirmed a local RSS row is the same account. */
        claimLocalAccount: Boolean = false,
        verifiedAccountName: String? = null,
    ): XFavoritesRssSwitchResult {
        if (!confirmed) {
            return XFavoritesRssSwitchResult.Failure(
                XFavoritesRssErrorCode.confirmation_required,
                "请先确认切换；同步将改为官方 X 接口，已保存的收藏与文章都会保留",
            )
        }
        return sourceLocks.withLock(sourceId) {
            val source = sources.getById(sourceId)
                ?: return@withLock XFavoritesRssSwitchResult.Failure(
                    XFavoritesRssErrorCode.source_not_found,
                    "收藏来源不存在",
                )
            if (source.provider != ExternalFavoriteProvider.X.id) {
                return@withLock XFavoritesRssSwitchResult.Failure(
                    XFavoritesRssErrorCode.source_not_x,
                    "只有 X 收藏来源可以切换官方接口",
                )
            }
            if (!source.usesXRssTransport()) {
                return@withLock XFavoritesRssSwitchResult.Failure(
                    XFavoritesRssErrorCode.not_rss,
                    "该来源当前已是官方接口",
                )
            }
            if (!hasXOAuthAccessToken(source.auth_json)) {
                return@withLock XFavoritesRssSwitchResult.Failure(
                    XFavoritesRssErrorCode.credential_missing,
                    "没有可用的 X 授权凭据，请先重新授权后再切换官方接口",
                )
            }
            // The switch is only accepted when the stored credential really answers for this account.
            val verifier = verifyApiCredential
                ?: return@withLock XFavoritesRssSwitchResult.Failure(
                    XFavoritesRssErrorCode.credential_missing,
                    "无法验证 X 授权凭据，请先重新授权后再切换官方接口",
                )
            val verifiedId = try {
                verifier(source)
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                return@withLock XFavoritesRssSwitchResult.Failure(
                    XFavoritesRssErrorCode.auth_failed,
                    "X 授权校验失败，已保留当前 RSS 接入；请重新授权后再切换",
                )
            }
            if (verifiedId.isBlank()) {
                return@withLock XFavoritesRssSwitchResult.Failure(
                    XFavoritesRssErrorCode.account_mismatch,
                    "该凭据属于另一个 X 账号，已保留当前 RSS 接入",
                )
            }
            val commitFailure = sourceLocks.withOfficialGate(sourceId) {
                registrationMutex.withLock registration@{
                    val latest = sources.getById(sourceId)
                        ?: return@registration XFavoritesRssSwitchResult.Failure(
                            XFavoritesRssErrorCode.source_not_found,
                            "收藏来源不存在",
                        )
                    if (!latest.usesXRssTransport()) {
                        return@registration XFavoritesRssSwitchResult.Failure(
                            XFavoritesRssErrorCode.not_rss,
                            "该来源当前已是官方接口",
                        )
                    }
                    val outcome = (authService ?: ExternalAccountAuthService(sources)).apply(
                        intent = ExternalAuthIntent.switchTransport,
                        provider = ExternalFavoriteProvider.X.id,
                        sourceId = sourceId,
                        verifiedAccountId = verifiedId,
                        verifiedAccountName = verifiedAccountName ?: latest.account_name,
                        authJson = latest.auth_json,
                        transport = com.dailysatori.service.contentsource.ContentTransportMode.API,
                        claimLocalAccount = claimLocalAccount,
                    )
                    when (outcome) {
                        is ExternalAuthOutcome.Completed -> null
                        is ExternalAuthOutcome.Rejected -> XFavoritesRssSwitchResult.Failure(
                            when (outcome.error) {
                                ExternalAuthError.confirmation_required -> XFavoritesRssErrorCode.confirmation_required
                                ExternalAuthError.account_taken,
                                ExternalAuthError.account_mismatch,
                                -> XFavoritesRssErrorCode.account_mismatch
                                ExternalAuthError.write_failed -> XFavoritesRssErrorCode.credential_missing
                                else -> XFavoritesRssErrorCode.stale_preview
                            },
                            outcome.message,
                        )
                    }
                }
            }
            if (commitFailure != null) return@withLock commitFailure
            XFavoritesRssSwitchResult.Success(newItems = 0, existingItems = 0, linkedArticles = 0)
        }
    }

    private suspend fun issuePreview(
        sourceId: Long,
        subscription: XFavoritesRssSubscription,
        transportGeneration: Long,
        feedFingerprint: String,
        sampleLimit: Int,
        now: Long,
    ): Pair<String, Long> = previewMutex.withLock {
        previews.entries.removeAll { it.value.expiresAt <= now }
        tokenCounter += 1
        val token = sha256Hex(
            "x-rss-preview|" + sourceId + "|" + transportGeneration + "|" + sampleLimit + "|" +
                subscriptionHash(subscription) + "|" + feedFingerprint + "|" + tokenCounter + "|" + now,
        )
        val expiresAt = now + X_RSS_PREVIEW_TTL_MS
        previews[token] = PreviewBinding(
            sourceId = sourceId,
            subscriptionHash = subscriptionHash(subscription),
            transportGeneration = transportGeneration,
            feedFingerprint = feedFingerprint,
            sampleLimit = sampleLimit,
            expiresAt = expiresAt,
        )
        token to expiresAt
    }

    private suspend fun takePreview(token: String, now: Long): PreviewLookup = previewMutex.withLock {
        val binding = previews[token]
        if (binding == null) {
            previews.entries.removeAll { it.value.expiresAt <= now }
            return@withLock PreviewLookup.Missing
        }
        previews.remove(token)
        if (binding.expiresAt <= now) PreviewLookup.Expired else PreviewLookup.Found(binding)
    }

    private suspend fun issueNewPreview(
        subscription: XFavoritesRssSubscription,
        feedFingerprint: String,
        sampleLimit: Int,
        now: Long,
    ): Pair<String, Long> = previewMutex.withLock {
        newPreviews.entries.removeAll { it.value.expiresAt <= now }
        tokenCounter += 1
        val token = sha256Hex(
            "x-rss-new-preview|" + sampleLimit + "|" + subscriptionHash(subscription) + "|" +
                feedFingerprint + "|" + tokenCounter + "|" + now,
        )
        val expiresAt = now + X_RSS_PREVIEW_TTL_MS
        newPreviews[token] = NewPreviewBinding(
            subscriptionHash = subscriptionHash(subscription),
            feedFingerprint = feedFingerprint,
            sampleLimit = sampleLimit,
            expiresAt = expiresAt,
        )
        token to expiresAt
    }

    private suspend fun takeNewPreview(token: String, now: Long): NewPreviewLookup = previewMutex.withLock {
        val binding = newPreviews[token]
        if (binding == null) {
            newPreviews.entries.removeAll { it.value.expiresAt <= now }
            return@withLock NewPreviewLookup.Missing
        }
        newPreviews.remove(token)
        if (binding.expiresAt <= now) NewPreviewLookup.Expired else NewPreviewLookup.Found(binding)
    }

    private fun existingRssSourceId(url: String): Long? {
        val target = url.trim()
        return sources.getAll().firstOrNull { source ->
            source.provider == ExternalFavoriteProvider.X.id &&
                source.usesXRssTransport() &&
                xFavoritesRssSubscription(source.auth_json)?.url?.trim() == target
        }?.id
    }

    private fun previewNewMessage(
        read: XFavoritesRssReadResult.Success,
        newest: String?,
        oldest: String?,
        existingSourceId: Long?,
    ): String {
        if (existingSourceId != null) {
            return "该 RSS 订阅已经用于 X 收藏来源 #$existingSourceId，不会重复创建。"
        }
        val range = when {
            newest != null && oldest != null && newest != oldest -> "；时间范围 $oldest ~ $newest"
            newest != null -> "；时间 $newest"
            else -> ""
        }
        return "识别到 ${read.entries.size} 条 X 帖子（本次有界检查 ${read.inspectedEntries} 条，订阅共 ${read.entryCount} 条）$range。" +
            "将新建本地 X 收藏来源，只同步当前窗口，不补历史；订阅身份与正文一致性仍需你确认。"
    }

    private fun assess(sourceId: Long, read: XFavoritesRssReadResult.Success): PreviewAssessment {
        val known = read.entries.map { it.statusId }
            .mapNotNull { items.getBySourceExternalId(sourceId, it) }
        val existingIds = known.mapTo(HashSet()) { it.external_id }
        val existingItems = read.entries.count { it.statusId in existingIds }
        val linkedArticles = known.count { it.article_id != null }
        val times = read.entries.mapNotNull { it.publishedAt }
        val newest = times.maxByOrNull { instantOrNull(it) ?: Instant.DISTANT_PAST }
        val oldest = times.minByOrNull { instantOrNull(it) ?: Instant.DISTANT_FUTURE }
        return PreviewAssessment(
            newItems = read.entries.size - existingItems,
            existingItems = existingItems,
            linkedArticles = linkedArticles,
            newest = newest,
            oldest = oldest,
            fingerprint = bestEffortFingerprint(read.entries),
        )
    }

    private fun previewMessage(
        read: XFavoritesRssReadResult.Success,
        newest: String?,
        oldest: String?,
    ): String {
        val range = when {
            newest != null && oldest != null && newest != oldest -> "；时间范围 $oldest ~ $newest"
            newest != null -> "；时间 $newest"
            else -> ""
        }
        return "识别到 ${read.entries.size} 条 X 帖子（本次有界检查 ${read.inspectedEntries} 条，订阅共 ${read.entryCount} 条）$range。" +
            "同步只覆盖该订阅当前窗口，不补历史；订阅身份与正文一致性仍需你确认。"
    }

    private data class PreviewAssessment(
        val newItems: Int,
        val existingItems: Int,
        val linkedArticles: Int,
        val newest: String?,
        val oldest: String?,
        val fingerprint: String,
    )

    private data class PreviewBinding(
        val sourceId: Long,
        val subscriptionHash: String,
        val transportGeneration: Long,
        val feedFingerprint: String,
        val sampleLimit: Int,
        val expiresAt: Long,
    )

    private sealed interface PreviewLookup {
        data class Found(val binding: PreviewBinding) : PreviewLookup
        data object Missing : PreviewLookup
        data object Expired : PreviewLookup
    }

    private data class NewPreviewBinding(
        val subscriptionHash: String,
        val feedFingerprint: String,
        val sampleLimit: Int,
        val expiresAt: Long,
    )

    private sealed interface NewPreviewLookup {
        data class Found(val binding: NewPreviewBinding) : NewPreviewLookup
        data object Missing : NewPreviewLookup
        data object Expired : NewPreviewLookup
    }
}

private fun bestEffortFingerprint(entries: List<XFavoritesRssEntry>): String =
    sha256Hex(entries.joinToString("|") { "${it.statusId}:${it.publishedAt.orEmpty()}:${it.canonicalUrl}" })

private fun subscriptionHash(subscription: XFavoritesRssSubscription): String =
    sha256Hex(subscription.url + "\u0000" + subscription.token)

private fun instantOrNull(value: String): Instant? = runCatching { Instant.parse(value) }.getOrNull()

internal const val X_RSS_PREVIEW_TTL_MS = 10 * 60 * 1000L
