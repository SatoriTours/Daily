package com.dailysatori.ui.feature.settings.contentsources

import com.dailysatori.service.contentsource.ContentTransportMode
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The timeline add entry must really carry both ways of reading, and the API choice must reach the editor. */
class XTimelineCreateEntryTest {

    @Test
    fun theTimelinePresetOffersBothRssAndAccountAuthorization() {
        val preset = ContentSourcePreset.X_TIMELINE

        assertEquals(listOf(ContentTransportMode.API, ContentTransportMode.RSS), preset.transports)
        assertTrue(preset.titleKey.startsWith("content_sources."))
    }

    @Test
    fun choosingApiOpensTheTimelineApiEditorNotTheRssOne() {
        assertEquals(
            SourceTarget.News(null, "x-timeline-api"),
            createTarget(ContentSourcePreset.X_TIMELINE, ContentTransportMode.API),
        )
        assertEquals(
            SourceTarget.News(null, "x-timeline-rss"),
            createTarget(ContentSourcePreset.X_TIMELINE, ContentTransportMode.RSS),
        )
    }
}
