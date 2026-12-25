package com.dailysatori.service.bookkeeping

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import com.dailysatori.bookkeeping.*
import com.dailysatori.config.*
import com.dailysatori.data.repository.*
import com.dailysatori.service.migration.DatabaseMigration
import com.dailysatori.service.migration.DiaryLegacyFieldsFixture
import com.dailysatori.service.security.*
import com.dailysatori.shared.db.DailySatoriDatabase
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import kotlin.test.*
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

class BookkeepingStorageTest {
    @Test fun delayedEarlierFullCallbackCannotOverwriteLaterCommittedFullSnapshot() = runBlocking {
        withDatabase { db, _ ->
            val repo = BookkeepingRepository(db)
            val base = repo.ingest("bank", "base", "消费10元", 100)
            val baseId = base.entries.single().id
            val paused = CountDownLatch(1)
            val release = CountDownLatch(1)
            val failure = AtomicReference<Throwable?>()
            val writerA = thread(name = "bookkeeping-delayed-a") {
                try {
                    db.dailySatoriQueries.transactionWithResult {
                        afterCommit {
                            paused.countDown()
                            check(release.await(5, TimeUnit.SECONDS))
                        }
                        repo.ingest("bank", "a", "消费11元", 200)
                    }
                } catch (error: Throwable) {
                    failure.set(error)
                    paused.countDown()
                }
            }
            try {
                assertTrue(paused.await(5, TimeUnit.SECONDS), "A must commit and pause before publishing")
                assertEquals(1, repo.cachedSnapshot()?.entries?.size, "A's publish callback must still be paused")
                val later = repo.ingest("bank", "b", "消费22元", 300)
                val expected = later.entries.associate { it.id to it.amountMinor }
                assertEquals(3, expected.size)
                assertTrue(baseId in expected)
                assertEquals(expected, repo.cachedSnapshot()?.entries?.associate { it.id to it.amountMinor })
            } finally {
                release.countDown()
                writerA.join(5_000)
            }
            assertNull(failure.get())
            val expected = repo.snapshot().entries.associate { it.id to it.amountMinor }
            assertEquals(3, expected.size)
            assertEquals(expected, repo.cachedSnapshot()?.entries?.associate { it.id to it.amountMinor },
                "the delayed older callback must not overwrite the newer full snapshot")
        }
    }

    @Test fun incrementalGapReloadsCommittedSnapshotAndKeepsContiguousPatchFast() = runBlocking {
        withDatabase { db, _ ->
            val repo = BookkeepingRepository(db)
            val base = repo.ingest("bank", "base", "消费10元", 100)
            val baseId = base.entries.single().id
            val paused = CountDownLatch(1)
            val release = CountDownLatch(1)
            val failure = AtomicReference<Throwable?>()
            val writerA = thread(name = "bookkeeping-delayed-gap-a") {
                try {
                    db.dailySatoriQueries.transactionWithResult {
                        afterCommit {
                            paused.countDown()
                            check(release.await(5, TimeUnit.SECONDS))
                        }
                        repo.ingest("bank", "a", "消费11元", 200)
                    }
                } catch (error: Throwable) {
                    failure.set(error)
                    paused.countDown()
                }
            }
            try {
                assertTrue(paused.await(5, TimeUnit.SECONDS), "A must commit and pause before publishing")
                assertEquals(1, repo.cachedSnapshot()?.entries?.size, "A's publish callback must still be paused")
                repo.setNote(baseId, "after-b")
                val reloaded = repo.cachedSnapshot()
                assertNotNull(reloaded)
                assertEquals(setOf(baseId, "bank:a"), reloaded.entries.map { it.id }.toSet())
                assertEquals("after-b", reloaded.entries.single { it.id == baseId }.note)
            } finally {
                release.countDown()
                writerA.join(5_000)
            }
            assertNull(failure.get())
            val afterRelease = repo.cachedSnapshot()
            assertNotNull(afterRelease)
            assertEquals(repo.snapshot().entries.associate { it.id to it.amountMinor },
                afterRelease.entries.associate { it.id to it.amountMinor })
            assertEquals("after-b", afterRelease.entries.single { it.id == baseId }.note,
                "the delayed earlier full callback must be ignored")

            // The gap reload advanced the version; the next single-row edit is contiguous again.
            db.dailySatoriQueries.upsertBookkeepingEntry("bad", "unreadable", 1, 1)
            repo.setNote(baseId, "after-c")
            assertEquals("after-c", repo.cachedSnapshot()?.entries?.single { it.id == baseId }?.note)
            db.dailySatoriQueries.deleteBookkeepingEntry("bad")
        }
    }

