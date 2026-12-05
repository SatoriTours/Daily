package com.dailysatori.data.repository

import com.dailysatori.service.externalfavorites.ExternalSourceStatus
import com.dailysatori.service.externalfavorites.FavoriteSyncMode
import com.dailysatori.service.externalfavorites.X_RSS_OLD_CURSOR_KEYS
import com.dailysatori.service.externalfavorites.X_RSS_PROTECTED_CONFIG_KEYS
import com.dailysatori.service.externalfavorites.usesXRssTransport
import com.dailysatori.shared.db.DailySatoriDatabase
import com.dailysatori.shared.db.External_favorite_source
import app.cash.sqldelight.coroutines.asFlow
import app.cash.sqldelight.coroutines.mapToList
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.datetime.Clock

class ExternalFavoriteSourceRepository(private val db: DailySatoriDatabase) {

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
            val current = q.selectExternalFavoriteSourceById(resolvedId).executeAsOneOrNull()
                ?: return@transaction
            // An RSS row's subscription and retained OAuth are changed only by the dedicated,
            // gated switch. A stale editor snapshot must not rewrite either.
            val safeAuth = if (current.usesXRssTransport()) current.auth_json else auth
            val safeConfig = if (current.usesXRssTransport()) current.config_json else configJson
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

    fun delete(id: Long) = q.deleteExternalFavoriteSource(id)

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
        q.transaction {
            val source = q.selectExternalFavoriteSourceById(id).executeAsOneOrNull() ?: return@transaction
            // An OAuth refresh that completes after a switch must not update the retained credentials
            // of the RSS row. Intentional RSS credential changes use switchToRssTransport.
            if (source.usesXRssTransport()) return@transaction
            val safeAuth = authJson.trim()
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
    fun switchToRssTransport(id: Long, authJson: String, configJson: String) {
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


    fun markAuthCheckRequiredAfterRestore() {
        q.selectExternalFavoriteSources().executeAsList()
            .filter { it.auth_json.isNotBlank() }
            .map { it.id }
            .forEach { sourceId ->
                q.transaction {
                    val current = q.selectExternalFavoriteSourceById(sourceId).executeAsOneOrNull()
                        ?: return@transaction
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
