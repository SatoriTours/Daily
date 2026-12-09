package com.dailysatori.service.externalfavorites

import com.dailysatori.data.repository.ExternalFavoriteSourceRepository
import com.dailysatori.service.contentsource.ContentTransportMode
import com.dailysatori.shared.db.External_favorite_source
import kotlinx.datetime.Clock

/** What the user asked the authorization to do. It must not be inferred from row counts later. */
enum class ExternalAuthIntent { create, reauthorize, switchTransport }

enum class ExternalAuthError {
    source_missing,
    provider_mismatch,
    account_mismatch,
    account_taken,
    confirmation_required,
    transport_required,
    write_failed,
}

sealed interface ExternalAuthOutcome {
    data class Completed(
        val sourceId: Long,
        /** True only when this call changed the active transport of an existing row. */
        val transportChanged: Boolean,
        val created: Boolean,
    ) : ExternalAuthOutcome

    data class Rejected(val error: ExternalAuthError, val message: String) : ExternalAuthOutcome
}

/**
 * The single write boundary for every account access intent.
 *
 * - The verified provider account id is produced by the caller's credential exchange (X OAuth or
 *   GitHub account lookup); no credential is written before that.
 * - A local RSS placeholder row is claimed only when the caller states that the user explicitly
 *   confirmed "this is the same favorites account". A stable provider id that already belongs to
 *   another row is never merged, moved or overwritten.
 * - Existing rows are updated in place: id, history, cursors, link and the untouched transport
 *   configuration stay exactly as they were.
 */
class ExternalAccountAuthService(
    private val sources: ExternalFavoriteSourceRepository,
    private val nowMs: () -> Long = { Clock.System.now().toEpochMilliseconds() },
) {

    fun apply(
        intent: ExternalAuthIntent,
        provider: String,
        sourceId: Long?,
        verifiedAccountId: String,
        verifiedAccountName: String?,
        authJson: String,
        transport: ContentTransportMode? = null,
        claimLocalAccount: Boolean = false,
        /** A name the user typed before saving; only a new source takes it. */
        displayName: String? = null,
    ): ExternalAuthOutcome {
        val accountId = verifiedAccountId.trim()
        if (accountId.isBlank()) {
            return ExternalAuthOutcome.Rejected(ExternalAuthError.account_mismatch, "未取得可验证的平台账号")
        }
        val accountName = verifiedAccountName.orEmpty().trim()

        if (intent == ExternalAuthIntent.create || sourceId == null) {
            // Same account added again is a re-authorization, never a silent protocol change.
            sources.getByProviderAccount(provider, accountId)?.let { existing ->
                sources.applyAuthorization(
                    id = existing.id,
                    accountId = existing.account_id,
                    accountName = existing.account_name.ifBlank { accountName },
                    authJson = authJson,
                    configJson = existing.config_json,
                    now = nowMs(),
                )
                return ExternalAuthOutcome.Completed(existing.id, transportChanged = false, created = false)
            }
            val chosen = transport ?: ContentTransportMode.API
            val typedName = displayName?.trim().orEmpty()
            val id = sources.save(
                provider = provider,
                displayName = typedName.ifBlank { defaultDisplayName(provider, accountName, accountId) },
                accountId = accountId,
                accountName = accountName.ifBlank { accountId },
                authJson = authJson,
                enabled = true,
                status = ExternalSourceStatus.idle.name,
                configJson = transportConfig(provider, chosen, existingConfigJson = "", generation = 1),
            )
            return ExternalAuthOutcome.Completed(id, transportChanged = true, created = true)
        }

        val source = sources.getById(sourceId)
            ?: return ExternalAuthOutcome.Rejected(ExternalAuthError.source_missing, "来源不存在")
        if (source.provider != provider) {
            return ExternalAuthOutcome.Rejected(ExternalAuthError.provider_mismatch, "该来源不是" + provider + "账号")
        }
        val localPlaceholder = isLocalRssPlaceholder(source, provider)
        val resolvedAccountId: String
        val resolvedAccountName: String
        if (localPlaceholder) {
            if (!claimLocalAccount) {
                return ExternalAuthOutcome.Rejected(
                    ExternalAuthError.confirmation_required,
                    "请先确认该 RSS 订阅就是同一个收藏账号",
                )
            }
            val owner = sources.getByProviderAccount(provider, accountId)
            if (owner != null && owner.id != source.id) {
                return ExternalAuthOutcome.Rejected(
                    ExternalAuthError.account_taken,
                    "该账号已绑定到另一个来源，未做任何修改",
                )
            }
            resolvedAccountId = accountId
            resolvedAccountName = accountName.ifBlank { accountId }
        } else {
            if (source.account_id != accountId) {
                return ExternalAuthOutcome.Rejected(
                    ExternalAuthError.account_mismatch,
                    "该凭据属于另一个账号，未做任何修改",
                )
            }
            resolvedAccountId = source.account_id
            resolvedAccountName = source.account_name.ifBlank { accountName.ifBlank { accountId } }
        }

        val chosenTransport = if (intent == ExternalAuthIntent.switchTransport) {
            transport ?: return ExternalAuthOutcome.Rejected(
                ExternalAuthError.transport_required,
                "未指定要切换的接入方式",
            )
        } else {
            null
        }
        val configJson = if (chosenTransport == null) {
            source.config_json
        } else {
            transportConfig(
                provider = provider,
                mode = chosenTransport,
                existingConfigJson = source.config_json,
                generation = generationOf(provider, source.config_json) + 1,
            )
        }
        val written = sources.applyAuthorization(
            id = source.id,
            accountId = resolvedAccountId,
            accountName = resolvedAccountName,
            authJson = authJson,
            configJson = configJson,
            now = nowMs(),
        )
        if (!written) {
            return ExternalAuthOutcome.Rejected(ExternalAuthError.write_failed, "授权写入失败，未修改原有配置")
        }
        return ExternalAuthOutcome.Completed(
            sourceId = source.id,
            transportChanged = chosenTransport != null,
            created = false,
        )
    }

    private fun isLocalRssPlaceholder(source: External_favorite_source, provider: String): Boolean =
        source.account_id.startsWith(provider + "-rss-local-")

    private fun defaultDisplayName(provider: String, accountName: String, accountId: String): String = when (provider) {
        ExternalFavoriteProvider.X.id -> if (accountName.isBlank()) "X 收藏" else "X @" + accountName.trimStart('@')
        ExternalFavoriteProvider.GITHUB.id -> "GitHub Stars"
        else -> accountName.ifBlank { accountId }
    }

    private fun generationOf(provider: String, configJson: String): Long = when (provider) {
        ExternalFavoriteProvider.X.id -> xTransportGeneration(configJson)
        ExternalFavoriteProvider.GITHUB.id -> githubTransportGeneration(configJson)
        else -> 0L
    }

    private fun transportConfig(
        provider: String,
        mode: ContentTransportMode,
        existingConfigJson: String,
        generation: Long,
    ): String = when (provider) {
        ExternalFavoriteProvider.X.id -> when (mode) {
            ContentTransportMode.API -> xFavoritesApiConfigJson(existingConfigJson, generation)
            ContentTransportMode.RSS -> xFavoritesRssConfigJson(existingConfigJson, generation)
        }
        ExternalFavoriteProvider.GITHUB.id -> when (mode) {
            ContentTransportMode.API -> gitHubStarsApiConfigJson(existingConfigJson, generation)
            ContentTransportMode.RSS -> gitHubStarsRssConfigJson(existingConfigJson, generation)
        }
        else -> existingConfigJson
    }
}
