package com.dailysatori.ui.feature.book

import android.content.res.Resources
import com.dailysatori.R
import com.dailysatori.shared.db.Book_viewpoint
import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.decodeFromJsonElement

sealed interface CalendarReading {
    val key: String
    val book: String
    val author: String
    val quote: String
    val content: String
    val story: String
    val artwork: Int
}

internal fun CalendarReading.progressLabel(progress: String) =
    if (this is WisdomEntry) "每日一悟 $progress" else "观点 $progress"

internal class LibraryReading(
    val viewpoint: Book_viewpoint,
    override val book: String,
    override val author: String,
    override val artwork: Int,
) : CalendarReading {
    override val key get() = "book:${viewpoint.id}"
    override val quote get() = viewpointDisplayTitle(viewpoint.title, book).ifBlank { viewpoint.title }
    override val content get() = viewpoint.content
    override val story get() = viewpoint.example
}

@Serializable
data class WisdomEntry(
    val id: String,
    override val book: String,
    override val author: String,
    val ref: String,
    val edition: String,
    val selfTranslated: Boolean,
    override val quote: String,
    override val content: String,
    override val story: String,
    val storyTitle: String,
    val storyNote: String,
    @Transient override val artwork: Int = 0,
) : CalendarReading {
    override val key get() = "wisdom:$id"
    val sourceLine get() = "$ref · $edition" + if (selfTranslated) " · 自译" else ""

    // Keep paired clauses together in both layouts without changing the stored quotation.
    internal val composedQuote: String? get() = when (id) {
        "069" -> quote.replace("，", "，\n")
        "173" -> quote.replace("，", "，\n").replace("。择", "。\n择")
        "181" -> quote.replace("，", "，\n").replace("；", "；\n").replace("一时", "\n一时")
        "216" -> quote.replace("幸福", "\n幸福").replace("，", "，\n").replace("与另", "\n与另")
        "232" -> quote.replace("，", "，\n").replace("得到", "\n得到")
        "249" -> quote.replace("，", "，\n").replace("。我", "。\n我")
        "288", "296", "315", "328" -> quote.replace("，", "，\n")
        "306" -> quote.replaceFirst("，", "，\n").replace("：", "：\n")
        "312" -> quote.replace("；", "；\n")
        "350" -> quote.replace("。", "。\n").replace("、", "、\n")
        else -> null
    }
}

internal fun loadDailyWisdom(resources: Resources): List<WisdomEntry> {
    val raw = resources.openRawResource(R.raw.daily_wisdom).bufferedReader().use { it.readText() }
    val packageName = resources.getResourcePackageName(R.raw.daily_wisdom)
    return parseWisdom(raw) { id -> resources.getIdentifier("wisdom_$id", "drawable", packageName) }
}

private val wisdomNumber = Regex("[0-9]{3}")

internal fun parseWisdom(raw: String, artworkFor: (String) -> Int): List<WisdomEntry> {
    val entries = runCatching { Json.parseToJsonElement(raw) as? JsonArray }.getOrNull() ?: return emptyList()
    return entries.mapNotNull { item ->
        val entry = runCatching { Json.decodeFromJsonElement<WisdomEntry>(item) }.getOrNull() ?: return@mapNotNull null
        if (!wisdomNumber.matches(entry.id) || listOf(entry.book, entry.author, entry.ref, entry.edition,
                entry.quote, entry.content, entry.story, entry.storyTitle, entry.storyNote).any { it.isBlank() }
        ) return@mapNotNull null
        val drawable = artworkFor(entry.id)
        if (drawable == 0) null else entry.copy(artwork = drawable)
    }.distinctBy { it.id }
}
