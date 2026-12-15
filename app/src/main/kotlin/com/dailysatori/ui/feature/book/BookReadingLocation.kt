package com.dailysatori.ui.feature.book

import android.content.SharedPreferences
import java.time.LocalDate

internal data class BookReadingLocation(
    val bookId: Long?,
    val viewpointId: Long? = null,
    val wisdomPage: Int = 0,
) : java.io.Serializable

internal data class LibraryBookmark(val date: LocalDate, val viewpointId: Long, val bookId: Long)

private const val libraryBookmarkKey = "library_bookmark"

internal fun SharedPreferences.readLibraryBookmark(): LibraryBookmark? {
    val parts = getString(libraryBookmarkKey, null)?.split(':') ?: return null
    if (parts.size != 3) return null
    val day = parts[0].toLongOrNull()?.takeIf { it in LocalDate.MIN.toEpochDay()..LocalDate.MAX.toEpochDay() } ?: return null
    return LibraryBookmark(LocalDate.ofEpochDay(day), parts[1].toLongOrNull() ?: return null, parts[2].toLongOrNull() ?: return null)
}

internal fun SharedPreferences.writeLibraryBookmark(bookmark: LibraryBookmark) {
    edit().putString(libraryBookmarkKey, "${bookmark.date.toEpochDay()}:${bookmark.viewpointId}:${bookmark.bookId}").apply()
}
