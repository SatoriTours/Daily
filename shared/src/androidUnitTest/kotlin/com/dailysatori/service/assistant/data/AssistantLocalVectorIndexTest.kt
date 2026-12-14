package com.dailysatori.service.assistant.data

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import app.cash.sqldelight.db.*
import com.dailysatori.service.assistant.AssistantStore
import com.dailysatori.shared.db.DailySatoriDatabase
import kotlinx.coroutines.*
import java.io.File
import kotlin.io.path.createTempDirectory
import kotlin.test.*

class AssistantLocalVectorIndexTest {
    private val model = LocalVectorModel("weights-A", "tokenizer-A", 3, 32, 4)

    private class Encoder : OfflineVectorEncoder {
        val inputs = mutableListOf<String>()
        var during: suspend () -> Unit = {}
        var forced: FloatArray? = null
        var roles = false
        override suspend fun encode(text: String, query: Boolean): FloatArray {
            inputs += text
            during()
            return forced ?: when {
                roles && (text == "防霉" || text == "防潮") -> floatArrayOf(0f, 1f, 0f)
                "玫瑰" in text -> floatArrayOf(2f, 0f, 0f)
                "尾部" in text -> floatArrayOf(0f, 3f, 0f)
                else -> floatArrayOf(0f, 0f, 1f)
            }
        }
    }

    private fun fixture(block: suspend AssistantStore.(Encoder) -> Unit) = runBlocking<Unit> {
        JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { driver ->
            DailySatoriDatabase.Schema.create(driver)
            AssistantStore(driver).block(Encoder())
        }
    }

    private fun AssistantStore.diary(id: Int, body: String) =
        exec("INSERT INTO diary(id,content,created_at,updated_at) VALUES(?,?,?,1)", id, body, id)

    private suspend fun AssistantLocalVectorIndex.finish() {
        repeat(150) { if (maintain(4) == 0) return }
        fail("maintenance did not converge")
    }

    @Test fun disabledDoesNotMirrorWritesOrDisturbKeywordIndex() = fixture { encoder ->
        diary(1, "玫瑰")
        for (table in listOf("owner", "record", "segment"))
            assertEquals("0", text("SELECT count(*) FROM assistant_vector_$table"))
        exec("DELETE FROM assistant_feature_work")
        val index = AssistantLocalVectorIndex.open(connection, model, encoder)
        index.finish()
        assertEquals("玫瑰", index.read(index.search("玫瑰").single()))
        assertEquals("0", text("SELECT count(*) FROM assistant_feature_work"))
        assertEquals("0", text("SELECT count(*) FROM assistant_feature_cursor"))
        val old = AssistantFeatureIndex(connection)
        while (old.processBatch() > 0) Unit
        val before = text("SELECT version||':'||position||':'||ready FROM assistant_feature_work")
        index.finish()
        index.clear()
        assertEquals(before, text("SELECT version||':'||position||':'||ready FROM assistant_feature_work"))
        assertEquals("0", text("SELECT count(*) FROM assistant_vector_segment"))
        assertTrue(index.search("玫瑰").isEmpty())
    }

    @Test fun persistentPartialBuildAndStableOffsets() = runBlocking<Unit> {
        val root = createTempDirectory().toFile()
        val url = "jdbc:sqlite:" + File(root, "index.db").path
        val raw = "甲".repeat(31) + "🪴𠀀" + "陌生字".repeat(80) + "尾部"
        val encoder = Encoder()
        fun open(driver: JdbcSqliteDriver) = AssistantLocalVectorIndex.open(driver, model, encoder)
        try {
            JdbcSqliteDriver(url).use { driver ->
                DailySatoriDatabase.Schema.create(driver)
                AssistantStore(driver).diary(1, raw)
                val index = open(driver)
                assertEquals(1, index.maintain(1))
                assertEquals(1, encoder.inputs.size)
                assertTrue(index.search("尾部").isEmpty())
            }
            JdbcSqliteDriver(url).use { driver ->
                val index = open(driver)
                index.finish()
                val hit = index.search("尾部").single()
                assertTrue(hit.offset > 200)
                assertEquals(raw.substring(hit.offset), index.read(hit))
                assertTrue(encoder.inputs.all { it.encodeToByteArray(throwOnInvalidSequence = true).isNotEmpty() })
                assertEquals(1, encoder.inputs.count { it == "甲".repeat(31) })
            }
            JdbcSqliteDriver(url).use { driver ->
                val index = open(driver)
                encoder.inputs.clear()
                index.finish()
                assertTrue(encoder.inputs.isEmpty())
                assertEquals("content", index.search("尾部").single().field)
            }
        } finally { root.deleteRecursively() }
    }

