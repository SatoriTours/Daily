package com.dailysatori.data.repository

import com.dailysatori.service.externalfavorites.ExternalSourceStatus
import com.dailysatori.service.externalfavorites.FavoriteSyncMode
import com.dailysatori.service.externalfavorites.X_RSS_OLD_CURSOR_KEYS
import com.dailysatori.service.externalfavorites.X_RSS_PROTECTED_CONFIG_KEYS
import com.dailysatori.service.externalfavorites.bumpedPullGenerationConfigJson
import com.dailysatori.service.externalfavorites.usesXRssTransport
import com.dailysatori.shared.db.DailySatoriDatabase
import com.dailysatori.shared.db.External_favorite_source
import app.cash.sqldelight.coroutines.asFlow
import app.cash.sqldelight.coroutines.mapToList
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.datetime.Clock

class ExternalFavoriteSourceRepository(internal val db: DailySatoriDatabase) {

    private val q get() = db.dailySatoriQueries

    fun getAll(): List<External_favorite_source> =
        q.selectExternalFavoriteSources().executeAsList()

    fun observeAll(): Flow<List<External_favorite_source>> =
        q.selectExternalFavoriteSources().asFlow().mapToList(Dispatchers.IO)

    fun observeTabLabels() = q.selectExternalFavoriteTabLabels().observeNewsRows()

    fun getEnabled(): List<External_favorite_source> =
        q.selectEnabledExternalFavoriteSources().executeAsList()

    fun observeEnabled(): Flow<List<External_favorite_source>> =
        q.selectEnabledExternalFavoriteSources().asFlow().mapToList(Dispatchers.IO)

    fun getById(id: Long): External_favorite_source? =
        q.selectExternalFavoriteSourceById(id).executeAsOneOrNull()

    fun getByProviderAccount(provider: String, accountId: String): External_favorite_source? =
        q.selectExternalFavoriteSourceByProviderAccount(provider, accountId).executeAsOneOrNull()

    fun save(
        id: Long? = null,
        provider: String,
        displayName: String,
        accountId: String,
        accountName: String,
        authJson: String,
        enabled: Boolean = true,
        syncIntervalMinutes: Long = 720,
        status: String = ExternalSourceStatus.idle.name,
        configJson: String = "",
        capabilitiesJson: String = "",
    ): Long {
        val now = Clock.System.now().toEpochMilliseconds()
        val enabledValue = if (enabled) 1L else 0L
        val auth = authJson.trim()
        val resolvedId = id ?: q.selectExternalFavoriteSourceByProviderAccount(provider.trim(), accountId.trim())
            .executeAsOneOrNull()
            ?.id
        if (resolvedId == null) {
            q.insertExternalFavoriteSource(
                provider.trim(),
                displayName.trim(),
                accountId.trim(),
                accountName.trim(),
                enabledValue,
                syncIntervalMinutes,
                status,
                auth,
                configJson,
                capabilitiesJson,
                now,
                now,
            )
            return q.selectExternalFavoriteSourceByProviderAccount(provider.trim(), accountId.trim()).executeAsOne().id
        }

        q.transaction {
            val wasRemoved = q.selectExternalFavoriteSourceById(resolvedId).executeAsOneOrNull()
                ?.let { it.removed_at != 0L } == true
            // Explicitly saving this account again is the only thing that brings a removed source back.
            // Sync, upgrades and background work never clear the mark.
            q.restoreExternalFavoriteSource(now, resolvedId)
            val current = q.selectExternalFavoriteSourceById(resolvedId).executeAsOneOrNull()
                ?: return@transaction
            // An RSS row's subscription and retained OAuth are changed only by the dedicated,
            // gated switch. A stale editor snapshot must not rewrite either.
            val safeAuth = if (current.usesXRssTransport()) current.auth_json else auth
            // A revived source advances its pull generation, so an answer still in flight from before the
            // removal can never be written back onto the re-added source.
            val requestedConfig = if (wasRemoved) bumpedPullGenerationConfigJson(configJson) else configJson
            val safeConfig = if (current.usesXRssTransport()) current.config_json else requestedConfig
            q.updateExternalFavoriteSource(
                displayName.trim(),
                accountName.trim(),
                enabledValue,
                syncIntervalMinutes,
                status,
                safeAuth,
                safeConfig,
                capabilitiesJson,
                now,
                resolvedId,
            )
        }
        return resolvedId
    }

