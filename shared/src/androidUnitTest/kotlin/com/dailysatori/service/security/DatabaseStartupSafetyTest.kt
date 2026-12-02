package com.dailysatori.service.security

import android.content.Context
import android.content.ContextWrapper
import com.dailysatori.platform.PlatformContext
import java.io.File
import kotlin.io.path.createTempDirectory
import kotlin.test.*

class DatabaseStartupSafetyTest {
    @Test fun invalidFullCheckMarkerNeverTruncatesItsTarget() = withContext { context ->
        val owner = context.noBackupFilesDir.apply { mkdirs() }
        val original = File(owner, "fixture").apply { writeText("must survive") }
        java.nio.file.Files.createSymbolicLink(File(owner, "database-full-check-required").toPath(), original.toPath())
        val obligation = RelationCheckObligation(owner)
        assertFailsWith<DatabaseSecurityException> { obligation.requireCheck() }
        assertFailsWith<DatabaseSecurityException> { obligation.required }
        assertEquals("must survive", original.readText())
    }

    @Test fun nonRegularSourcePreservesCandidateSidecarsAndKeyBeforeRecovery() = withContext { context ->
        val database = context.getDatabasePath("daily_satori.db").apply { mkdirs() }
        val candidate = context.getDatabasePath("daily_satori.encrypted-candidate")
        val inputs = listOf("", "-wal", "-shm", "-journal").associate { suffix ->
            File(candidate.path + suffix) to ("recoverable" + suffix).encodeToByteArray()
        }
        inputs.forEach { (file, bytes) -> file.writeBytes(bytes) }
        val wrapped = File(context.noBackupFilesDir.apply { mkdirs() }, "database_key.sec")
        val temporary = File(context.cacheDir, "verify_temp").apply { mkdirs() }
        for (hasKey in listOf(false, true)) {
            if (hasKey) wrapped.writeText("opaque existing envelope")
            val progress = mutableListOf<PreparationProgress>()
            val failure = assertFails { DatabaseBootstrap.prepare(PlatformContext(context), progress::add) }
            inputs.forEach { (file, bytes) ->
                assertTrue(file.isFile, file.name)
                assertContentEquals(bytes, file.readBytes(), file.name)
            }
            assertTrue(database.isDirectory)
            if (hasKey) assertEquals("opaque existing envelope", wrapped.readText()) else assertFalse(wrapped.exists())
            assertTrue(temporary.isDirectory)
            assertTrue(progress.isEmpty())
            assertIs<DatabaseSecurityException>(failure)
        }
    }

    @Test fun missingKeyCannotReplaceExistingDatabaseAndInterruptedBackupPlaintextIsCleaned() = withContext { context ->
        val database = context.getDatabasePath("daily_satori.db").apply { parentFile.mkdirs(); writeText("existing encrypted database") }
        val cache = context.cacheDir.apply { mkdirs() }
        val temporary = File(cache, "temp_2026-10-09-12-00-00").apply { mkdirs() }
        File(temporary, "database_key.json").writeText("temporary portable key")
        val zip = File(cache, "daily_satori_backup_2026-10-09-12-00-00.zip").apply { writeText("private plaintext archive") }
        val user = File(cache, "unrelated-user-file").apply { writeText("keep") }
        assertFailsWith<DatabaseSecurityException> { DatabaseBootstrap.prepare(PlatformContext(context)) }
        assertEquals("existing encrypted database", database.readText())
        assertFalse(File(context.noBackupFilesDir, "database_key.sec").exists())
        assertFalse(temporary.exists())
        assertFalse(zip.exists())
        assertEquals("keep", user.readText())
    }

    @Test fun missingActiveDatabaseCannotEraseAnExistingCandidateOrWrappedKey() = withContext { context ->
        val candidate = context.getDatabasePath("daily_satori.encrypted-candidate").apply { parentFile.mkdirs(); writeText("possibly recoverable data") }
        assertFailsWith<DatabaseSecurityException> { DatabaseBootstrap.prepare(PlatformContext(context)) }
        assertEquals("possibly recoverable data", candidate.readText())
        assertFalse(context.getDatabasePath("daily_satori.db").exists())
    }

    @Test fun ambiguousPendingOperationsStopBeforeReplacingAnyUserData() = withContext { context ->
        val database = context.getDatabasePath("daily_satori.db").apply { parentFile!!.mkdirs(); writeText("keep-original-db") }
        val roots = listOf("database-install", "database-schema-install")
        roots.forEach { name ->
            File(context.noBackupFilesDir, name).apply { mkdirs(); File(this, "ready").writeText("ready") }
        }
        assertFails { DatabaseBootstrap.prepare(PlatformContext(context)) }
        assertEquals("keep-original-db", database.readText())
        roots.forEach { assertTrue(File(context.noBackupFilesDir, "$it/ready").isFile) }
    }

    private fun withContext(block: (TestContext) -> Unit) {
        val root = createTempDirectory().toFile()
        try {
            val unsafeClass = Class.forName("sun.misc.Unsafe")
            val unsafe = unsafeClass.getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null)
            val context = unsafeClass.getMethod("allocateInstance", Class::class.java).invoke(unsafe, TestContext::class.java) as TestContext
            context.root = root
            block(context)
        } finally { root.deleteRecursively() }
    }
    private class TestContext : ContextWrapper(null) {
        lateinit var root: File
        override fun getApplicationContext(): Context = this
        override fun getFilesDir() = File(root, "files")
        override fun getNoBackupFilesDir() = File(root, "private")
        override fun getCacheDir() = File(root, "cache")
        override fun getDatabasePath(name: String) = File(root, "databases/$name")
    }
}