    @Test fun noHalfWritesWhenCancelledOrEncodingFails() = fixture { encoder ->
        diary(1, "长文".repeat(60))
        val index = AssistantLocalVectorIndex.open(connection, model, encoder)
        encoder.during = { if (encoder.inputs.size == 2) throw CancellationException("stop") }
        assertFailsWith<CancellationException> { index.maintain(4) }
        assertEquals("0", text("SELECT count(*) FROM assistant_vector_segment"))
        encoder.during = { error("offline failure") }
        assertFailsWith<IllegalStateException> { index.maintain() }
        encoder.during = {}
        index.finish()
        assertEquals("1", index.search("长文").single().id)
    }

    @Test fun updateDuringInferenceCannotCommitOldVersionOrConsumeTheNewOne() = fixture { encoder ->
        diary(1, "玫瑰")
        val index = AssistantLocalVectorIndex.open(connection, model, encoder)
        encoder.during = {
            assertNull(connection.currentTransaction())
            exec("UPDATE diary SET content='尾部' WHERE id=1")
            encoder.during = {}
        }
        index.maintain()
        assertTrue(index.search("玫瑰").isEmpty())
        index.finish()
        val hit = index.search("尾部").single()
        assertEquals("尾部", index.read(hit))
        exec("UPDATE diary SET content='第三版' WHERE id=1")
        assertNull(index.read(hit))
        assertTrue(index.search("尾部").isEmpty())
        index.finish()
        assertEquals("第三版", index.read(index.search("第三版").single()))
        exec("DELETE FROM diary WHERE id=1")
        assertTrue(index.search("第三版").isEmpty())
        assertEquals("0", text("SELECT count(*) FROM assistant_vector_segment"))
    }

    @Test fun hiddenRowsDoNotOccupyTopKAndMayReturnAfterPermissionIsRestored() = fixture { encoder ->
        repeat(6) { diary(it + 1, "玫瑰" + "花".repeat(40)) }
        diary(7, "尾部")
        val index = AssistantLocalVectorIndex.open(connection, model, encoder)
        index.finish()
        val hits = index.search("玫瑰", topK = 3)
        assertEquals(listOf("1", "2", "3"), hits.map { it.id })
        assertEquals(3, hits.map { it.id }.distinct().size)
        exec("INSERT INTO assistant_memory_exclusion(source_type,source_id,created_at) SELECT 'diary',id,1 FROM diary WHERE id<=6")
        assertNull(index.read(hits.first()))
        assertEquals("7", index.search("玫瑰", topK = 1).single().id)
        assertTrue(index.search("尾部", setOf("article")).isEmpty())
        exec("DELETE FROM assistant_memory_exclusion")
        index.finish()
        assertEquals(listOf("2", "3"), index.search("玫瑰", setOf("diary"), 2L..3L).map { it.id })
    }

    @Test fun credentialsNeverReachEncoderOrExcerptsEvenAcrossCuts() = fixture { encoder ->
        val marker = "synthetic-token-865312"
        exec("INSERT INTO setting(key,value,created_at,updated_at) VALUES('test_password',?,1,1)", marker)
        diary(1, "甲".repeat(30) + marker + " https://sample.invalid/path?private=secretvalue")
        val index = AssistantLocalVectorIndex.open(connection, model, encoder)
        index.finish()
        assertTrue(encoder.inputs.none { "synthetic" in it || "865312" in it || "secretvalue" in it })
        val n = encoder.inputs.size
        assertTrue(index.search(marker).isEmpty())
        assertEquals(n, encoder.inputs.size)
        val hit = index.search("甲").single()
        exec("UPDATE setting SET value='甲甲' WHERE key='test_password'")
        assertNull(index.read(hit))
    }

