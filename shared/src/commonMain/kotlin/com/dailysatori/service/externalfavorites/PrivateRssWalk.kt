package com.dailysatori.service.externalfavorites

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/** One document of a private subscription: its items in feed order and the next document the feed declared. */
internal data class RssDocumentPage(
    val items: List<ExternalFavoriteItemDraft>,
    val nextDocument: String?,
)

/** Reads exactly one declared document. Failures (auth, rate limit, format) propagate to the walk owner. */
internal fun interface RssDocumentReader {
    suspend fun read(document: String): RssDocumentPage
}

/**
 * Credential-free position of one private subscription. Only fingerprints and a stable item id are
 * stored, so a subscription address that carries a token never reaches the ordinary configuration.
 */
internal data class RssWalkCheckpoint(
    /** Fingerprint of the entry address this checkpoint belongs to; a changed subscription drops it. */
    val entryFingerprint: String,
    /** Fingerprint of the document that is still pending, or null when the declared chain was completed. */
    val pendingDocument: String? = null,
    /** Stable id of the last item already stored inside that pending document. */
    val afterItem: String? = null,
    val complete: Boolean = false,
)

/** Reads and writes the credential-free checkpoint of one source. */
internal interface RssWalkCheckpointStore {
    fun read(): RssWalkCheckpoint?
    fun write(checkpoint: RssWalkCheckpoint)

    object Disabled : RssWalkCheckpointStore {
        override fun read(): RssWalkCheckpoint? = null
        override fun write(checkpoint: RssWalkCheckpoint) = Unit
    }
}

internal data class RssWalkProgress(
    val documents: Int,
    val items: Int,
    val added: Int,
    val complete: Boolean,
)

internal data class RssWalkOutcome(
    val itemsSeen: Int,
    val itemsAdded: Int,
    val itemsChanged: Int,
    val documentsRead: Int,
    val complete: Boolean,
    val stoppedAtBudget: Boolean,
)

/**
 * Traversal of one private RSS subscription, and the single owner of its state.
 *
 * A document is read first, then its still-missing items are stored, and only after that does the walk
 * advance to the next declared document. A budget stop inside a document is remembered as a
 * credential-free checkpoint (document fingerprint plus the last stored item), so the next run resumes
 * exactly there instead of replaying the entry document and hoping the tail is reached again. The
 * entry fingerprint is the initial visited member, and a document is only marked visited once it was
 * actually read, so a feed that declares a cycle back to the entry is never read twice.
 */
