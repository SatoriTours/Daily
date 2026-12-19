package com.dailysatori.service.backup

import com.dailysatori.config.DatabaseConfig
import com.dailysatori.service.security.*
import com.dailysatori.shared.db.DailySatoriDatabase
import java.io.File
import java.nio.file.Files
import kotlin.test.*

class DeviceTransferCipherTest {
    @Test fun distinctKeysExcludeWebSessionsAndPauseWorkWithoutChangingLiveRows() {
        val bin = System.getenv("SQLCIPHER_BIN")
        org.junit.Assume.assumeTrue(bin != null && File(bin).canExecute())
        val root = Files.createTempDirectory("transfer-cipher").toFile()
        val cipher = object : SecretValueCipher {
            override fun isEncrypted(value: String) = value.startsWith("enc:v1:")
            override fun encrypt(value: String) = error("unexpected")
            override fun decrypt(value: String) = error("unexpected")
        }
        fun open(path: String, key: DatabaseKey) = HostSqlCipherDriver(bin!!, File(path)).also { driver ->
            driver.run("PRAGMA key = \"${key.sqlCipherPassword().decodeToString()}\"; PRAGMA foreign_keys=ON;")
        }
        try {
            val sourceKey = DatabaseKey.generate()
            val packageKey = DatabaseKey.generate()
            val localKey = DatabaseKey.generate()
            val file = root.resolve("package").path
            val local = root.resolve("local").path
            open(root.resolve("source").path, sourceKey).use { live ->
                DailySatoriDatabase.Schema.create(live)
                live.run("INSERT INTO setting(key,value,created_at,updated_at) VALUES" +
                    "('schema_version','${DatabaseConfig.currentSchemaVersion}',1,1),('openai_token','test-value',1,1);")
                live.run("INSERT INTO session(session_id,last_accessed_at,created_at,updated_at) VALUES('browser',1,1,1);")
                live.run("INSERT INTO async_task(type,status,payload_json,created_at,updated_at) VALUES('save_article','queued','{}',1,1);")
                prepareVectorFreeSnapshot(file, packageKey, live, ::open)
                open(file, packageKey).use { BackupDatabaseData(it).transferCopy(cipher, false) }
                prepareVectorFreeSnapshot(file, packageKey, null, ::open)
                open(file, packageKey).use {
                    BackupDatabaseData(it).transferCopy(cipher, true)
                    exportEncryptedDatabase(it, local, localKey)
                }
                assertEquals(listOf("browser"), sqlStrings(live, "SELECT session_id FROM session"))
                assertEquals(listOf("queued"), sqlStrings(live, "SELECT status FROM async_task"))
            }
            installTransferCopy(local, file)
            open(file, localKey).use {
                val copy = BackupDatabaseData(it)
                copy.prepareRestore("/new/DailySatori", "local-folder")
                copy.pauseTransferredTasks()
                checkIntegrity(it)
                assertEquals(listOf("test-value"), sqlStrings(it, "SELECT value FROM setting WHERE key='openai_token'"))
                assertEquals(listOf("failed"), sqlStrings(it, "SELECT status FROM async_task"))
                assertEquals(emptyList(), sqlStrings(it, "SELECT session_id FROM session"))
            }
        } finally { root.deleteRecursively() }
    }
}