    @Test fun ownerChangesAreFencedEvenIfModelReturnsOrBuildIsInFlight() = fixture { encoder ->
        diary(1, "玫瑰")
        fun open(m: LocalVectorModel) = AssistantLocalVectorIndex.open(connection, m, encoder)
        val first = open(model)
        first.finish()
        val hit = first.search("玫瑰").single()
        val second = open(model)
        assertTrue(first.search("玫瑰").isEmpty())
        assertNull(second.read(hit))
        first.clear()
        assertEquals(1, second.search("玫瑰").size)
        for (m in listOf(model.copy(weights = "B"), model.copy(tokenizer = "B"), model.copy(window = 20),
            model.copy(overlap = 1), model.copy(dimension = 4), model)) {
            val current = open(m)
            assertEquals("0", text("SELECT count(*) FROM assistant_vector_segment"))
            if (m.dimension == 3) current.finish()
        }
        assertNull(first.read(hit))
        exec("UPDATE diary SET content='尾部'")
        val stale = open(model)
        encoder.during = { open(model.copy(weights = "C")); encoder.during = {} }
        stale.maintain()
        assertEquals("0", text("SELECT count(*) FROM assistant_vector_record"))
    }

    @Test fun identicalKeysAcrossDatabasesAreNotCapabilities() = fixture { encoder ->
        diary(1, "玫瑰")
        val first = AssistantLocalVectorIndex.open(connection, model, encoder)
        first.finish()
        val hit = first.search("玫瑰").single()
        JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { other ->
            DailySatoriDatabase.Schema.create(other)
            AssistantStore(other).diary(1, "玫瑰")
            val second = AssistantLocalVectorIndex.open(other, model, encoder)
            second.finish()
            assertNull(second.read(hit))
        }
    }

    private fun AssistantStore.idea() {
        exec("INSERT INTO article(id,title,created_at,updated_at) VALUES(5,'来源',1,1)")
        exec("INSERT INTO idea_source_snapshot(id,format_version,payload_json,sha256,created_at) VALUES('s',1,'{}','x',1)")
        exec("""INSERT INTO idea_topic(id,title,description,status,created_at,updated_at)
            VALUES('abc','项目','玫瑰','open',1749988800000,1)""")
        exec("""INSERT INTO idea_topic_source(id,topic_id,original_topic_id,source_type,source_record_id,snapshot_id,captured_at,created_at,updated_at)
            VALUES('src','abc','abc','article','5','s',1,1,1)""")
    }

    @Test fun revocationDuringInferenceAndRestorationWithoutEditingTheIdea() = fixture { encoder ->
        idea()
        val index = AssistantLocalVectorIndex.open(connection, model, encoder)
        encoder.during = {
            if (encoder.inputs.last().trim() == "玫瑰") exec("UPDATE article SET origin_cloud_denied=1 WHERE id=5")
        }
        index.finish()
        encoder.during = {}
        assertTrue(index.search("玫瑰", setOf("idea_topic")).isEmpty())
        assertEquals("0", text("SELECT count(*) FROM assistant_vector_record WHERE source='idea_topic'"))
        exec("UPDATE article SET origin_cloud_denied=0 WHERE id=5")
        index.finish()
        val hit = index.search("玫瑰", setOf("idea_topic")).single()
        assertEquals("abc", hit.id)
        exec("UPDATE article SET origin_cloud_denied=1 WHERE id=5")
        assertNull(index.read(hit))
        assertTrue(index.search("玫瑰", setOf("idea_topic")).isEmpty())
    }

    @Test fun articleVariantsLongTailAndCreationDateAreRevalidated() = fixture { encoder ->
        val body = "原文".repeat(1600) + "尾部𠀀"
        exec("""INSERT INTO article(id,title,original_markdown_content,ai_markdown_content,created_at,updated_at)
            VALUES(6,'例子',?,'玫瑰',1,1)""", body)
        val index = AssistantLocalVectorIndex.open(connection, model, encoder)
        index.finish()
        val hit = index.search("尾部", setOf("article"), 1L..1L).single()
        assertEquals("original", hit.field)
        assertTrue(hit.offset > 3100 && index.read(hit)!!.contains("尾部"))
        assertEquals("legacy_markdown", index.search("玫瑰").single().field)
        exec("UPDATE article SET created_at=2 WHERE id=6")
        assertNull(index.read(hit))
        assertTrue(index.search("尾部", setOf("article"), 1L..1L).isEmpty())
        assertEquals(1, index.search("尾部", setOf("article"), 2L..2L).size)
    }

