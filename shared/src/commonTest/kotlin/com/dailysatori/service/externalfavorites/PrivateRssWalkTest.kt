package com.dailysatori.service.externalfavorites

import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Rules of the private-RSS document walk, exercised without HTTP or a database: the pending document is
 * read first, a document's items are stored before the walk advances, the user's item budget is a hard
 * limit remembered by a stable anchor, failures keep their document, a cycle back to the entry is never
 * re-read, and the checkpoint never contains the subscription address or its token.
 */
class PrivateRssWalkTest {

    @Test
    fun threeDocumentsOfOneHundredFiftyHundredAndOneItemsAreOneRunOfTwoHundredFiftyOne() = runBlocking {
        val reader = FakeReader(
            mapOf(
                ENTRY to page(0 until 150, next = PAGE_2),
                PAGE_2 to page(150 until 250, next = PAGE_3),
                PAGE_3 to page(250 until 251),
            ),
        )
        val stored = mutableListOf<String>()

        val outcome = walk(reader, budget = 5000, stored = stored).run()

        assertEquals(251, outcome.itemsSeen)
        assertEquals(listOf(ENTRY, PAGE_2, PAGE_3), reader.reads, "each document is read once, in order")
        assertEquals((0 until 251).map(::itemId), stored, "no item of any page is lost")
        assertTrue(outcome.complete)
    }

    @Test
    fun aTwoHundredItemBudgetFillsTheRemainderNextRunWithoutStarving() = runBlocking {
        val reader = FakeReader(
            mapOf(
                ENTRY to page(0 until 150, next = PAGE_2),
                PAGE_2 to page(150 until 250, next = PAGE_3),
                PAGE_3 to page(250 until 251),
            ),
        )
        val checkpoints = MemoryCheckpoints()
        val first = mutableListOf<String>()

        val firstRun = walk(reader, budget = 200, stored = first, checkpoints = checkpoints).run()

        assertEquals(200, firstRun.itemsSeen)
        assertEquals((0 until 200).map(::itemId), first, "the hard item limit stops inside the second document")
        assertFalse(firstRun.complete)
        val checkpoint = checkpoints.current()
        assertEquals(fingerprint(PAGE_2), checkpoint?.pendingDocument)
        assertEquals(itemId(199), checkpoint?.afterItem, "the anchor is the last stored item")

        val second = mutableListOf<String>()
        // The second run reads the pending page from its start and deduplicates by the stored items.
        val library = (0 until 200).map(::itemId).toMutableSet()
        val secondRun = walkWithLibrary(
            mapOf(
                ENTRY to page(0 until 150, next = PAGE_2),
                PAGE_2 to page(150 until 250, next = PAGE_3),
                PAGE_3 to page(250 until 251),
            ),
            budget = 200, library = library, checkpoints = checkpoints, written = second,
        ).run()

        assertEquals(51, secondRun.itemsSeen, "the next run continues exactly where the limit stopped")
        assertEquals((200 until 251).map(::itemId), second, "no item is stored twice and none starves")
        assertTrue(secondRun.complete)
    }

    @Test
    fun aFailedDocumentStaysPendingAndIsRetriedFirst() = runBlocking {
        val documents = mapOf(
            ENTRY to page(0 until 2, next = PAGE_2),
            PAGE_2 to page(2 until 4, next = PAGE_3),
            PAGE_3 to page(4 until 5),
        )
        val failing = FakeReader(documents, failOn = PAGE_2)
        val checkpoints = MemoryCheckpoints()

        assertFailsWith<IllegalStateException> {
            walk(failing, budget = 5000, stored = mutableListOf(), checkpoints = checkpoints).run()
        }
        assertEquals(fingerprint(PAGE_2), checkpoints.current()?.pendingDocument, "the failed page is kept")

        val reader = FakeReader(documents)
        val stored = mutableListOf<String>()
        val outcome = walk(reader, budget = 5000, stored = stored, checkpoints = checkpoints).run()

        assertEquals(listOf(2, 3, 4).map(::itemId), stored, "only the failed page and its successors are re-read")
        assertEquals(PAGE_2, reader.reads.last { it != ENTRY } .let { reader.reads[1] }, "resume reaches the failed page")
        assertTrue(outcome.complete)
    }