    @Test fun freshSubscriberUsesCachedLedgerWithoutRequeryingTable() = runBlocking {
        withDatabase { db, driver ->
            val repo = BookkeepingRepository(db)
            assertNull(repo.cachedSnapshot())
            val state = repo.ingest("bank", "one", "消费56元", 1000)
            val id = state.entries.single().id
            assertEquals(state, repo.cachedSnapshot())
            val raw = db.dailySatoriQueries.selectBookkeepingEntries().executeAsOne().encrypted_payload
            driver.execute(null, "UPDATE bookkeeping_entry SET encrypted_payload='broken' WHERE id=?", 1) {
                bindString(0, id)
            }
            assertEquals(state, repo.observe().first(), "re-entry must present the cached ledger without a table decode")
            driver.execute(null, "UPDATE bookkeeping_entry SET encrypted_payload=? WHERE id=?", 2) {
                bindString(0, raw)
                bindString(1, id)
            }
            repo.setNote(id, "updated")
            assertEquals("updated", repo.cachedSnapshot()?.entries?.single()?.note)
        }
    }

    @Test fun rollbackDoesNotPublishCacheAndLaterCommitStillNotifies() = runBlocking {
        withDatabase { db, _ ->
            val repo = BookkeepingRepository(db)
            val base = repo.ingest("bank", "base", "消费55元", 500)
            val states = Channel<LedgerState>(Channel.UNLIMITED)
            val observer = launch { repo.observe().collect { states.send(it) } }
            try {
                assertEquals(base, withTimeout(5_000) { states.receive() })
                assertFailsWith<IllegalStateException> {
                    db.dailySatoriQueries.transactionWithResult {
                        repo.ingest("bank", "rolled", "消费56元", 1000)
                        error("rollback")
                    }
                }
                assertEquals(base, repo.cachedSnapshot())
                val committed = repo.ingest("bank", "kept", "消费57元", 2000)
                assertEquals(committed, repo.cachedSnapshot())
                assertEquals(committed, withTimeout(5_000) { states.receive() })
            } finally {
                observer.cancel()
            }
        }
    }

    @Test fun concurrentSubscriberAndWritesNeverOverwriteNewerPublishedCache() = runBlocking {
        withDatabase { db, _ ->
            val repo = BookkeepingRepository(db)
            val states = Channel<LedgerState>(Channel.UNLIMITED)
            val observer = launch(Dispatchers.Default) { repo.observe().collect { states.send(it) } }
            try {
                val firstId = repo.ingest("bank", "one", "消费56元", 1000).entries.single().id
                withTimeout(5_000) {
                    var next = states.receive()
                    while (next.entries.none { it.id == firstId }) next = states.receive()
                }
                launch(Dispatchers.Default) {
                    repeat(20) { index -> repo.ingest("bank", "w$index", "消费${index + 10}元", 2000L + index) }
                }.join()
                val latest = repo.snapshot()
                val expected = latest.entries.associate { it.id to it.amountMinor }
                withTimeout(5_000) {
                    while (repo.cachedSnapshot()?.entries?.associate { it.id to it.amountMinor } != expected) delay(10)
                }
                assertEquals(expected, repo.cachedSnapshot()?.entries?.associate { it.id to it.amountMinor })
                withTimeout(5_000) {
                    var next = states.receive()
                    while (next.entries.associate { it.id to it.amountMinor } != expected) next = states.receive()
                    assertEquals(expected, next.entries.associate { it.id to it.amountMinor })
                }
                val hot = withTimeout(5_000) { repo.observe().first() }
                assertEquals(expected, hot.entries.associate { it.id to it.amountMinor })
            } finally {
                observer.cancel()
            }
        }
    }