    @Test fun clearWhileComputingCannotPublishOrReadThroughAnOldHandle() = fixture { encoder ->
        diary(1, "玫瑰")
        val index = AssistantLocalVectorIndex.open(connection, model, encoder)
        encoder.during = { index.clear() }
        index.maintain()
        assertEquals(0, index.maintain())
        assertTrue(index.search("玫瑰").isEmpty())
        assertEquals("0", text("SELECT count(*) FROM assistant_vector_owner"))
        assertEquals("0", text("SELECT count(*) FROM assistant_vector_segment"))
    }

    @Test fun invalidatedRankingNeverReturnsNewlyExcludedContent() = fixture { encoder ->
        diary(1, "玫瑰")
        diary(2, "尾部")
        val index = AssistantLocalVectorIndex.open(connection, model, encoder)
        index.finish()
        encoder.during = { exec("DELETE FROM diary WHERE id=1") }
        assertEquals("2", index.search("玫瑰", topK = 1).single().id)
    }

    @Test fun searchOnlyLoadsTextForContendersAndRefillsPastStaleResults() = fixture { encoder ->
        repeat(40) { diary(it + 1, if (it < 2) "玫瑰${it + 1}" else "尾部") }
        var bodies = 0
        val counting = object : SqlDriver by connection {
            override fun <R> executeQuery(identifier: Int?, sql: String, mapper: (SqlCursor) -> QueryResult<R>,
                parameters: Int, binders: (SqlPreparedStatement.() -> Unit)?): QueryResult<R> {
                if ("r.content" in sql) bodies++
                return connection.executeQuery(identifier, sql, mapper, parameters, binders)
            }
        }
        val index = AssistantLocalVectorIndex.open(counting, model, encoder)
        index.finish()
        // A credential change invalidates the first window without replacing its V67 work row.
        exec("INSERT INTO setting(key,value,created_at,updated_at) VALUES('test_password','玫瑰1',1,1)")
        bodies = 0
        val result = index.search("玫瑰", topK = 1)
        assertEquals("2", result.single().id)
        println("COST 40 records, stale first, topK=1, document reads=$bodies")
        assertTrue(bodies in 2..4)
    }

    @Test fun onePageSharesOnlyTransactionLocalChecksAndReadsLegacyChecksums() = fixture { encoder ->
        repeat(32) { diary(it + 1, if (it == 0) "玫瑰" else "尾部") }
        var reads = 0
        var blobs = 0
        val counting = object : SqlDriver by connection {
            override fun <R> executeQuery(identifier: Int?, sql: String, mapper: (SqlCursor) -> QueryResult<R>,
                parameters: Int, binders: (SqlPreparedStatement.() -> Unit)?): QueryResult<R> {
                reads++
                return connection.executeQuery(identifier, sql, { cursor ->
                    mapper(object : SqlCursor by cursor {
                        override fun getBytes(index: Int): ByteArray? {
                            blobs++
                            return cursor.getBytes(index)
                        }
                    })
                }, parameters, binders)
            }
        }
        val index = AssistantLocalVectorIndex.open(counting, model, encoder)
        index.maintain()
        reads = 0
        assertEquals(1, index.maintain())
        println("COST maintenanceReads=$reads")
        assertTrue(reads <= 11, "steady maintenance SQL reads=$reads")
        index.finish()
        val row = rows("SELECT record,field,offset_utf16,embedding,checksum FROM assistant_vector_segment WHERE record=1") {
            val input = "${it.getLong(0)}:${it.getString(1)}:${it.getLong(2)}:" + it.getBytes(3)!!.toHexString()
            com.dailysatori.service.externalfavorites.sha256Hex(input) to it.getString(4)
        }.single()
        assertEquals(row.first, row.second)
        reads = 0
        blobs = 0
        val top = index.search("玫瑰", setOf("diary"))
        println("PILOT page reads=$reads blobs=$blobs")
        assertEquals(32, blobs, "a single short snapshot must decode each segment once")
        assertEquals(5, top.size)
        assertEquals("1", top.first().id)
        assertTrue(reads <= 40, "single-page SQL reads=$reads")
        assertTrue(reads <= 15, "V68 single page budget exceeded: $reads")
        exec("UPDATE assistant_vector_segment SET embedding=(SELECT embedding FROM assistant_vector_segment WHERE record=2) WHERE record=1")
        assertNull(index.read(top.first()))
        assertTrue(index.search("玫瑰", setOf("diary")).none { it.id == "1" })
        exec("INSERT INTO setting(key,value,created_at,updated_at) VALUES('test_password','尾部',1,1)")
        assertTrue(index.search("玫瑰", setOf("diary")).isEmpty())
    }