    @Test
    fun aCycleBackToTheEntryNeverReadsTheEntryTwice() = runBlocking {
        val reader = FakeReader(
            mapOf(
                ENTRY to page(0 until 1, next = PAGE_2),
                PAGE_2 to page(1 until 2, next = ENTRY),
            ),
        )

        val outcome = walk(reader, budget = 5000, stored = mutableListOf()).run()

        assertEquals(listOf(ENTRY, PAGE_2), reader.reads)
        assertEquals(2, outcome.itemsSeen)
        assertFalse(outcome.complete, "a cycle ends the walk without claiming the chain finished")
    }

    @Test
    fun theCheckpointKeepsNoAddressAndNoCredential() {
        val entryFingerprint = fingerprint(ENTRY)
        val checkpoint = RssWalkCheckpoint(
            entryFingerprint = entryFingerprint,
            pendingDocument = fingerprint(PAGE_2),
            afterItem = itemId(7),
        )

        val rendered = renderRssWalkCheckpoint("""{"transport":"rss"}""", checkpoint)

        assertFalse(rendered.contains("secret-token"), "the token never reaches the configuration")
        assertFalse(rendered.contains("private.example"), "the address never reaches the configuration")
        assertEquals(checkpoint, readRssWalkCheckpoint(rendered, entryFingerprint), "it round-trips")
        assertNull(
            readRssWalkCheckpoint(rendered, fingerprint("https://other.example/feed.xml")),
            "a changed subscription drops the checkpoint",
        )

        val withLegacyPlaintext = """{"rss_resume_url":"https://private.example/feed.xml?token=secret-token"}"""
        val cleaned = renderRssWalkCheckpoint(withLegacyPlaintext, checkpoint)
        assertFalse(cleaned.contains("secret-token"), "a plaintext address of an older build is dropped")
    }

    @Test
    fun aChangedPendingPageStillWritesItemsThatAreMissingFromTheLibrary() = runBlocking {
        val documents = mapOf(
            ENTRY to page(0 until 150, next = PAGE_2),
            PAGE_2 to page(150 until 250, next = PAGE_3),
            PAGE_3 to page(250 until 251),
        )
        val checkpoints = MemoryCheckpoints()
        val library = mutableSetOf<String>()
        val first = mutableListOf<String>()

        val firstRun = walkWithLibrary(documents, budget = 200, library = library, checkpoints = checkpoints, written = first).run()
        assertEquals(200, firstRun.itemsSeen)
        assertEquals((0 until 200).map(::itemId), first)

        // The library loses the first 50 items of the pending page, while the rest of that page and its
        // tail were never read. The next run must restore what is missing instead of assuming that
        // "everything before the recorded anchor is already known".
        (150 until 200).forEach { library -= itemId(it) }
        val second = mutableListOf<String>()

        val secondRun = walkWithLibrary(documents, budget = 200, library = library, checkpoints = checkpoints, written = second).run()

        assertEquals(251, library.size, "the restored front and the unread tail are both written")
        assertEquals(101, secondRun.itemsSeen, "only the items that had to be written consume the budget")
        assertTrue(second.contains(itemId(150)) && second.contains(itemId(199)), "the deleted front comes back")
        assertTrue(second.contains(itemId(200)) && second.contains(itemId(250)), "the unread tail is not starved")
        assertTrue(secondRun.complete)
    }

    @Test
    fun aChangedItemBeforeTheRecordedAnchorIsWrittenAgain() = runBlocking {
        val documents = mapOf(
            ENTRY to page(0 until 150, next = PAGE_2),
            PAGE_2 to page(150 until 250, next = PAGE_3),
            PAGE_3 to page(250 until 251),
        )
        val checkpoints = MemoryCheckpoints()
        // Everything is already stored; only the revised item has to be written again.
        val library = (0 until 251).map(::itemId).toMutableSet()
        walkWithLibrary(documents, budget = 200, library = library, checkpoints = checkpoints).run()

        // The publisher revised one item that sits before the anchor; an unchanged item stays untouched.
        val rewritten = mutableListOf<String>()
        val outcome = walkWithLibrary(
            documents, budget = 200, library = library, checkpoints = checkpoints,
            changed = setOf(itemId(160)), written = rewritten,
        ).run()

        assertEquals(listOf(itemId(160)), rewritten, "a changed item before the anchor is not silently skipped")
        assertEquals(1, outcome.itemsSeen)
    }

