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
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.Dispatchers
import kotlin.test.*

class BookkeepingStorageTest {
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