    @Test fun oneEncodingPerSupplementButNeverAcrossCalls() = fixture { encoder ->
        encoder.roles = true
        val text = "照片防潮保存：把相片放入密封袋，再放入干燥剂。"
        diary(71, text)
        val index = AssistantLocalVectorIndex.open(connection, model, encoder)
        index.finish()
        val input = "日记里，我怎么让老相册在梅雨季不长霉？"
        val data = AssistantDataGateway(connection)
        val turn = com.dailysatori.service.assistant.AssistantTurn(1L, "test", "one", 1L, 1750000000000L, "UTC", null, false)
        val plan = checkNotNull(com.dailysatori.service.assistant.AssistantRetrievalPlan.create(input, turn))
        repeat(2) {
            encoder.inputs.clear()
            val result = plan.supplement(data, index, input, emptyList()) { true }
            assertEquals("71", result.single().id)
            val roles = listOf("相册", "相片", "防潮", "防霉")
            assertEquals(listOf(input) + roles + listOf("照片防潮保存", "把相片放入密封袋，再放入干燥剂"), encoder.inputs)
            assertEquals(listOf(input, "照片防潮保存", "把相片放入密封袋，再放入干燥剂"), encoder.inputs.filterNot { it in roles })
        }
        encoder.inputs.clear()
        val invalidated = plan.supplement(data, index, input, emptyList(), {
            exec("INSERT INTO setting(key,value,created_at,updated_at) VALUES('test_password','老相册',1,1)")
        }) { true }
        assertTrue(invalidated.isEmpty())
        assertEquals(listOf(input), encoder.inputs)
    }

    @Test fun nonCollectionWindowStillEncodesQuestionHeadingAndStepsOnlyOnce() = fixture { encoder ->
        diary(81, "易碎陶器运输：夹在两张纸板之间，再用细绳绑紧。")
        val index = AssistantLocalVectorIndex.open(connection, model, encoder)
        index.finish()
        val input = "日记里怎么让一摔就坏的旧瓷器在运输中不碎？"
        val data = AssistantDataGateway(connection)
        val turn = com.dailysatori.service.assistant.AssistantTurn(1L, "test", "one", 1L, 1750000000000L, "UTC", null, false)
        val plan = checkNotNull(com.dailysatori.service.assistant.AssistantRetrievalPlan.create(input, turn))
        repeat(2) {
            encoder.inputs.clear()
            val result = plan.supplement(data, index, input, emptyList()) { true }
            assertEquals("81", result.single().id)
            assertEquals(listOf(input, "易碎陶器运输", "夹在两张纸板之间，再用细绳绑紧"), encoder.inputs)
        }
    }

    @Test fun legacyPayloadAgreementForAllByteValues() {
        val digest = PayloadDigest(2048)
        repeat(3) { n ->
            val raw = ByteArray(2048) { (it + n).toByte() }
            val prefix = "982:原文:$n:"
            val legacy = com.dailysatori.service.externalfavorites.sha256Hex(prefix + raw.toHexString())
            assertEquals(legacy, digest.checksum(prefix, raw))
        }
        val normal = LocalVectorModel("v68", "check", 512)
        val raw = FloatArray(512) { kotlin.math.sin(it.toDouble()).toFloat() }
        val vector = normal.normalize(raw)
        val expected = java.nio.ByteBuffer.allocate(2048).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        vector.forEach(expected::putFloat)
        assertContentEquals(expected.array(), normal.pack(vector))
        assertEquals(vector.sumOf { it.toDouble()*it }.coerceAtMost(1.0), normal.similarity(vector, expected.array()))
        for (invalid in listOf(Float.NaN, Float.POSITIVE_INFINITY, 999f)) {
            expected.putFloat(0, invalid)
            assertNull(normal.similarity(vector, expected.array()))
        }
    }

