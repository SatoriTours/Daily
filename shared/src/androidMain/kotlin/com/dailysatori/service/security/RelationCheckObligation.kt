package com.dailysatori.service.security

import android.system.Os
import android.system.OsConstants
import java.io.File
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS

/** No business data. Absence means no pending full check, not proof that all relations are good. */
internal class RelationCheckObligation(directory: File) {
    private val marker = File(directory, "database-full-check-required")
    val required: Boolean get() = when {
        Files.isRegularFile(marker.toPath(), NOFOLLOW_LINKS) -> true
        Files.notExists(marker.toPath(), NOFOLLOW_LINKS) -> false
        else -> throw DatabaseSecurityException("数据库验证标记路径异常")
    }

    fun requireCheck() {
        try { Files.createFile(marker.toPath()) } catch (_: FileAlreadyExistsException) { check(required) }
        // The entry, not a payload, is the obligation. Persist its directory before retiring journals.
        val fd = Os.open(marker.parent, OsConstants.O_RDONLY, 0)
        try { Os.fsync(fd) } finally { Os.close(fd) }
    }
    fun verified() {
        if (required) check(marker.delete()) { "数据库验证状态无法更新" }
    }
}
