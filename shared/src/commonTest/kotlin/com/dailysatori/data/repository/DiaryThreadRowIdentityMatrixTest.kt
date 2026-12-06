package com.dailysatori.data.repository

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import com.dailysatori.shared.db.DailySatoriDatabase
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 2b4cf0b2 shared-layer contract matrix (row identity, snapshot membership, monotonic root time).
 *
 * The production repository is the only writer: every case goes through [DiaryThreadRepository] or the
 * generated queries the repository itself uses, on the real schema in an in-memory SQLite database, so the
 * oracles are the exact SQL contracts instead of observations of the same call under test.
 *
 * Covered here: record to root mapping (rootIdsByRecord/rootId), per-root snapshot membership while several
 * roots exist, cross-root source isolation, empty-reply cleanup, revision-gated summary writes, and the
 * root updated_at rule MAX(written timestamp, previous + 1) for root and child content writes.
 * Not covered (still scenario/fixture-only, not claimed): attachment safety/grouping UI, schema migration,
 * recording lifecycle, summary generation and any real AI path.
 */
class DiaryThreadRowIdentityMatrixTest {
    @Test
    fun everyRootAndReplyKeepsItsRowIdentityAndSnapshotMembership() = withThreads { fixture ->
        val replyCounts = listOf(0, 1, 3)
        val roots = replyCounts.map { count ->
            val root = fixture.createRoot("主日记-" + count)
            val replies = List(count) { index -> fixture.reply(root, "续写-" + count + "-" + index) }
            root to replies
        }
        // Row identity: every record maps to exactly one root, and nothing else is in the table.
        assertEquals(
            roots.flatMap { (root, replies) -> listOf(root to root) + replies.map { it to root } }.toMap(),
            fixture.threads.rootIdsByRecord(),
        )
        for ((root, replies) in roots) {
            assertEquals(root, fixture.threads.rootId(root))
            replies.forEach { reply -> assertEquals(root, fixture.threads.rootId(reply)) }
            assertEquals(
                listOf(root) + replies,
                requireNotNull(fixture.threads.getSnapshot(root)).entries.map { it.id },
                "the snapshot of root " + root + " holds only its own entries in insertion order",
            )
            replies.forEach { reply ->
                assertNull(fixture.threads.getSnapshot(reply), "a reply is never a snapshot root")
                assertNull(fixture.threads.getSource(reply), "a reply is never a source root")
            }
        }

        // Cross-root source isolation: each rendered thread contains only its own text.
        val sources = fixture.threads.sources().associateBy { it.rootId }
        assertEquals(roots.map { it.first }.toSet(), sources.keys)
        for ((index, pair) in roots.withIndex()) {
            val (root, replies) = pair
            val content = requireNotNull(sources[root]).content
            assertTrue(content.contains("主日记-" + replyCounts[index]))
            replies.forEach { reply -> assertTrue(content.contains("续写-" + replyCounts[index] + "-")) }
            for ((otherIndex, _) in roots.withIndex()) {
                if (otherIndex == index) continue
                // Rows ids are small numbers and the rendered text carries "#id", so isolation is checked on text.
                assertFalse(content.contains("主日记-" + replyCounts[otherIndex]))
                assertFalse(content.contains("续写-" + replyCounts[otherIndex] + "-"))
            }
        }

        // Empty-reply cleanup removes exactly that row and keeps the other roots untouched.
        val (rootA, _) = roots.first()
        val (rootB, repliesB) = roots[1]
        val emptyReply = fixture.reply(rootA, "")
        val beforeCleanup = fixture.threads.rootIdsByRecord()
        val rootBBefore = requireNotNull(fixture.threads.getSnapshot(rootB))
        assertTrue(fixture.threads.discardEmptyReply(emptyReply))
        assertEquals(beforeCleanup - emptyReply, fixture.threads.rootIdsByRecord())
        assertFalse(fixture.threads.rootIdsByRecord().containsKey(emptyReply))
        assertEquals(rootBBefore.entries.map { it.id }, requireNotNull(fixture.threads.getSnapshot(rootB)).entries.map { it.id })
        assertEquals(repliesB, requireNotNull(fixture.threads.getSnapshot(rootB)).entries.drop(1).map { it.id })
        assertFalse(fixture.threads.discardEmptyReply(repliesB.first()), "a reply with text is never discarded")
        assertTrue(fixture.threads.rootIdsByRecord().containsKey(repliesB.first()))

        // Revision-gated summary writes stay bound to one root and one revision.
        val revisionA = requireNotNull(fixture.threads.getSnapshot(rootA)).revision
        assertTrue(fixture.threads.commitSummary(rootA, revisionA, "A 的汇总"))
        assertEquals("A 的汇总", requireNotNull(fixture.threads.getSnapshot(rootA)).summary!!.text)
        assertNull(requireNotNull(fixture.threads.getSnapshot(rootB)).summary, "a summary never leaks to another root")
        fixture.reply(rootA, "推进版本")
        assertFalse(fixture.threads.commitSummary(rootA, revisionA, "过期汇总"))
        assertEquals("A 的汇总", requireNotNull(fixture.threads.getSnapshot(rootA)).summary!!.text)
    }

    @Test
    fun rootUpdatedAtFollowsTheMaxRuleForEveryRootAndChildWrite() = withThreads { fixture ->
        val root = fixture.createRoot("原始")
        fun rootUpdatedAt(): Long = requireNotNull(fixture.diaries.getById(root)).updated_at

        // Bounded matrix: write kind x written timestamp relative to the current root timestamp.
        for (kind in listOf("root", "child")) {
            for (delta in listOf(-10L, 0L, 10L, 1_000L)) {
                val before = rootUpdatedAt()
                if (kind == "root") {
                    val written = before + delta
                    fixture.db.dailySatoriQueries.updateDiary("主日记-" + delta, null, written, root)
                    assertEquals(maxOf(written, before + 1), rootUpdatedAt(), "root write rule at delta " + delta)
                } else {
                    val reply = fixture.reply(root, "续写-" + delta)
                    val afterInsert = rootUpdatedAt()
                    assertTrue(afterInsert >= before + 1, "inserting a reply only moves the root time forward")
                    val written = afterInsert + delta
                    fixture.db.dailySatoriQueries.updateDiary("续写正文-" + delta, null, written, reply)
                    assertEquals(
                        maxOf(written, afterInsert + 1),
                        rootUpdatedAt(),
                        "an older child write never rewinds the root time at delta " + delta,
                    )
                }
            }
        }
    }

    private fun withThreads(block: (Fixture) -> Unit) {
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        try {
            driver.execute(null, "PRAGMA foreign_keys=ON", 0)
            DailySatoriDatabase.Schema.create(driver)
            val db = DailySatoriDatabase(driver)
            block(
                Fixture(
                    db = db,
                    diaries = DiaryRepository(db, driver),
                    threads = DiaryThreadRepository(db, driver),
                ),
            )
        } finally {
            driver.close()
        }
    }

    private data class Fixture(
        val db: DailySatoriDatabase,
        val diaries: DiaryRepository,
        val threads: DiaryThreadRepository,
    ) {
        fun createRoot(content: String): Long = runBlocking { diaries.create(content = content) }
        fun reply(rootId: Long, content: String): Long = runBlocking { threads.createReply(rootId, content) }
    }
}