    @Test fun combinedLookupChecksOwnerAndPermissionBetweenSources() = fixture { encoder ->
        diary(1, "玫瑰")
        exec("INSERT INTO article(id,title,original_markdown_content,created_at,updated_at) VALUES(1,'记录','玫瑰',1,1)")
        val index = AssistantLocalVectorIndex.open(connection, model, encoder)
        index.finish()
        val all = Long.MIN_VALUE..Long.MAX_VALUE
        var allowed = true
        encoder.inputs.clear()
        index.lookup("玫瑰", { allowed }) {
            assertEquals("1", it.search("diary", all).single().id)
            assertEquals("1", it.search("article", all).single().id)
            assertEquals(listOf("玫瑰"), encoder.inputs)
            allowed = false
            assertTrue(it.search("article", all).isEmpty())
            allowed = true
            AssistantLocalVectorIndex.open(connection, model, encoder)
            assertTrue(it.search("diary", all).isEmpty())
        }
        assertEquals(listOf("玫瑰"), encoder.inputs)
    }

    @Test fun interruptedPassEventuallyReconcilesAlreadyVisitedRows() = fixture { encoder ->
        diary(1, "玫瑰")
        diary(2, "尾部")
        diary(3, "长文".repeat(40))
        fun open() = AssistantLocalVectorIndex.open(connection, model, encoder)
        val first = open()
        repeat(3) { first.maintain(1) }
        exec("UPDATE diary SET content='新内容' WHERE id=1")
        exec("INSERT INTO assistant_memory_exclusion VALUES('diary','2',1)")
        val second = open()
        assertTrue(second.search("玫瑰").isEmpty())
        second.finish() // remainder of the interrupted sweep
        second.finish() // one full sweep after the last mutation
        val result = second.search("新内容")
        assertEquals(setOf("1", "3"), result.map { it.id }.toSet())
        assertEquals("新内容", second.read(result.single { it.id == "1" }))
        assertEquals("0", text("SELECT count(*) FROM assistant_vector_record WHERE record_id='2'"))
        exec("DELETE FROM assistant_memory_exclusion")
        second.finish()
        assertEquals("2", second.search("尾部").first().id)
    }

    @Test fun inferenceRejectsAnOuterTransactionAndQueryErrorsFallBack() = fixture { encoder ->
        diary(1, "玫瑰")
        val index = AssistantLocalVectorIndex.open(connection, model, encoder)
        assertFailsWith<IllegalStateException> { transaction { runBlocking { index.maintain() } } }
        assertTrue(encoder.inputs.isEmpty())
        index.finish()
        encoder.during = { error("local encoder unavailable") }
        assertTrue(index.search("玫瑰").isEmpty())
        encoder.during = { throw CancellationException("cancel") }
        assertFailsWith<CancellationException> { index.search("玫瑰") }
    }

    @Test fun unseededDeletionAndTargetedInvalidationDoNotAffectSiblings() = fixture { encoder ->
        diary(1, "玫瑰")
        diary(2, "尾部")
        exec("DELETE FROM assistant_feature_work")
        val index = AssistantLocalVectorIndex.open(connection, model, encoder)
        index.finish()
        val stale = index.search("玫瑰").first()
        val sibling = index.search("尾部").first()
        index.invalidate(stale)
        assertNull(index.read(stale))
        assertEquals("尾部", index.read(sibling))
        encoder.inputs.clear()
        index.finish()
        assertEquals(listOf("玫瑰"), encoder.inputs)
        index.invalidate(stale)
        assertEquals("1", index.search("玫瑰").first().id)
        exec("DELETE FROM diary WHERE id=1")
        index.finish()
        assertEquals("1", text("SELECT count(*) FROM assistant_vector_record"))
        assertEquals("1", text("SELECT count(*) FROM assistant_vector_segment"))
    }

