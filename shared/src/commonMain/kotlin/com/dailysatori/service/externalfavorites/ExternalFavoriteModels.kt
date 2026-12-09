package com.dailysatori.service.externalfavorites

enum class ExternalFavoriteProvider(val id: String) { X("x"), GITHUB("github") }
enum class FavoriteSyncMode { sync, recent, history, full_rescan, retry_failed }
enum class ExternalSourceStatus { idle, syncing, auth_required, auth_check_required, rate_limited, paused, failed, rss_required }
enum class ExternalSourceHealth { healthy, needs_auth, limited, paused, failing, never_synced }
enum class ExternalItemSyncStatus { seen, skipped, stale, deleted_remote_unknown, failed }
enum class ExternalItemImportStatus { not_imported, imported, duplicate_linked, failed }
enum class ExternalItemAiStatus { not_needed, pending, processing, completed, failed }

/**
 * A sync run whose source was removed, disabled or reconfigured while a request was in flight. The run
 * stops without writing items, cursors, queue entries or status for the configuration it no longer owns.
 */
internal class ExternalSourceChangedException : IllegalStateException("external source changed during sync")

data class FavoriteConnectorCapabilities(
    val maxPageSize: Int,
    val defaultBackoffMinutes: Int,
    val maxPagesPerRun: Int,
    val maxItemsPerRun: Int,
    val supportsFolders: Boolean,
    val supportsFavoritedAt: Boolean,
    val supportsWriteBack: Boolean,
    val supportsRefreshToken: Boolean,
)

data class ExternalFavoriteItemDraft(
    val provider: String,
    val externalId: String,
    val canonicalUrl: String?,
    val title: String,
    val text: String,
    val authorName: String,
    val sourceCreatedAt: Long?,
    val favoritedAt: Long?,
    val normalizedJson: String,
    val debugJson: String = "",
    val contentHash: String,
    val aiInputHash: String,
)

data class FavoriteFetchPage(
    val items: List<ExternalFavoriteItemDraft>,
    val nextCursor: String?,
    val rateLimitResetAt: Long? = null,
) {
    val exhausted: Boolean get() = nextCursor == null
}

data class FavoriteSyncProgress(
    val phase: String,
    val pagesSeen: Int,
    val maxPages: Int,
    val itemsSeen: Int,
    val historyComplete: Boolean,
    val addedItems: Int = 0,
    val existingItems: Int = 0,
    val latestComplete: Boolean = false,
)

open class FavoriteProviderException(
    val statusCode: Int,
    message: String,
) : RuntimeException(message)

open class FavoriteAuthException(statusCode: Int, message: String) :
    FavoriteProviderException(statusCode, message)

/** A legacy X source has no private RSS yet; this is a configuration stop, never an official fallback. */
class FavoriteRssRequiredException(message: String) : FavoriteProviderException(428, message)

open class FavoriteRateLimitException(
    statusCode: Int,
    val rateLimitResetAt: Long?,
    message: String,
) : FavoriteProviderException(statusCode, message)

fun sourceHealth(status: String, lastSuccessAt: Long?, lastErrorCode: String): ExternalSourceHealth = when (status) {
    "auth_required", "auth_check_required" -> ExternalSourceHealth.needs_auth
    "rate_limited" -> ExternalSourceHealth.limited
    "paused" -> ExternalSourceHealth.paused
    "failed", "rss_required" -> ExternalSourceHealth.failing
    else -> if (lastSuccessAt == null && lastErrorCode.isBlank()) {
        ExternalSourceHealth.never_synced
    } else {
        ExternalSourceHealth.healthy
    }
}
