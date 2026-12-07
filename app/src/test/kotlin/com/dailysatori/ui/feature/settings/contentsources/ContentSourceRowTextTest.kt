package com.dailysatori.ui.feature.settings.contentsources

import com.dailysatori.service.contentsource.ContentSourceKind
import com.dailysatori.service.contentsource.ContentTransportMode
import com.dailysatori.service.contentsource.LogicalContentSource
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Both linked owners are rendered from synthetic rows, so the list line can be checked without personal
 * data or a device: the line carries account, current transport and the count, while the counterpart's
 * name only ever appears in the menu, the unlink dialog and the detail page.
 */
class ContentSourceRowTextTest {

    private val text = { key: String, arg: String? -> if (arg == null) "[" + key + "]" else "[" + key + ":" + arg + "]" }

    @Test
    fun theExternalOwnerShowsAccountTransportAndCountWithoutTheCounterpartName() {
        val row = linkedRow(activeSide = "external")

        val detail = contentSourceDetailText(
            row = row,
            activeTransportText = "RSS",
            protocolText = "RSS / API",
            countText = { "[count:" + it + "]" },
            currentText = { "[current:" + it + "]" },
        )

        assertEquals("[current:RSS] · [count:4409]", detail, "the account label is blank for this fixture")
        assertFalse(detail.contains("每日新闻简报"), "the counterpart name is not part of the line")
        assertFalse(detail.contains("已关联"), "a merged row does not repeat that it is merged")
        assertEquals("[content_sources.status.enabled]", contentSourceStatusText(row, text))
        assertNull(row.statusArg, "the status never carries the counterpart name")
    }

    @Test
    fun theNewsOwnerShowsTheSameNeutralLineAndKeepsItsNameForTheMenu() {
        val row = linkedRow(activeSide = "remote")

        val detail = contentSourceDetailText(
            row = row,
            activeTransportText = "RSS",
            protocolText = "RSS / API",
            countText = { "[count:" + it + "]" },
            currentText = { "[current:" + it + "]" },
        )

        assertEquals("[current:RSS] · [count:4409]", detail)
        assertEquals("[content_sources.status.enabled]", contentSourceStatusText(row, text))
        assertEquals("每日新闻简报", contentSourceCounterpartLabel(row), "the menu and the unlink dialog still name it")
    }

    @Test
    fun anUnlinkedRowKeepsItsProtocolsAndCarriesNoCounterpart() {
        val row = linkedRow(linkId = null, activeSide = null, linkedLabel = null)

        val detail = contentSourceDetailText(
            row = row,
            activeTransportText = "RSS",
            protocolText = "RSS / API",
            countText = { "[count:" + it + "]" },
            currentText = { "[current:" + it + "]" },
        )

        assertEquals("RSS / API · [count:4409]", detail)
        assertNull(contentSourceCounterpartLabel(row))
    }

    private fun linkedRow(
        linkId: Long? = 7L,
        activeSide: String? = "external",
        linkedLabel: String? = "每日新闻简报",
    ) = LogicalContentSource(
        key = "external-1",
        kind = ContentSourceKind.X_FAVORITES,
        title = "X 收藏",
        accountLabel = "",
        externalSourceId = 1L,
        remoteSourceId = 2L,
        transports = listOf(ContentTransportMode.RSS, ContentTransportMode.API),
        activeTransport = ContentTransportMode.RSS,
        itemCount = 4409,
        statusKey = "content_sources.status.enabled",
        needsAttention = false,
        linkId = linkId,
        linkActiveSide = activeSide,
        linkedLabel = linkedLabel,
    )
}