    @Test fun secondConnectionCanWriteWhileSuspendedAndCancellationLeavesNoWorkLost() = runBlocking<Unit> {
        val root = createTempDirectory().toFile()
        val url = "jdbc:sqlite:" + File(root, "cancel.db").path
        try {
            JdbcSqliteDriver(url).use { owner ->
                DailySatoriDatabase.Schema.create(owner)
                val db = AssistantStore(owner)
                db.diary(1, "玫瑰")
                val encoder = Encoder()
                val started = CompletableDeferred<Unit>()
                encoder.during = { started.complete(Unit); awaitCancellation() }
                val index = AssistantLocalVectorIndex.open(owner, model, encoder)
                withTimeout(10_000) {
                    val job = launch { index.maintain() }
                    started.await()
                    JdbcSqliteDriver(url).use { writer ->
                        AssistantStore(writer).exec("UPDATE diary SET content='尾部' WHERE id=1")
                    }
                    job.cancelAndJoin()
                }
                assertEquals("0", db.text("SELECT count(*) FROM assistant_vector_segment"))
                encoder.during = {}
                index.finish()
                assertEquals("尾部", index.read(index.search("尾部").single()))
            }
        } finally { root.deleteRecursively() }
    }

    @Test fun swappedValidFloatsDoNotPassPayloadIntegrityChecks() = fixture { encoder ->
        diary(1, "玫瑰")
        diary(2, "尾部")
        val index = AssistantLocalVectorIndex.open(connection, model, encoder)
        index.finish()
        exec("""UPDATE assistant_vector_segment SET embedding=(SELECT embedding FROM assistant_vector_segment
            WHERE record=(SELECT id FROM assistant_vector_record WHERE record_id='1'))
            WHERE record=(SELECT id FROM assistant_vector_record WHERE record_id='2')""")
        assertEquals(listOf("1"), index.search("玫瑰").map { it.id })
    }

    @Test fun stopAfterUpstreamRevocation() = interruptWindow("origin")
    @Test fun stopAfterExclusion() = interruptWindow("exclude")
    @Test fun stopAfterClear() = interruptWindow("clear")
    @Test fun stopAfterOwnerChange() = interruptWindow("replace")
    @Test fun stopAfterNewCredential() = interruptWindow("credential")
    @Test fun stopAfterConcurrentEdit() = interruptWindow("edit")

    private fun interruptWindow(change: String) = runBlocking<Unit> {
        val root = createTempDirectory().toFile()
        val url = "jdbc:sqlite:" + File(root, "windows.db").path
        val secret = "synthetic865312"
        val body = ("玫瑰" + secret + "素材").repeat(24)
        val source = if (change == "origin") "idea_topic" else "diary"
        val encoder = Encoder()
        try {
            JdbcSqliteDriver(url).use { owner ->
                DailySatoriDatabase.Schema.create(owner)
                val db = AssistantStore(owner)
                val index = AssistantLocalVectorIndex.open(owner, model, encoder)
                if (source == "idea_topic") {
                    db.idea()
                    db.exec("UPDATE idea_topic SET title='',description=? WHERE id='abc'", body)
                    index.maintain() // source article only
                } else db.diary(1, body)
                encoder.inputs.clear()
                val first = CompletableDeferred<Unit>()
                val resume = CompletableDeferred<Unit>()
                encoder.during = {
                    assertNull(owner.currentTransaction())
                    first.complete(Unit)
                    resume.await()
                }
                withTimeout(10_000) {
                    val work = async { index.maintain(8) }
                    first.await()
                    JdbcSqliteDriver(url).use { other ->
                        AssistantStore(other).interrupt(change, index, encoder, secret)
                    }
                    resume.complete(Unit)
                    work.await()
                }
                println("WINDOW change=$change calls=${encoder.inputs.size}")
                assertEquals(listOf(body.take(model.window)), encoder.inputs)
                assertEquals("0", db.text("SELECT count(*) FROM assistant_vector_record WHERE source=?", source))
                assertTrue(index.search("玫瑰", setOf(source)).isEmpty())
                encoder.during = {}
                db.exec("DELETE FROM assistant_memory_exclusion")
                db.exec("UPDATE article SET origin_cloud_denied=0 WHERE id=5")
                val fresh = AssistantLocalVectorIndex.open(owner, model, encoder)
                encoder.inputs.clear()
                fresh.finish()
                val current = fresh.read(fresh.search("玫瑰", setOf(source)).single())!!
                when (change) {
                    "credential" -> assertTrue(secret !in current && encoder.inputs.none { secret in it })
                    "edit" -> assertEquals("改后的新材料", current)
                    else -> assertTrue("玫瑰" in current)
                }
            }
        } finally { root.deleteRecursively() }
    }

