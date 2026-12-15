package com.dailysatori.service.backup

import com.dailysatori.platform.FileManager
import com.dailysatori.service.security.DatabaseKeyStore
import java.nio.file.Files
import javax.crypto.spec.SecretKeySpec
import kotlin.test.*
import kotlinx.coroutines.CancellationException

class TransferArchiveTest {
    @Test fun onlyKnownHistoricalImageRootsAndCoverNamesCanBecomeTransferPaths() {
        val app = "/data/user/0/com.dailysatori/files/DailySatori"
        fun cover(path: String) = transferPath(path, app, BackupAttachmentSource.ARTICLE_COVER, isImage = true)
        for (path in listOf("images/a.jpg", "$app/images/a.jpg", "/data/data/com.dailysatori/app_flutter/images/a.jpg", "a.jpg")) {
            assertEquals("images/a.jpg", cover(path))
        }
        assertEquals("images/20241025_140752-2408", cover("20241025_140752-2408"))
        assertNull(cover("/data/data/com.dailysatori/app_flutter/images/null"))
        assertNull(cover("https://synthetic.invalid/image.png"))
        for (path in listOf("cache/a.jpg", "/sdcard/app_flutter/images/a.jpg", "file:///tmp/a.jpg",
            "/data/user/0/com.dailysatori/app_flutter/images/../../private.jpg", "images/backup_password.sec",
            "$app/cache/secret.jpg", "images/a\\b.jpg", "/data/user/0/../app_flutter/images/a.jpg")) {
            val error = assertFailsWith<TransferExportException> { cover(path) }
            assertEquals(TransferExportStage.ATTACHMENTS, error.stage)
        }
        for (path in listOf("voice.m4a", "https://synthetic.invalid/voice.m4a")) {
            assertFailsWith<TransferExportException> {
                transferPath(path, app, BackupAttachmentSource.DIARY_ATTACHMENT, isImage = false)
            }
        }
    }

    @Test fun packSeparatesCompressionAndEncryptionErrorsAndRemovesPlaintextZip() {
        val root = Files.createTempDirectory("transfer-pack").toFile()
        try {
            val keys = DatabaseKeyStore(root.resolve("unused")) { SecretKeySpec(ByteArray(32), "AES") }
            val archive = TransferArchive(FileManager(), keys)
            val content = root.resolve("content").apply { mkdir() }
            content.resolve("database.db").writeText("synthetic")
            val payload = root.resolve("payload")
            val zip = root.resolve("payload.zip")
            zip.mkdir()
            val compression = assertFailsWith<TransferExportException> { archive.pack(content, payload, "key") {} }
            assertEquals(TransferExportStage.COMPRESSION, compression.stage)
            assertFalse(payload.exists())
            assertFalse(zip.exists())

            payload.mkdir()
            payload.resolve("block-replacement").createNewFile()
            val encryption = assertFailsWith<TransferExportException> { archive.pack(content, payload, "key") {} }
            assertEquals(TransferExportStage.ENCRYPTION, encryption.stage)
            assertFalse(zip.exists())
            assertTrue(root.listFiles().orEmpty().none { it.name.startsWith("backup-cipher-") })
            val cancelled = CancellationException()
            assertSame(cancelled, assertFailsWith<CancellationException> {
                archive.pack(content, root.resolve("cancelled"), "key") { throw cancelled }
            })
            assertFalse(root.resolve("cancelled").exists())
            assertFalse(zip.exists())
        } finally { root.deleteRecursively() }
    }

    @Test fun missingListIsOnlyForHistoricalImagesInsideRealMediaDirectories() {
        fun link(path: String, image: Boolean = true) =
            BackupAttachmentReference(BackupAttachmentSource.DIARY_ATTACHMENT, 1, 1, path, path, image)
        val paths = setOf("images/cover.png", "diary_images/photo.jpg", "diary/audio/23/1-id.m4a")
        assertTrue(transferGaps(paths.map { link(it) }, paths).isEmpty())
        assertEquals(listOf("images/a.jpg"), transferGaps(listOf(link("images/a.jpg"), link("images/a.jpg")), paths))
        for (invalid in listOf("../a", "images/../a", "cache/secret", "/bad.jpg", "diary_images/backup_password.sec")) {
            assertFails { transferGaps(listOf(link(invalid)), emptySet()) }
        }
        assertFails { transferGaps(listOf(link("diary/audio/1/voice.m4a", false)), paths) }
    }
    @Test fun keystoreEnvelopeAndBodyMustBothAuthenticate() {
        val root = Files.createTempDirectory("transfer-test").toFile()
        try {
            val keys = DatabaseKeyStore(root.resolve("not-installed")) { SecretKeySpec(ByteArray(32) { 42 }, "AES") }
            val archive = TransferArchive(FileManager(), keys)
            val content = root.resolve("content").apply { mkdirs() }
            content.resolve("database.db").writeText("private")
            val media = content.resolve("app_data/diary_images").apply { mkdirs() }
            media.resolve("present.jpg").writeText("test-photo")
            val refs = listOf("present.jpg", "missing.jpg").mapIndexed { i, name ->
                BackupAttachmentReference(BackupAttachmentSource.DIARY_ATTACHMENT, i.toLong(), 1,
                    name, "diary_images/$name", true)
            }
            content.resolve(TransferGapsName).writeText("""["diary_images/missing.jpg"]""")
            val safe = root.resolve("safety")
            archive.protect(content, safe)
            val restored = root.resolve("restore")
            archive.open(safe, restored) {}
            assertEquals("private", restored.resolve("database.db").readText())
            val expected = kotlinx.serialization.json.Json.decodeFromString<List<String>>(
                restored.resolve(TransferGapsName).readText())
            fun verify() {
                val base = restored.resolve("app_data")
                val available = FileManager().listFilesRecursively(base.path)
                    .map { java.io.File(it).relativeTo(base).invariantSeparatorsPath }.toSet()
                check(transferGaps(refs, available) == expected)
            }
            verify()
            assertTrue(restored.resolve("app_data/diary_images/present.jpg").delete())
            assertFails { verify() }
            assertFalse(root.resolve("not-installed").exists())
            val payload = safe.resolve("data")
            val original = payload.readBytes()
            payload.appendBytes(byteArrayOf(1))
            assertFails { archive.open(safe, root.resolve("bad")) {} }
            payload.writeBytes(original)
            assertFailsWith<CancellationException> { archive.open(safe, root.resolve("cancel")) { throw CancellationException() } }
            safe.resolve("key").writeBytes(ByteArray(93))
            assertFails { archive.open(safe, root.resolve("wrong")) {} }
        } finally { root.deleteRecursively() }
    }
}