    /** Store backed by a library of already saved items; only missing or changed ids are written. */
    private fun walkWithLibrary(
        documents: Map<String, RssDocumentPage>,
        budget: Int,
        library: MutableSet<String>,
        checkpoints: RssWalkCheckpointStore,
        changed: Set<String> = emptySet(),
        written: MutableList<String> = mutableListOf(),
    ) = PrivateRssWalk(
        reader = FakeReader(documents),
        entryUrl = ENTRY,
        maxItems = budget,
        maxDocuments = 400,
        checkpoints = checkpoints,
        store = { _, items, limit ->
            var count = 0
            var last: String? = null
            var stopped = false
            for (item in items) {
                val needsWrite = item.externalId !in library || item.externalId in changed
                if (!needsWrite) continue
                if (count >= limit) {
                    stopped = true
                    break
                }
                library += item.externalId
                written += item.externalId
                count++
                last = item.externalId
            }
            RssStoredItems(written = count, stoppedAtLimit = stopped, lastWrittenId = last)
        },
    )

    private fun walk(
        reader: RssDocumentReader,
        budget: Int,
        stored: MutableList<String>,
        checkpoints: RssWalkCheckpointStore = MemoryCheckpoints(),
        maxDocuments: Int = 400,
    ) = PrivateRssWalk(
        reader = reader,
        entryUrl = ENTRY,
        maxItems = budget,
        maxDocuments = maxDocuments,
        checkpoints = checkpoints,
        store = { _, items, limit ->
            var written = 0
            var last: String? = null
            var stopped = false
            for (item in items) {
                if (written >= limit) {
                    stopped = true
                    break
                }
                stored += item.externalId
                written++
                last = item.externalId
            }
            RssStoredItems(written = written, stoppedAtLimit = stopped, lastWrittenId = last)
        },
    )

    private class FakeReader(
        private val documents: Map<String, RssDocumentPage>,
        private val failOn: String? = null,
    ) : RssDocumentReader {
        val reads = mutableListOf<String>()
        override suspend fun read(document: String): RssDocumentPage {
            reads += document
            if (document == failOn) throw IllegalStateException("rate limited")
            return documents[document] ?: error("unknown document $document")
        }
    }

    private class MemoryCheckpoints : RssWalkCheckpointStore {
        private var value: RssWalkCheckpoint? = null
        fun current(): RssWalkCheckpoint? = value
        override fun read(): RssWalkCheckpoint? = value
        override fun write(checkpoint: RssWalkCheckpoint) {
            value = checkpoint
        }
    }

    private companion object {
        const val ENTRY = "https://private.example/feed.xml?token=secret-token"
        const val PAGE_2 = "https://private.example/feed.xml?token=secret-token&page=2"
        const val PAGE_3 = "https://private.example/feed.xml?token=secret-token&page=3"

        fun itemId(index: Int): String = "9000$index"

        fun page(range: IntRange, next: String? = null): RssDocumentPage = RssDocumentPage(
            items = range.map { index ->
                ExternalFavoriteItemDraft(
                    provider = ExternalFavoriteProvider.X.id,
                    externalId = itemId(index),
                    canonicalUrl = "https://x.com/daily/status/" + itemId(index),
                    title = "Post " + index,
                    text = "Body " + index,
                    authorName = "daily",
                    sourceCreatedAt = 1_700_000_000_000L + index,
                    favoritedAt = null,
                    normalizedJson = """{"canonical_tweet_url":"https://x.com/daily/status/""" + itemId(index) + """"}""",
                    contentHash = "content-" + index,
                    aiInputHash = "ai-" + index,
                )
            },
            nextDocument = next,
        )

        fun fingerprint(url: String): String = sha256Hex(url)
    }
}