    private fun AssistantStore.interrupt(change: String, index: AssistantLocalVectorIndex, encoder: Encoder, secret: String) {
        when (change) {
            "origin" -> exec("UPDATE article SET origin_cloud_denied=1 WHERE id=5")
            "exclude" -> exec("INSERT INTO assistant_memory_exclusion VALUES('diary','1',1)")
            "clear" -> index.clear()
            "replace" -> AssistantLocalVectorIndex.open(connection, model, encoder)
            "credential" -> exec("INSERT INTO setting(key,value,created_at,updated_at) VALUES('test_password',?,1,1)", secret)
            "edit" -> exec("UPDATE diary SET content='改后的新材料' WHERE id=1")
            else -> error("unknown test change")
        }
    }

    @Test fun keysetPageUsesOrderedIndexWithoutTempSorting() = fixture { encoder ->
        diary(1, "正文")
        var statement: String? = null
        val tracing = object : SqlDriver by connection {
            override fun <R> executeQuery(identifier: Int?, sql: String, mapper: (SqlCursor) -> QueryResult<R>,
                parameters: Int, binders: (SqlPreparedStatement.() -> Unit)?): QueryResult<R> {
                if (sql.startsWith("SELECT v.record_id,v.id,v.position")) statement = sql
                return connection.executeQuery(identifier, sql, mapper, parameters, binders)
            }
        }
        val index = AssistantLocalVectorIndex.open(tracing, model, encoder)
        index.finish()
        assertEquals("1", index.search("正文", setOf("diary")).single().id)
        val sql = checkNotNull(statement)
        val plan = rows("EXPLAIN QUERY PLAN $sql", "diary", 0, 1, 0, 1) { it.getString(3)!! }
        println("PAGE SQL " + sql.replace(Regex("\\s+"), " "))
        println("PAGE PLAN $plan")
        assertFalse(plan.any { "TEMP B-TREE" in it })
        assertTrue(plan.any { "assistant_vector_page" in it })
    }

    @Test fun corruptBlobsAndInvalidArgumentsFailClosed() = fixture { encoder ->
        diary(1, "玫瑰")
        assertFailsWith<IllegalArgumentException> { model.copy(dimension = 0) }
        assertFailsWith<IllegalArgumentException> { model.copy(overlap = 32) }
        val index = AssistantLocalVectorIndex.open(connection, model, encoder)
        assertFailsWith<IllegalArgumentException> { index.maintain(0) }
        assertFailsWith<IllegalArgumentException> { index.search("test", topK = 500) }
        assertFailsWith<IllegalArgumentException> { index.search("test", setOf("chat")) }
        for (bad in listOf(floatArrayOf(0f), FloatArray(3), floatArrayOf(Float.NaN, 1f, 0f),
            floatArrayOf(0f, Float.POSITIVE_INFINITY, 0f))) {
            encoder.forced = bad
            assertFailsWith<IllegalArgumentException> { index.maintain() }
            assertEquals("0", text("SELECT count(*) FROM assistant_vector_record"))
        }
        encoder.forced = null
        index.finish()
        val hit = index.search("玫瑰").single()
        exec("UPDATE assistant_vector_segment SET embedding=zeroblob(12)")
        assertTrue(index.search("玫瑰").isEmpty())
        assertNull(index.read(hit))
        exec("UPDATE assistant_vector_segment SET embedding=x'ff'")
        assertTrue(index.search("玫瑰").isEmpty())
    }
}