    @Test fun bareDollarWaitsForCurrencyAndCanBeEnriched() = runBlocking {
        withDatabase { db, _ ->
            val repo = BookkeepingRepository(db)
            val service = BookkeepingService(repo, SettingRepository(db))
            service.setEnabled(true)
            service.selectSource("bank", true)
            val text = "消费$56.00，交易单号：AB123456"
            assertTrue(service.accept("bank", "one", text, 1000))
            val pending = repo.snapshot().entries.single()
            assertEquals(LedgerStatus.PENDING, pending.status)
            assertEquals("ambiguous_currency", pending.reason)
            assertEquals("", pending.currency)
            assertNull(pending.amountMinor)
            assertEquals(text, pending.text)
            service.accept("bank", "two", text, 1001)
            assertEquals(LedgerStatus.PENDING, repo.snapshot().entries.single().status)
            service.accept("bank", "three", text.replace("$", "USD"), 1002)
            val posted = repo.snapshot().entries.single()
            assertEquals(LedgerStatus.POSTED, posted.status)
            assertEquals(5600L, posted.amountMinor)
            assertEquals("USD", posted.currency)
        }
    }

    @Test fun observingKnownRowEditsDoesNotDecodeTheWholeTableAgain() = runBlocking {
        withDatabase { db, driver ->
            val repo = BookkeepingRepository(db)
            val first = repo.ingest("bank", "one", "消费56元", 1000).entries.single()
            val second = repo.ingest("bank", "two", "消费57元", 2000).entries.last()
            val states = kotlinx.coroutines.channels.Channel<LedgerState>(kotlinx.coroutines.channels.Channel.UNLIMITED)
            val observer = launch { repo.observe().collect { states.send(it) } }
            try {
                assertEquals(2, kotlinx.coroutines.withTimeout(5000) { states.receive() }.entries.size)
                // A raw out-of-band change has no SQLDelight notification: it makes any second
                // full-table decode detectable, without changing the row being edited.
                driver.execute(null, "UPDATE bookkeeping_entry SET encrypted_payload='sentinel' WHERE id=?", 1) {
                    bindString(0, second.id)
                }
                repo.setNote(first.id, "ok")
                val changed = kotlinx.coroutines.withTimeout(5000) { states.receive() }
                assertEquals("ok", changed.entries.single { it.id == first.id }.note)
                assertEquals(second, changed.entries.single { it.id == second.id })
                suspend fun observed(): LedgerEntry {
                    val next = kotlinx.coroutines.withTimeout(5000) { states.receive() }
                    assertEquals(second, next.entries.single { it.id == second.id })
                    return next.entries.single { it.id == first.id }
                }
                assertFailsWith<IllegalArgumentException> { repo.edit(first.id, "0", "USD", LedgerKind.EXPENSE, "") }
                repo.edit(first.id, "65.20", "USD", LedgerKind.INCOME, " vendor ")
                val edited = observed()
                assertEquals(6520L, edited.amountMinor)
                assertEquals("USD", edited.currency)
                assertEquals("vendor", edited.merchant)
                assertTrue(edited.userConfirmed)
                repo.clearText(first.id)
                assertEquals(edited.copy(text = ""), observed())
                for (status in listOf(LedgerStatus.IGNORED, LedgerStatus.DELETED)) {
                    repo.dismiss(first.id, status)
                    assertEquals(edited.copy(text = "", merchant = "", status = status), observed())
                }
                assertFailsWith<IllegalArgumentException> { repo.edit(first.id, "1", "USD", LedgerKind.EXPENSE, "") }
                repo.clearText("already-gone") // clearing an absent linked ledger entry remains a no-op
            } finally { observer.cancel() }
        }
    }