    /** Creating one source only, never touching an account that is already stored. */
    sealed interface CreateOnlyResult {
        data class Created(val id: Long) : CreateOnlyResult
        /** The account already exists; the caller must open it instead of overwriting it. */
        data class Existing(val id: Long) : CreateOnlyResult
    }

    /**
     * Adds a public GitHub account as a new source. The account check and the insert share one
     * transaction, so a concurrent add cannot overwrite an existing token/RSS source: an existing row is
     * reported back untouched, with its credentials, address and schedule preserved.
     */
    fun createGithubPublicOnly(
        displayName: String,
        accountId: String,
        accountName: String,
        configJson: String,
    ): CreateOnlyResult {
        val now = Clock.System.now().toEpochMilliseconds()
        return q.transactionWithResult {
            q.selectExternalFavoriteSourceByProviderAccount(
                com.dailysatori.service.externalfavorites.ExternalFavoriteProvider.GITHUB.id,
                accountId.trim(),
            ).executeAsOneOrNull()?.let { existing ->
                return@transactionWithResult CreateOnlyResult.Existing(existing.id)
            }
            q.insertExternalFavoriteSource(
                com.dailysatori.service.externalfavorites.ExternalFavoriteProvider.GITHUB.id,
                displayName.trim(),
                accountId.trim(),
                accountName.trim(),
                1L,
                720L,
                com.dailysatori.service.externalfavorites.ExternalSourceStatus.idle.name,
                "",
                configJson,
                "{}",
                now,
                now,
            )
            CreateOnlyResult.Created(q.lastInsertedRowId().executeAsOne())
        }
    }

    fun delete(id: Long) = q.deleteExternalFavoriteSource(id)

    /**
     * Removes the source from every list and stops its sync. The row stays: its items, cursors and
     * credentials are untouched, so nothing the user collected is deleted.
     */
    fun remove(id: Long) {
        val now = Clock.System.now().toEpochMilliseconds()
        q.removeExternalFavoriteSource(now, now, id)
    }

    /** The display name is only a label; it is never used to identify the account behind it. */
    fun rename(id: Long, displayName: String) {
        val value = displayName.trim().takeIf { it.isNotBlank() } ?: return
        q.renameExternalFavoriteSource(value, Clock.System.now().toEpochMilliseconds(), id)
    }

    fun markPaused(id: Long) {
        q.transaction {
            val source = q.selectExternalFavoriteSourceById(id).executeAsOneOrNull() ?: return@transaction
            q.updateExternalFavoriteSource(
                source.display_name,
                source.account_name,
                source.enabled,
                source.sync_interval_minutes,
                ExternalSourceStatus.paused.name,
                source.auth_json,
                source.config_json,
                source.capabilities_json,
                Clock.System.now().toEpochMilliseconds(),
                id,
            )
        }
    }

    fun updateAuthJson(id: Long, authJson: String) {
        // Every API credential writer (OAuth refresh, bookmark refresh, article fetch) goes through the
        // same constraint: only provider API fields are replaced; this row's RSS subscription stays.
        q.transaction {
            val source = q.selectExternalFavoriteSourceById(id).executeAsOneOrNull() ?: return@transaction
            // An OAuth refresh that completes after a switch must not update the retained credentials
            // of the RSS row. Intentional RSS credential changes use switchToRssTransport.
            if (source.usesXRssTransport()) return@transaction
            // GitHub keeps an RSS subscription too: an API refresh replaces only its API fields.
            val safeAuth = mergeProviderApiAuthJson(source.auth_json, authJson, source.provider)
                ?: return@transaction
            q.updateExternalFavoriteSource(
                source.display_name,
                source.account_name,
                source.enabled,
                source.sync_interval_minutes,
                source.status,
                safeAuth,
                source.config_json,
                source.capabilities_json,
                Clock.System.now().toEpochMilliseconds(),
                id,
            )
        }
    }

    fun updateConfigJson(id: Long, configJson: String) {
        q.transaction {
            val source = q.selectExternalFavoriteSourceById(id).executeAsOneOrNull() ?: return@transaction
            val safeConfig = if (source.usesXRssTransport()) {
                mergeProtectedConfig(source.config_json, configJson)
            } else {
                configJson
            }
            q.updateExternalFavoriteSource(
                source.display_name,
                source.account_name,
                source.enabled,
                source.sync_interval_minutes,
                source.status,
                source.auth_json,
                safeConfig,
                source.capabilities_json,
                Clock.System.now().toEpochMilliseconds(),
                id,
            )
        }
    }

