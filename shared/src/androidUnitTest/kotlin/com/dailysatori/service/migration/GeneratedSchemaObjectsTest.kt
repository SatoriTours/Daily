package com.dailysatori.service.migration

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import com.dailysatori.shared.db.DailySatoriDatabase
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class GeneratedSchemaObjectsTest {
    @Test fun generatedContractMatchesAllRecordedDdlInBothDirections() {
        JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { driver ->
            // An empty catalog forces repair to return every applicable DDL statement.
            assertEquals(DatabaseSchemaInventory.objectStatements(driver).keys, requiredSchemaObjects)
            assertEquals(requiredSchemaObjects, DatabaseSchemaInventory.missingObjects(driver).keys)
            DailySatoriDatabase.Schema.create(driver)
            assertTrue(DatabaseSchemaInventory.missingObjects(driver).isEmpty())
            driver.execute(null, "DROP TABLE article_ai_attempt", 0)
            assertTrue("table:article_ai_attempt" in DatabaseSchemaInventory.missingObjects(driver))
            assertTrue("table:article_ai_attempt" !in DatabaseSchemaInventory.missingObjects(driver, 52))
        }
    }
}