    @Test fun slowSubscriberCoalescesManyEditsToOneKnownId() = runBlocking {
        withDatabase { db, driver ->
            val repo = BookkeepingRepository(db)
            val id = repo.ingest("bank", "one", "消费56元", 1000).entries.single().id
            val other = repo.ingest("bank", "two", "消费57元", 2000).entries.last().id
            val first = kotlinx.coroutines.CompletableDeferred<Unit>()
            val resume = kotlinx.coroutines.CompletableDeferred<Unit>()
            val changes = kotlinx.coroutines.channels.Channel<LedgerState>(1)
            val job = launch {
                repo.observe().buffer(0).collect { state ->
                    if (first.complete(Unit)) resume.await() else changes.send(state)
                }
            }
            try {
                kotlinx.coroutines.withTimeout(5000) {
                    first.await()
                    driver.execute(null, "UPDATE bookkeeping_entry SET encrypted_payload='bad' WHERE id=?", 1) { bindString(0, other) }
                    repeat(64) { repo.setNote(id, it.toString()) }
                    resume.complete(Unit)
                    while (changes.receive().entries.single { it.id == id }.note != "63") Unit
                }
            } finally { job.cancel() }
        }
    }

    @Test fun editsDoNotDecodeUnrelatedRows() = runBlocking {
        withDatabase { db, _ ->
            val repo = BookkeepingRepository(db)
            val service = BookkeepingService(repo, SettingRepository(db))
            val entry = repo.ingest("bank", "one", "消费56元，商户：测试", 1000).entries.single()
            db.dailySatoriQueries.upsertBookkeepingEntry("bad", "unreadable", 1, 1)
            service.setCategory(entry.id, LedgerCategory.FOOD, true)
            service.setNote(entry.id, "note")
            service.setExcluded(entry.id, true)
            db.dailySatoriQueries.deleteBookkeepingEntry("bad")
            assertEquals(entry.copy(category = LedgerCategory.FOOD, note = "note", excluded = true), repo.snapshot().entries.single())
        }
    }

    @Test fun optInAndSelectedSourcesControlIntake() = runBlocking {
        withDatabase { db, _ ->
            val repo = BookkeepingRepository(db)
            val service = BookkeepingService(repo, SettingRepository(db))
            assertFalse(service.accept("bank", "a", "消费56元", 1000))
            service.setEnabled(true)
            assertFalse(service.accept("bank", "a", "消费56元", 1000))
            service.selectSource("bank", true)
            assertTrue(service.accept("bank", "a", "消费56元", 1000))
            assertEquals(1, repo.snapshot().entries.size)
            service.setEnabled(false)
            assertFalse(service.accept("bank", "b", "消费57元", 2000))
            assertEquals(1, repo.snapshot().entries.size)
        }
    }

    @Test fun backfillReclassifiesLegacyEntriesOnceByMerchant() = runBlocking {
        withDatabase { db, _ ->
            val repo = BookkeepingRepository(db)
            val entry = repo.ingest("bank", "one", "消费56元，商户：美团外卖", 1000).entries.single()
            assertEquals(LedgerCategory.FOOD, entry.category)
            // An entry stored before categories existed looks like an uncategorised merchant entry.
            repo.setCategory(entry.id, LedgerCategory.OTHER)
            assertEquals(LedgerCategory.OTHER, repo.snapshot().entries.single().category)
            assertTrue(repo.backfillCategories())
            assertEquals(LedgerCategory.FOOD, repo.snapshot().entries.single().category)
            assertFalse(repo.backfillCategories())
            // A merchant the built-in keywords do not know stays uncategorised.
            val unknown = repo.ingest("bank", "two", "消费12元，商户：某某科技", 2000).entries.last()
            repo.setCategory(unknown.id, LedgerCategory.OTHER)
            assertFalse(repo.backfillCategories())
        }
    }

    @Test fun categoryBackfillRunsOnlyOncePerRepository() = runBlocking {
        withDatabase { db, _ ->
            val repo = BookkeepingRepository(db)
            val entry = repo.ingest("bank", "one", "消费56元，商户：美团外卖", 1000).entries.single()
            assertEquals(LedgerCategory.FOOD, entry.category)
            repo.setCategory(entry.id, LedgerCategory.OTHER)

            assertTrue(repo.backfillCategoriesOnce())
            repo.setCategory(entry.id, LedgerCategory.OTHER)
            assertFalse(repo.backfillCategoriesOnce())

            assertEquals(LedgerCategory.OTHER, repo.cachedSnapshot()?.entries?.single()?.category,
                "subsequent screen entries must not rescan the whole ledger")
        }
    }