    /**
     * Changes the transport, its non-secret state and its private credential in one row update, so a
     * queued sync can never observe a half-switched source. Saved items/articles are not touched.
     */
    fun switchToRssTransport(id: Long, authJson: String, configJson: String) =
        switchTransport(id, authJson, configJson)

    /** Same atomic row update for any transport change (RSS or API), for every provider. */
    fun switchTransport(id: Long, authJson: String, configJson: String) {
        q.transaction {
            val source = q.selectExternalFavoriteSourceById(id).executeAsOneOrNull() ?: return@transaction
            val now = Clock.System.now().toEpochMilliseconds()
            q.updateExternalFavoriteSource(
                source.display_name,
                source.account_name,
                source.enabled,
                source.sync_interval_minutes,
                ExternalSourceStatus.idle.name,
                authJson.trim(),
                configJson,
                source.capabilities_json,
                now,
                id,
            )
            // A stale auth/provider error from the old transport must not describe the switched source.
            q.updateExternalFavoriteSourceSyncState(
                source.last_sync_started_at,
                source.last_sync_completed_at,
                source.last_success_at,
                source.last_sync_window_started_at,
                source.last_items_seen_count,
                source.last_pages_seen_count,
                "",
                "",
                "",
                ExternalSourceStatus.idle.name,
                source.last_sync_mode,
                source.rate_limit_reset_at,
                now,
                id,
            )
        }
    }


    /**
     * One transaction for a verified authorization: identity (only when a local placeholder is
     * explicitly claimed), credential, transport config and status move together. The row id, its
     * history, cursors and link are untouched, and a failure writes nothing.
     */
    fun applyAuthorization(
        id: Long,
        accountId: String,
        accountName: String,
        authJson: String,
        configJson: String,
        now: Long = Clock.System.now().toEpochMilliseconds(),
    ): Boolean {
        var applied = false
        q.transaction {
            val source = q.selectExternalFavoriteSourceById(id).executeAsOneOrNull() ?: return@transaction
            // The stored row owns its RSS subscription; the incoming document only carries API fields.
            val mergedAuthJson = mergeProviderApiAuthJson(source.auth_json, authJson, source.provider)
                ?: return@transaction
            applied = true
            q.updateExternalFavoriteSourceAuthorization(
                accountId.trim(),
                accountName.trim(),
                mergedAuthJson,
                configJson,
                ExternalSourceStatus.idle.name,
                now,
                id,
            )
            // A stale auth/provider error from the previous transport must not describe the new one.
            q.updateExternalFavoriteSourceSyncState(
                source.last_sync_started_at,
                source.last_sync_completed_at,
                source.last_success_at,
                source.last_sync_window_started_at,
                source.last_items_seen_count,
                source.last_pages_seen_count,
                "",
                "",
                "",
                ExternalSourceStatus.idle.name,
                source.last_sync_mode,
                source.rate_limit_reset_at,
                now,
                id,
            )
        }
        return applied
    }

    fun markAuthCheckRequiredAfterRestore() {
        q.selectExternalFavoriteSources().executeAsList()
            .filter { it.auth_json.isNotBlank() }
            .map { it.id }
            .forEach { sourceId ->
                q.transaction {
                    val current = q.selectExternalFavoriteSourceById(sourceId).executeAsOneOrNull()
                        ?: return@transaction
                    if (current.usesXRssTransport()) return@transaction
                    q.updateExternalFavoriteSource(
                        current.display_name,
                        current.account_name,
                        current.enabled,
                        current.sync_interval_minutes,
                        ExternalSourceStatus.auth_check_required.name,
                        current.auth_json,
                        current.config_json,
                        current.capabilities_json,
                        Clock.System.now().toEpochMilliseconds(),
                        sourceId,
                    )
                }
            }
    }

