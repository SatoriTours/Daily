package com.dailysatori.service.asynctask

import java.io.File
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AsyncTaskSchemaSourceTest {
    @Test
    fun schemaDefinesAsyncTaskTablesAndQueries() {
        val schema = File("src/commonMain/sqldelight/com/dailysatori/shared/db/DailySatori.sq").readText()

        assertTrue(schema.contains("CREATE TABLE async_task_batch"))
        assertTrue(schema.contains("CREATE TABLE async_task"))
        assertFalse(schema.contains("CREATE TABLE async_task_log"))
        assertTrue(schema.contains("checkpoint_json TEXT NOT NULL DEFAULT ''"))
        assertTrue(schema.contains("lease_until_ms INTEGER"))
        assertTrue(schema.contains("selectAsyncTasksForTaskCenter:"))
        assertTrue(schema.contains("selectRunnableAsyncTasks:"))
        assertTrue(schema.contains("insertAsyncTask:"))
        assertTrue(schema.contains("refreshActiveAsyncTaskEnqueue:"))
        assertTrue(schema.contains("CREATE UNIQUE INDEX IF NOT EXISTS idx_async_task_active_unique_key"))
        assertTrue(schema.contains("updateAsyncTaskProgress:"))
        assertTrue(schema.contains("finishAsyncTask:"))
    }

    /**
     * The shared-wake compaction proof relies on the final id tie-break. Only that key is asserted here: the
     * behavioral fixture cannot prove it, because SQLite leaves row order unspecified without an explicit key.
     */
    @Test
    fun pendingWakeSelectionEndsItsOrderByTheRowId() {
        val schema = File("src/commonMain/sqldelight/com/dailysatori/shared/db/DailySatori.sq").readText()
        val query = schema.substringAfter("selectPendingArticleAiWakeups:")
            .substringBefore("cancelRedundantArticleAiWakeups:")
        val orderBy = query.substringAfter("ORDER BY").substringBefore("LIMIT").trim()
        val finalKey = orderBy.split(',').last().trim()
        assertTrue(
            finalKey == "id" || finalKey == "id ASC",
            "the final ordering key is the row id instead of an implicit row order: " + finalKey,
        )
    }

    @Test
    fun claimQueryOnlyClaimsRunnableActiveTasks() {
        val schema = File("src/commonMain/sqldelight/com/dailysatori/shared/db/DailySatori.sq").readText()
        val claimQuery = schema.substringAfter("claimAsyncTaskForRun:").substringBefore("updateAsyncTaskProgress:")

        assertTrue(claimQuery.contains("WHERE id = ?"))
        assertTrue(claimQuery.contains("status IN ('queued', 'retrying')"))
        assertTrue(claimQuery.contains("(run_after_ms IS NULL OR run_after_ms <= ?)"))
    }

    @Test
    fun repositoryExposesAtomicBatchEnqueueApi() {
        val source = File("src/commonMain/kotlin/com/dailysatori/data/repository/AsyncTaskRepository.kt").readText()

        assertTrue(source.contains("data class AsyncTaskEnqueueRequest"))
        assertTrue(source.contains("data class AsyncTaskBatchEnqueueResult"))
        assertTrue(source.contains("fun enqueueBatch("))
        assertTrue(source.contains("q.transactionWithResult"))
        assertTrue(source.contains("batchId = batchId"))
    }

    @Test
    fun migrationDefinesAsyncTaskVersion() {
        val config = File("src/commonMain/kotlin/com/dailysatori/config/Config.kt").readText()
        val migration = File("src/commonMain/kotlin/com/dailysatori/service/migration/DatabaseMigration.kt").readText()

        assertTrue(config.contains("currentSchemaVersion ="))
        assertTrue(migration.contains("if (currentVersion < 14)"))
        assertTrue(migration.contains("migrateV13ToV14()"))
        assertTrue(migration.contains("if (currentVersion < 17)"))
        assertTrue(migration.contains("migrateV16ToV17()"))
        assertTrue(migration.contains("CREATE TABLE IF NOT EXISTS async_task_batch"))
        assertTrue(migration.contains("CREATE TABLE IF NOT EXISTS async_task"))
        assertTrue(migration.contains("idx_async_task_active_unique_key"))
    }
}