    @Test fun protectedDatabaseStoresWholeEntryAndRetainsDeletionIdentity() {
        withDatabase { db, _ ->
            val repo = BookkeepingRepository(db)
            val entry = repo.ingest("bank", "one", "消费56元，商户：便利店", 1000).entries.single()
            val stored = db.dailySatoriQueries.selectBookkeepingEntries().executeAsOne().encrypted_payload
            assertFalse(Cipher.isEncrypted(stored))
            assertTrue(stored.contains("便利店"))
            repo.edit(entry.id, "57.20", "CNY", LedgerKind.EXPENSE, "超市")
            assertEquals(5720L, BookkeepingRepository(db).snapshot().entries.single().amountMinor)
            repo.dismiss(entry.id, LedgerStatus.DELETED)
            repo.ingest("bank", "one", "消费56元", 1001)
            val deleted = repo.snapshot().entries.single()
            assertEquals(LedgerStatus.DELETED, deleted.status)
            assertEquals("", deleted.text)
        }
    }

    @Test fun version29DatabaseKeepsExistingDataAndAddsLedger() {
        withDatabase { db, driver ->
            DiaryLegacyFieldsFixture.install(driver)
            driver.execute(null, "DROP TABLE bookkeeping_entry", 0)
            val settings = SettingRepository(db)
            settings.upsert("existing.user.setting", "keep-me")
            settings.upsert(SettingKeys.schemaVersion, "29")
            DatabaseMigration(driver, settings).runMigrations()
            BookkeepingRepository(db).ingest("bank", "one", "消费56元", 1000)
            assertEquals(1, db.dailySatoriQueries.selectBookkeepingEntries().executeAsList().size)
            assertEquals("keep-me", settings.get("existing.user.setting"))
            assertEquals(DatabaseConfig.currentSchemaVersion.toString(), settings.get(SettingKeys.schemaVersion))
        }
    }

    @Test fun ledgerSecretsParticipateInPortableEncryptedBackup() {
        withDatabase { db, driver ->
            BookkeepingRepository(db).ingest("bank", "one", "消费56元", 1000)
            val raw = db.dailySatoriQueries.selectBookkeepingEntries().executeAsOne()
            db.dailySatoriQueries.upsertBookkeepingEntry(raw.id, Cipher.encrypt(raw.encrypted_payload), 1, 1)
            SecretFieldProcessor(driver, Cipher).decryptLegacyFields()
            assertFalse(Cipher.isEncrypted(db.dailySatoriQueries.selectBookkeepingEntries().executeAsOne().encrypted_payload))
            assertEquals(5600L, BookkeepingRepository(db).snapshot().entries.single().amountMinor)
        }
    }

    @Test fun version29BackupCanPrepareSecretsBeforeLedgerMigration() {
        withDatabase { db, driver ->
            DiaryLegacyFieldsFixture.install(driver)
            driver.execute(null, "DROP TABLE bookkeeping_entry", 0)
            SettingRepository(db).upsert(SettingKeys.schemaVersion, "29")
            SecretFieldProcessor(driver, Cipher).prepareRestoredSecrets()
            DatabaseMigration(driver, SettingRepository(db)).runMigrations()
            assertTrue(BookkeepingRepository(db).snapshot().entries.isEmpty())
        }
    }

    @Test fun concurrentRepeatedNotificationsProduceOneEntry() = runBlocking {
        withDatabase { db, _ ->
            val repo = BookkeepingRepository(db)
            val service = BookkeepingService(repo, SettingRepository(db))
            service.setEnabled(true)
            service.selectSource("bank", true)
            coroutineScope { repeat(20) { launch(Dispatchers.Default) { service.accept("bank", "one", "消费56元", 1000) } } }
            assertEquals(1, repo.snapshot().entries.size)
            service.selectSource("bank", false)
            assertFalse(service.accept("bank", "two", "消费57元", 2000))
        }
    }

    @Test fun damagedCiphertextCannotOverwriteExistingLedger() {
        withDatabase { db, _ ->
            db.dailySatoriQueries.upsertBookkeepingEntry("bad", "enc:v1:invalid", 1, 1)
            val repo = BookkeepingRepository(db)
            assertFails { repo.ingest("bank", "one", "消费56元", 1000) }
            assertEquals(1, db.dailySatoriQueries.selectBookkeepingEntries().executeAsList().size)
            assertEquals("enc:v1:invalid", db.dailySatoriQueries.selectBookkeepingEntries().executeAsOne().encrypted_payload)
        }
    }