    fun markSyncStarted(id: Long, mode: String = FavoriteSyncMode.sync.name) {
        val source = q.selectExternalFavoriteSourceById(id).executeAsOneOrNull() ?: return
        q.updateExternalFavoriteSourceSyncState(
            Clock.System.now().toEpochMilliseconds(),
            source.last_sync_completed_at,
            source.last_success_at,
            source.last_sync_window_started_at,
            source.last_items_seen_count,
            source.last_pages_seen_count,
            "",
            "",
            "",
            ExternalSourceStatus.syncing.name,
            mode,
            source.rate_limit_reset_at,
            Clock.System.now().toEpochMilliseconds(),
            id,
        )
    }

    fun markSyncSucceeded(id: Long, itemsSeen: Long, pagesSeen: Long, syncWindowStartedAt: Long? = null) {
        val source = q.selectExternalFavoriteSourceById(id).executeAsOneOrNull() ?: return
        val now = Clock.System.now().toEpochMilliseconds()
        q.updateExternalFavoriteSourceSyncState(
            source.last_sync_started_at,
            now,
            now,
            syncWindowStartedAt ?: source.last_sync_window_started_at,
            itemsSeen,
            pagesSeen,
            "",
            "",
            "",
            ExternalSourceStatus.idle.name,
            source.last_sync_mode,
            null,
            now,
            id,
        )
    }

    fun markSyncCancelled(id: Long) {
        val source = q.selectExternalFavoriteSourceById(id).executeAsOneOrNull() ?: return
        val now = Clock.System.now().toEpochMilliseconds()
        q.updateExternalFavoriteSourceSyncState(
            source.last_sync_started_at,
            now,
            source.last_success_at,
            source.last_sync_window_started_at,
            source.last_items_seen_count,
            source.last_pages_seen_count,
            "",
            "",
            "",
            ExternalSourceStatus.idle.name,
            source.last_sync_mode,
            null,
            now,
            id,
        )
    }

    fun markSyncFailed(
        id: Long,
        code: String,
        message: String,
        status: String = ExternalSourceStatus.failed.name,
        rateLimitResetAt: Long? = null,
    ) {
        val source = q.selectExternalFavoriteSourceById(id).executeAsOneOrNull() ?: return
        val now = Clock.System.now().toEpochMilliseconds()
        q.updateExternalFavoriteSourceSyncState(
            source.last_sync_started_at,
            now,
            source.last_success_at,
            source.last_sync_window_started_at,
            source.last_items_seen_count,
            source.last_pages_seen_count,
            message,
            code,
            message,
            status,
            source.last_sync_mode,
            rateLimitResetAt ?: source.rate_limit_reset_at,
            now,
            id,
        )
    }

}

/** Keeps RSS transport/generation and removes old cursors when a stale config writer lands. */
/**
 * The row's own RSS subscription is authoritative. API credentials are written whole (a superseded
 * access/refresh token is replaced, never merged back), RSS fields are taken only from the stored row,
 * and any RSS field inside the incoming document is ignored: the RSS settings path is their only writer.
 */
private fun mergeProviderApiAuthJson(
    currentAuthJson: String,
    incomingAuthJson: String,
    provider: String,
): String? {
    val rssKeys = when (provider) {
        "x" -> setOf("rss_url", "rss_token")
        "github" -> setOf("github_rss_url", "github_rss_token")
        else -> emptySet()
    }
    if (rssKeys.isEmpty()) return incomingAuthJson.trim()
    val incoming = parseSourceJson(incomingAuthJson) ?: return null
    val current = parseSourceJson(currentAuthJson)
    val merged = linkedMapOf<String, JsonElement>()
    incoming.forEach { (key, value) -> if (key !in rssKeys) merged[key] = value }
    rssKeys.forEach { key -> current?.get(key)?.let { merged[key] = it } }
    return JsonObject(merged).toString()
}

private fun mergeProtectedConfig(currentConfigJson: String, incomingConfigJson: String): String {
    val current = parseSourceJson(currentConfigJson) ?: return currentConfigJson
    val incoming = parseSourceJson(incomingConfigJson) ?: return currentConfigJson
    val merged = incoming.toMutableMap()
    X_RSS_PROTECTED_CONFIG_KEYS.forEach { key ->
        current[key]?.let { merged[key] = it } ?: merged.remove(key)
    }
    X_RSS_OLD_CURSOR_KEYS.forEach(merged::remove)
    return JsonObject(merged).toString()
}

private fun parseSourceJson(value: String): JsonObject? =
    runCatching { Json.parseToJsonElement(value) as? JsonObject }.getOrNull()
