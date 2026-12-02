package com.dailysatori.service.book

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import com.dailysatori.data.repository.BookViewpointAiRepository
import com.dailysatori.shared.db.DailySatoriDatabase
import kotlin.test.*

class BookReflectionRecoveryTest {
    @Test fun freshProcessRepairsOrphanButSubsequentReadsLeaveLiveMessageAlone() {
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        try {
            DailySatoriDatabase.Schema.create(driver)
            val db = DailySatoriDatabase(driver)
            val old = BookViewpointAiRepository(db)
            val session = old.createSession(1)
            old.insertMessage(session, "assistant", "partial", "streaming")
            val reopened = BookViewpointAiRepository(db)
            val recovered = reopened.getMessagesBySession(session).single()
            assertEquals("interrupted", recovered.status)
            assertEquals("partial", recovered.content)
            val id = reopened.insertMessage(session, "assistant", "live", "streaming")
            assertEquals("streaming", reopened.getMessagesBySession(session).single { it.id == id }.status)
        } finally { driver.close() }
    }
}