    @Test fun databaseWriteFailurePreservesExistingEntry() {
        withDatabase { db, driver ->
            val repo = BookkeepingRepository(db)
            val original = repo.ingest("bank", "one", "消费56元", 1000)
            driver.execute(null, "CREATE TRIGGER fail_update BEFORE UPDATE ON bookkeeping_entry BEGIN SELECT RAISE(ABORT, 'failed'); END", 0)
            assertFails { repo.edit(original.entries.single().id, "99", "CNY", LedgerKind.EXPENSE, "") }
            assertEquals(original, repo.snapshot())
        }
    }

    @Test fun malformedEntryCannotReachUiOrBeOverwritten() {
        withDatabase { db, _ ->
            val malformed = """{"id":"bad","eventKeys":["one"],"source":"bank","text":"","receivedAt":1000,"amountMinor":-1,"currency":"CNY","kind":"EXPENSE","status":"POSTED","reason":""}"""
            db.dailySatoriQueries.upsertBookkeepingEntry("bad", malformed, 1, 1)
            assertFails { BookkeepingRepository(db).snapshot() }
            assertEquals(malformed, db.dailySatoriQueries.selectBookkeepingEntries().executeAsOne().encrypted_payload)
        }
    }

    @Test fun notificationIntakeRemainsIdempotentAfterRemovingFieldCipher() = runBlocking {
        withDatabase { db, _ ->
            val repo = BookkeepingRepository(db)
            repo.ingest("bank", "one", "消费56元", 1000)
            val service = BookkeepingService(repo, SettingRepository(db))
            service.setEnabled(true)
            service.selectSource("bank", true)
            assertTrue(service.accept("bank", "two", "消费57元", 400000))
            val before = repo.snapshot()
            assertFalse(service.accept("bank", "two", "消费57元", 400000))
            assertEquals(before, repo.snapshot())
        }
    }

    @Test fun manualConfirmationAndItsIdentitySurviveReload() {
        withDatabase { db, _ ->
            val repo = BookkeepingRepository(db)
            val original = repo.ingest("bank", "one", "尾号1238消费56元，交易单号：AB123456", 1000).entries.single()
            repo.edit(original.id, "58", "USD", LedgerKind.INCOME, "修正")
            val reloaded = BookkeepingRepository(db)
            val repeated = reloaded.ingest("bank", "two", "消费56元，交易单号：AB123456", 2000)
            assertEquals(5800L, repeated.entries.single().amountMinor)
            assertEquals("USD", repeated.entries.single().currency)
            assertEquals(LedgerKind.INCOME, repeated.entries.single().kind)
            assertEquals(listOf("one", "two"), repeated.entries.single().eventKeys)
        }
    }

    @Test fun entriesWrittenBeforeConfirmationFlagRemainReadable() {
        withDatabase { db, _ ->
            val legacy = """{"id":"bank:one","eventKeys":["one"],"source":"bank","text":"消费56元","receivedAt":1000,"amountMinor":5600,"currency":"CNY","kind":"EXPENSE","status":"POSTED","reason":""}"""
            db.dailySatoriQueries.upsertBookkeepingEntry("bank:one", legacy, 1, 1)
            val entry = BookkeepingRepository(db).snapshot().entries.single()
            assertFalse(entry.userConfirmed)
            assertEquals(5600L, entry.amountMinor)
            assertEquals(LedgerStatus.POSTED, entry.status)
        }
    }

    private inline fun withDatabase(block: (DailySatoriDatabase, JdbcSqliteDriver) -> Unit) {
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        try { DailySatoriDatabase.Schema.create(driver); block(DailySatoriDatabase(driver), driver) }
        finally { driver.close() }
    }

    private object Cipher : SecretValueCipher {
        override fun encrypt(value: String) = "enc:v1:" + value.reversed()
        override fun decrypt(value: String) = if (isEncrypted(value)) value.removePrefix("enc:v1:").reversed() else value
        override fun isEncrypted(value: String) = value.startsWith("enc:v1:")
    }
}
