package com.dailysatori.service.security

import android.os.CancellationSignal
import com.dailysatori.platform.DatabaseDriverFactory
import com.dailysatori.platform.PlatformContext
import com.dailysatori.platform.SqlCipherRuntime
import com.dailysatori.service.migration.AssistantRelationsMigration
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import net.zetetic.database.sqlcipher.SQLiteDatabase

/** One SELECT = one SQLite read snapshot, including the native check of additional tables.
 * Neither a write transaction nor a second connection; never return row contents to diagnostics. */
object DatabaseRelationAudit {
    // Qualify the built-in table function through the private, empty temp schema: a user table
    // named pragma_foreign_key_check in main must never shadow SQLite's native check of main.
    internal const val QUERY = "SELECT EXISTS(SELECT 1 FROM temp.pragma_foreign_key_check(NULL,'main')) OR EXISTS(" +
        AssistantRelationsMigration.INVALID_RELATION_SQL + ")"

    suspend fun healthy(context: PlatformContext): Boolean = withContext(Dispatchers.IO) {
        val file = context.context.getDatabasePath("daily_satori.db")
        check(Files.isRegularFile(file.toPath(), NOFOLLOW_LINKS))
        SqlCipherRuntime.load()
        val password = DatabaseDriverFactory(context).readDatabaseKey().sqlCipherPassword()
        try {
            SQLiteDatabase.openDatabase(file.path, password, null, SQLiteDatabase.OPEN_READONLY,
                { _, _ -> throw IOException("Database audit could not read file") }, null).use { db ->
                val wal = db.rawQuery("PRAGMA journal_mode", emptyArray<String>()).use {
                    it.moveToFirst() && it.getString(0).equals("wal", ignoreCase = true)
                }
                // Rollback journals can delay writer COMMIT while a reader holds a shared lock.
                // Bound that window; do not change the business connection's journaling mode.
                val healthy = withTimeoutOrNull(if (wal) 90_000L else 2_000L) {
                    snapshotHealthy(db)
                } ?: throw IOException("Database audit time budget exceeded")
                if (!healthy) RelationCheckObligation(context.context.noBackupFilesDir).requireCheck()
                healthy
            }
        } finally { password.fill(0) }
    }

    internal suspend fun snapshotHealthy(db: SQLiteDatabase, query: String = QUERY): Boolean =
        suspendCancellableCoroutine { continuation ->
            val signal = CancellationSignal()
            continuation.invokeOnCancellation { signal.cancel() }
            try {
                val result = db.rawQuery(query, emptyArray<String>(), signal).use {
                    check(it.moveToFirst())
                    it.getInt(0) == 0
                }
                continuation.resume(result)
            } catch (e: Exception) { continuation.resumeWithException(e) }
        }
}
