package com.dailysatori.ui.feature.settings.contentsources

import com.dailysatori.service.contentsource.LogicalContentSource

/**
 * Row texts of the content source list, kept as pure functions so both linked owners can be checked
 * without a device or personal data. The line carries only what is useful to read; the counterpart's
 * name belongs to the menu, the unlink dialog and the detail page.
 */
internal fun contentSourceDetailText(
    row: LogicalContentSource,
    activeTransportText: String,
    protocolText: String,
    countText: (Long) -> String,
    currentText: (String) -> String,
): String = buildString {
    if (row.accountLabel.isNotBlank()) append(row.accountLabel).append(" · ")
    append(if (row.linkId != null) currentText(activeTransportText) else protocolText)
    if (row.itemCount > 0) append(" · ").append(countText(row.itemCount))
}

/** Right-hand status of a row; it never names the linked counterpart. */
internal fun contentSourceStatusText(
    row: LogicalContentSource,
    text: (key: String, arg: String?) -> String,
): String = text(row.statusKey, row.statusArg)

/** The counterpart name the menu and the unlink dialog show, or null when the row is not linked. */
internal fun contentSourceCounterpartLabel(row: LogicalContentSource): String? =
    row.linkedLabel?.takeIf { row.linkId != null && it.isNotBlank() }