internal class PrivateRssWalk(
    private val reader: RssDocumentReader,
    private val entryUrl: String,
    private val maxItems: Int,
    private val maxDocuments: Int,
    private val checkpoints: RssWalkCheckpointStore = RssWalkCheckpointStore.Disabled,
    /** Stores at most [limit] still-missing items of one document and reports what it actually wrote. */
    private val store: suspend (String, List<ExternalFavoriteItemDraft>, Int) -> RssStoredItems,
    private val fingerprint: (String) -> String = ::sha256Hex,
) {
    suspend fun run(onProgress: suspend (RssWalkProgress) -> Unit = {}): RssWalkOutcome {
        val entryFingerprint = fingerprint(entryUrl)
        val stored = checkpoints.read()?.takeIf { it.entryFingerprint == entryFingerprint }
        val pendingFingerprint = stored?.pendingDocument
        // Read the genuinely pending document first: the entry when nothing is pending, otherwise the
        // declared document the checkpoint points at (found again by walking the chain, never guessed).
        var document = pendingFingerprint
            ?.takeIf { it != entryFingerprint }
            ?.let { pending -> resolve(entryUrl, pending) }
            ?: entryUrl
        // The recorded anchor of the pending page is informational only. A page can change between runs,
        // so it is always re-processed from its start and deduplicated by the items already stored: an
        // item added before the old anchor is written, an unchanged item costs no budget.
        var afterItem = stored?.afterItem

        var documentsRead = 0
        var itemsSeen = 0
        var itemsAdded = 0
        var itemsChanged = 0
        // The entry is the initial visited member: a declared relation back to it is a cycle, not work.
        val visited = mutableSetOf(entryFingerprint)

        suspend fun report(complete: Boolean) =
            onProgress(RssWalkProgress(documentsRead, itemsSeen, itemsAdded, complete))

        suspend fun finish(complete: Boolean, atBudget: Boolean): RssWalkOutcome {
            report(complete)
            return RssWalkOutcome(itemsSeen, itemsAdded, itemsChanged, documentsRead, complete, atBudget)
        }

        while (documentsRead < maxDocuments) {
            // The user's item limit already reached: the pending document stays recorded for next run.
            if (itemsSeen >= maxItems && documentsRead > 0) break
            val documentFingerprint = fingerprint(document)
            // The pending document is read once; a document of this run already read ends the walk.
            if (documentsRead > 0 && documentFingerprint in visited) break
            // Recorded before the read, so a failed or cancelled page stays the pending one.
            checkpoints.write(RssWalkCheckpoint(entryFingerprint, documentFingerprint, afterItem))
            val page = reader.read(document)
            documentsRead += 1
            visited += documentFingerprint

            val remaining = (maxItems - itemsSeen).coerceAtLeast(0)
            val storedPage = if (remaining > 0 && page.items.isNotEmpty()) {
                store(document, page.items, remaining)
            } else {
                RssStoredItems(written = 0)
            }
            itemsSeen += storedPage.written
            itemsAdded += storedPage.added
            itemsChanged += storedPage.changed
            afterItem = storedPage.lastWrittenId ?: afterItem
            if (storedPage.stoppedAtLimit) {
                // The user's per-run item limit is a hard limit: this very page stays pending, and the
                // next run re-processes it from the start, so nothing of the page is ever dropped.
                checkpoints.write(
                    RssWalkCheckpoint(
                        entryFingerprint = entryFingerprint,
                        pendingDocument = documentFingerprint,
                        afterItem = afterItem,
                    ),
                )
                return finish(complete = false, atBudget = true)
            }

            val next = page.nextDocument
            if (next == null) {
                checkpoints.write(RssWalkCheckpoint(entryFingerprint, pendingDocument = null, complete = true))
                return finish(complete = true, atBudget = false)
            }
            // Advance only now that this document's items are stored.
            document = next
            checkpoints.write(RssWalkCheckpoint(entryFingerprint, fingerprint(next), afterItem = null))
            report(complete = false)
        }

        return finish(complete = false, atBudget = true)
    }

    /**
     * Walks the declared chain from the entry until the fingerprint of the pending document matches.
     * Nothing is stored here: the documents before it were stored by the run that recorded the
     * checkpoint. A chain that no longer contains it (the feed changed) restarts from the entry.
     */
    private suspend fun resolve(from: String, targetFingerprint: String): String? {
        var document = from
        val seen = mutableSetOf<String>()
        var steps = 0
        while (steps < maxDocuments && seen.add(fingerprint(document))) {
            if (fingerprint(document) == targetFingerprint) return document
            val page = try {
                reader.read(document)
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (lost: com.dailysatori.service.contentsource.SyncOwnership.Lost) {
                // Losing the source is not a chain miss: never swallow it and never retry the walk.
                throw lost
            } catch (_: Exception) {
                return null
            }
            document = page.nextDocument ?: return null
            steps += 1
        }
        return null
    }
}

/** What storing one document's items actually wrote. */
internal data class RssStoredItems(
    /**
     * Items that had to be written. An item already saved and unchanged is only marked as seen, so a
     * re-read chain never consumes the user's per-run budget and cannot starve missing items.
     */
    val written: Int,
    val added: Int = 0,
    val changed: Int = 0,
    /** True when the store stopped at the item limit while items of the page were still unprocessed. */
    val stoppedAtLimit: Boolean = false,
    /** Stable id of the last item this store actually wrote, used as the page's progress anchor. */
    val lastWrittenId: String? = null,
)

/** Config key of the credential-free checkpoint. It never holds an address, query or credential. */
internal const val CONFIG_RSS_WALK = "rss_walk"

internal fun readRssWalkCheckpoint(configJson: String, entryFingerprint: String): RssWalkCheckpoint? {
    val root = runCatching { Json.parseToJsonElement(configJson).jsonObject }.getOrNull() ?: return null
    val walk = root[CONFIG_RSS_WALK]?.let { runCatching { it.jsonObject }.getOrNull() } ?: return null
    val entry = walk["entry"]?.jsonPrimitive?.contentOrNull?.takeIf { it == entryFingerprint } ?: return null
    return RssWalkCheckpoint(
        entryFingerprint = entry,
        pendingDocument = walk["document"]?.jsonPrimitive?.contentOrNull?.takeIf(String::isNotBlank),
        afterItem = walk["after"]?.jsonPrimitive?.contentOrNull?.takeIf(String::isNotBlank),
        complete = walk["complete"]?.jsonPrimitive?.booleanOrNull ?: false,
    )
}

internal fun renderRssWalkCheckpoint(configJson: String, checkpoint: RssWalkCheckpoint?): String {
    val existing = runCatching { Json.parseToJsonElement(configJson).jsonObject }.getOrNull()
    return buildJsonObject {
        existing?.forEach { (key, value) ->
            // A transport switch or an older build may have left a plaintext address; it is dropped here.
            if (key != CONFIG_RSS_WALK && key !in LEGACY_PLAINTEXT_RSS_KEYS) put(key, value)
        }
        if (checkpoint != null) {
            put(CONFIG_RSS_WALK, buildJsonObject {
                put("entry", JsonPrimitive(checkpoint.entryFingerprint))
                checkpoint.pendingDocument?.let { put("document", JsonPrimitive(it)) }
                checkpoint.afterItem?.let { put("after", JsonPrimitive(it)) }
                put("complete", JsonPrimitive(checkpoint.complete))
            })
        }
    }.toString()
}

/** Keys earlier builds wrote with a full private address; they are removed on every checkpoint write. */
private val LEGACY_PLAINTEXT_RSS_KEYS = setOf("rss_resume_url")
