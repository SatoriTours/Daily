package com.dailysatori.service.assistant

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import com.dailysatori.shared.db.DailySatoriDatabase
import kotlinx.coroutines.*
import org.junit.Assume.assumeTrue
import java.io.File
import kotlin.io.path.createTempDirectory
import kotlin.test.*

class AssistantBgeNativeTest {
    @Test fun missingAndIncorrectFilesLeaveIndexUntouched() = runBlocking<Unit> {
        val root = createTempDirectory().toFile()
        try {
            JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { driver ->
                DailySatoriDatabase.Schema.create(driver)
                assertNull(AndroidVectorPilot.verified(driver, root))
                File(root, "tokenizer.json").writeBytes(ByteArray(439125))
                assertNull(AndroidVectorPilot.verified(driver, root))
                assertEquals("0", AssistantStore(driver).text("SELECT count(*) FROM assistant_vector_owner"))
            }
        } finally { root.deleteRecursively() }
    }

    @Test fun tokenizerPreservesPinnedQueryPrefixAndMixedInputs() {
        assumeTrue(System.getenv("DAILY_VECTOR_PILOT") == "1")
        val dir = File(requireNotNull(System.getenv("DAILY_VECTOR_DIR")))
        val tokens = ChinesePieces(File(dir, "vocab.txt").readBytes())
        val prefix = longArrayOf(711, 6821, 702, 1368, 2094, 4495, 2768, 6134, 4850, 809, 4500, 754, 3466, 5164, 4685, 1068, 3152, 4995, 8038)
        val examples = listOf("🪴𠀀 室内，125.5！", " Qaz hello12World3！\n旧书A。", "灯光\t需要调暗；a_b c\r\n",
            "合同签字率提高3个百分点", "1号—2号和《设备》", "a".repeat(220))
        val expected = listOf(
            longArrayOf(100, 100, 2147, 1079, 8024, 8752, 119, 126, 8013),
            longArrayOf(100, 100, 8013, 3191, 741, 100, 511),
            longArrayOf(4128, 1045, 7444, 6206, 6444, 3266, 8039, 143, 142, 144, 145),
            longArrayOf(1394, 1398, 5041, 2099, 4372, 2990, 7770, 124, 702, 4636, 1146, 4157),
            longArrayOf(122, 1384, 100, 123, 1384, 1469, 517, 6392, 1906, 518),
            longArrayOf(100),
        )
        examples.zip(expected).forEach { (text, ids) ->
            assertContentEquals(longArrayOf(101) + ids + 102L, tokens.tokens(text))
            assertContentEquals(longArrayOf(101) + prefix + ids + 102L, tokens.tokens(text, true))
        }
    }

    @Test fun pinnedPiecesAndAllocationBudget() {
        assumeTrue(System.getenv("DAILY_VECTOR_PILOT") == "1")
        val bytes = File(requireNotNull(System.getenv("DAILY_VECTOR_DIR")), "vocab.txt").readBytes()
        val ids = bytes.decodeToString().trimEnd('\n').split('\n').withIndex().associate { it.value to it.index.toLong() }
        val bean = java.lang.management.ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean
        val start = bean.currentThreadAllocatedBytes
        val tokenizer = ChinesePieces(bytes)
        val allocated = bean.currentThreadAllocatedBytes - start
        println("PILOT pieces allocated=$allocated entries=${ids.size}")
        fun expected(word: String): List<Long> {
            ids[word]?.let { return listOf(it) }
            if (word.length > 100) return listOf(100L)
            val out = mutableListOf<Long>()
            var at = 0
            while (at < word.length) {
                val prefix = if (at == 0) "" else "##"
                val end = (word.length downTo at + 1).firstOrNull { prefix + word.substring(at, it) in ids }
                    ?: return listOf(100L)
                out += ids.getValue(prefix + word.substring(at, end))
                at = end
            }
            return out
        }
        for (c in Char.MIN_VALUE..Char.MAX_VALUE) {
            val input = c.toString()
            val want = if (c == ' ' || c in '\t'..'\r') longArrayOf(101,102)
                else longArrayOf(101, ids[input] ?: 100L, 102)
            assertContentEquals(want, tokenizer.tokens(input))
        }
        for ((piece,id) in ids) {
            if (piece.length == 2 && piece.first().isHighSurrogate())
                assertContentEquals(longArrayOf(101,id,102), tokenizer.tokens(piece))
            val raw = piece.removePrefix("##")
            if (raw.isEmpty() || !raw.all { it.code < 128 && it.isLetterOrDigit() }) continue
            for (input in listOf(raw, "a$raw", raw + "z9")) {
                assertContentEquals(longArrayOf(101) + expected(input).toLongArray() + 102L, tokenizer.tokens(input))
            }
        }
        for (query in listOf(true,false)) {
            val limit = 512 - tokenizer.tokens("", query).size
            assertEquals(512, tokenizer.tokens("中".repeat(limit), query).size)
            assertFailsWith<IllegalArgumentException> { tokenizer.tokens("中".repeat(limit + 1), query) }
            assertEquals(512, tokenizer.tokens("中".repeat(limit-1) + "🪴", query).size)
            assertFailsWith<IllegalArgumentException> { tokenizer.tokens("中".repeat(limit-1) + "1a3zz", query) }
        }
        assertTrue(allocated in 1..1_500_000, "tokenizer allocation: $allocated bytes")
    }

    @Test fun verifiedNativeSessionAndExplicitOwnerLifecycle() = runBlocking<Unit> {
        assumeTrue(System.getenv("DAILY_VECTOR_PILOT") == "1")
        val dir = File(requireNotNull(System.getenv("DAILY_VECTOR_DIR")))
        val tokenizer = ChinesePieces(File(dir, "vocab.txt").readBytes())
        assertEquals(listOf(101L,3189L,6381L,8024L,9022L,8156L,8013L,8604L,110L,511L,102L),
            tokenizer.tokens("日记，1268！123%。").toList())
        assertEquals(listOf(101L,100L,100L,102L), tokenizer.tokens("🪴𠀀").toList())
        PinnedBge(dir).use { assertEquals(512, it.infer("日记", true).size) }
        JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { driver ->
            DailySatoriDatabase.Schema.create(driver)
            val store = AssistantStore(driver)
            store.exec("INSERT INTO diary(id,content,created_at,updated_at) VALUES(1,'玫瑰保鲜🪴𠀀',1,1)")
            val owner = checkNotNull(AndroidVectorPilot.verified(driver, dir, 200))
            try {
                while (owner.maintain() != 0) Unit
                val hit = owner.index.search("插花").single()
                assertEquals("玫瑰保鲜🪴𠀀", owner.index.read(hit))
                delay(450)
                val hot = coroutineScope { List(3) { async { owner.index.search("插花").single() } }.awaitAll() }
                assertTrue(hot.all { it.score == hit.score })
                owner.close()
                assertNull(owner.index.read(hit))
                assertTrue(owner.index.search("插花").isEmpty())
                println("PILOT NATIVE dims=512/finite reopened score=${hit.score}")
            } finally { owner.close() }
            val again = checkNotNull(AndroidVectorPilot.verified(driver, dir))
            try { assertEquals("1", again.index.search("插花").single().id) }
            finally { again.close(clear = true) }
            assertEquals("0", store.text("SELECT count(*) FROM assistant_vector_record"))
        }
    }
}
