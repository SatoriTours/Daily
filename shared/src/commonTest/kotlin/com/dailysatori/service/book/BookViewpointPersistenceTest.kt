package com.dailysatori.service.book

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import com.dailysatori.data.repository.BookRepository
import com.dailysatori.data.repository.BookViewpointRepository
import com.dailysatori.shared.db.DailySatoriDatabase
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class BookViewpointPersistenceTest {
    @Test
    fun staleGenerationCannotReplaceEditedTextOrMetadataOrResurrectADeletedViewpoint() {
        JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { driver ->
            DailySatoriDatabase.Schema.create(driver)
            val db = DailySatoriDatabase(driver)
            val id = BookRepository(db).insertAndReturnId("小王子", "圣埃克苏佩里", "", "", "")
            val repo = BookViewpointRepository(db)
            val metadata = """{"old":{"n":3},"readingArtTheme":"sea"}"""
            repo.insert(id, "观点", "原正文", "原故事", outlineJson = metadata, sourceNotes = "旧备注")
            val old = repo.getByBookSync(id).single()
            val pending = assertNotNull(repo.updateContextIfUnchanged(old, old.copy(status = "generating")))
            assertTrue(repo.updateIfUnchanged(pending, "手工编辑", "更新正文", "更新故事"))
            val stale = old.copy(content = "过期内容", outline_json = """{"readingArtTheme":"rain"}""")
            assertNull(repo.updateContextIfUnchanged(pending, stale))
            val edited = assertNotNull(repo.getById(old.id))
            assertEquals("更新正文", edited.content)
            assertEquals(metadata, edited.outline_json)
            assertEquals("旧备注", edited.source_notes)
            repo.delete(old.id)
            assertNull(repo.updateContextIfUnchanged(edited, stale))
            assertTrue(repo.getByBookSync(id).isEmpty())
        }
    }

    @Test
    fun viewpointPersistenceSupportsFailedRetryContext() {
        val schema = java.io.File("src/commonMain/sqldelight/com/dailysatori/shared/db/DailySatori.sq").readText()
        val migration = java.io.File("src/commonMain/kotlin/com/dailysatori/service/migration/DatabaseMigration.kt").readText()
        val repository = java.io.File("src/commonMain/kotlin/com/dailysatori/data/repository/BookViewpointRepository.kt").readText()

        assertTrue(schema.contains("status TEXT NOT NULL DEFAULT 'ready'"))
        assertTrue(schema.contains("error_message TEXT NOT NULL DEFAULT ''"))
        assertTrue(schema.contains("outline_json TEXT NOT NULL DEFAULT ''"))
        assertTrue(schema.contains("source_notes TEXT NOT NULL DEFAULT ''"))
        assertTrue(schema.contains("updateViewpointStatusContext:"))
        assertTrue(migration.contains("migrateV9ToV10"))
        assertTrue(repository.contains("fun updateStatusContext("))
    }
}
