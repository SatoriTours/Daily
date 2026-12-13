package com.dailysatori.ui.feature.book.component

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Cancel
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.outlined.Language
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.dailysatori.service.book.BookSearchMode
import com.dailysatori.service.book.BookSearchResult
import com.dailysatori.ui.feature.book.AnalysisStatus
import com.dailysatori.ui.feature.book.BookContentSearchResultItem
import com.dailysatori.ui.feature.book.BookContentSearchState
import com.dailysatori.ui.feature.book.BookSearchState
import com.dailysatori.ui.feature.book.bookContentSearchBookLine
import com.dailysatori.ui.feature.book.bookContentSearchPreview
import com.dailysatori.ui.feature.book.bookResultIntroductionPreviewLength
import com.dailysatori.ui.feature.book.bookResultPrimaryActionText
import com.dailysatori.ui.feature.book.bookResultSourceActionDescription
import com.dailysatori.ui.feature.book.bookResultSourceActionText
import com.dailysatori.ui.feature.book.bookSearchNotice
import com.dailysatori.ui.feature.book.bookSearchRetryActionText
import com.dailysatori.ui.feature.book.bookSourceOpenFailureMessage
import com.dailysatori.ui.feature.book.bookSourceUrl
import com.dailysatori.ui.feature.book.booksAddSearchLoadingText
import com.dailysatori.ui.feature.book.booksAddSheetTitle
import com.dailysatori.ui.feature.book.booksContentSearchLoadingText
import com.dailysatori.ui.feature.book.booksContentSearchSheetTitle
import com.dailysatori.ui.theme.*

private object BookLineStyle {
    val textSize = 16.sp
    val lineHeight = 20.sp
    const val maxSheetFraction = .82f
}

@Composable
internal fun BookAddSearchSheet(
    state: BookSearchState,
    onQueryChange: (String) -> Unit,
    onSearch: () -> Unit,
    onCancel: () -> Unit,
    onRetry: () -> Unit,
    onAdd: (BookSearchResult) -> Unit,
    onClose: (() -> Unit)? = null,
) {
    val keyboard = LocalSoftwareKeyboardController.current
    val uriHandler = LocalUriHandler.current
    var sourceError by remember(state.query, state.isLoading) { mutableStateOf<String?>(null) }
    val maxHeight = LocalConfiguration.current.screenHeightDp.dp * BookLineStyle.maxSheetFraction
    Column(if (onClose == null) Modifier.fillMaxWidth() else Modifier.fillMaxWidth().heightIn(max = maxHeight)) {
        if (onClose != null) BookAddHeader(onClose)
        BookSearchLine(state, onQueryChange, onCancel) {
            keyboard?.hide()
            onSearch()
        }
        // The sheet already handles IME and navigation insets. Only the content below the input scrolls.
        key(state.requestId, state.isAnalyzing) {
            LazyColumn(
                modifier = Modifier.fillMaxWidth().weight(1f, fill = false),
                contentPadding = PaddingValues(start = Spacing.m, end = Spacing.m, bottom = Spacing.m),
            ) {
                item {
                    BookSearchStatus(state, sourceError) {
                        keyboard?.hide()
                        onRetry()
                    }
                }
                items(state.visibleResults) { result ->
                    BookSearchEntry(result, state.mode, state.isAnalyzing, onAdd = { onAdd(result) }) { url ->
                        sourceError = null
                        runCatching { uriHandler.openUri(url) }
                            .onFailure { sourceError = bookSourceOpenFailureMessage() }
                    }
                }
            }
        }
    }
}

@Composable
private fun BookAddHeader(onClose: () -> Unit) {
    Column(Modifier.fillMaxWidth().padding(top = Spacing.s + Spacing.xxs)) {
        Spacer(
            Modifier.align(Alignment.CenterHorizontally).size(IconSize.xl, Spacing.xs)
                .background(MaterialTheme.colorScheme.onSurface.copy(alpha = .16f), RoundedCornerShape(Radius.circular)),
        )
        Row(
            Modifier.fillMaxWidth().padding(start = Spacing.m, end = Spacing.xs, top = Spacing.xs),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(booksAddSheetTitle(), Modifier.weight(1f), style = MaterialTheme.typography.titleLarge.editorial())
            IconButton(onClick = onClose, modifier = Modifier.size(Height.touchTarget)) {
                Icon(Icons.Default.Close, "关闭添加书籍", Modifier.size(IconSize.m), tint = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

@Composable
private fun BookSearchLine(
    state: BookSearchState,
    onQueryChange: (String) -> Unit,
    onCancel: () -> Unit,
    onSearch: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    var focused by remember { mutableStateOf(false) }
    val style = MaterialTheme.typography.bodyMedium.copy(
        fontSize = BookLineStyle.textSize, lineHeight = BookLineStyle.lineHeight, color = colors.onSurface,
    )
    fun submit() {
        if (state.canSubmit) onSearch()
    }
    Row(
        Modifier.fillMaxWidth().padding(horizontal = Spacing.m).drawBehind {
            // Place the rule inside the touch row, leaving room for scaled text descenders.
            val inset = ((size.height - style.lineHeight.toPx()) / 2 - (Spacing.xs + Spacing.xxs).toPx())
                .coerceIn(0f, Spacing.s.toPx())
            val y = size.height - inset
            drawLine(if (focused) colors.primary else colors.outlineVariant, Offset(0f, y), Offset(size.width, y),
                if (focused) BorderWidth.m.toPx() else BorderWidth.s.toPx())
        },
        verticalAlignment = Alignment.CenterVertically,
    ) {
        BasicTextField(
            value = state.query,
            onValueChange = onQueryChange,
            enabled = !state.isAnalyzing,
            singleLine = true,
            textStyle = style,
            modifier = Modifier.weight(1f).heightIn(min = Height.touchTarget).onFocusChanged { focused = it.isFocused },
            cursorBrush = SolidColor(colors.primary),
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
            keyboardActions = KeyboardActions(onSearch = { submit() }),
            decorationBox = { field ->
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Default.Search, null, Modifier.size(IconSize.s),
                        tint = if (focused) colors.primary else colors.onSurfaceVariant)
                    Spacer(Modifier.width(Spacing.s))
                    Box(Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
                        if (state.query.isEmpty()) Text("书名或作者", style = style, color = colors.onSurfaceVariant, maxLines = 1)
                        field()
                    }
                }
            },
        )
        if (state.query.isNotEmpty() && !state.isAnalyzing) {
            IconButton(onClick = { onQueryChange("") }, modifier = Modifier.size(Height.touchTarget)) {
                Icon(Icons.Default.Cancel, "清空搜索内容", Modifier.size(IconSize.xs), tint = colors.onSurfaceVariant.copy(alpha = .65f))
            }
        }
        val enabled = state.isLoading || state.canSubmit
        Box(
            Modifier.sizeIn(minWidth = Height.touchTarget, minHeight = Height.touchTarget)
                .clickable(enabled = enabled, role = Role.Button) { if (state.isLoading) onCancel() else submit() },
            contentAlignment = Alignment.CenterEnd,
        ) {
            Text(if (state.isLoading) "取消" else "搜索", style = style, fontWeight = FontWeight.SemiBold,
                color = if (enabled) colors.primary else colors.primary.copy(alpha = .38f))
        }
    }
}

@Composable
private fun BookSearchStatus(state: BookSearchState, sourceError: String?, onRetry: () -> Unit) {
    Row(Modifier.fillMaxWidth().padding(top = Spacing.s), verticalAlignment = Alignment.CenterVertically) {
        Icon(Icons.Outlined.Language, null, Modifier.size(IconSize.xs), tint = MaterialTheme.colorScheme.primary)
        Spacer(Modifier.width(Spacing.xs))
        Text(
            bookSearchNotice(null),
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
    if (state.isLoading || state.mode != null) {
        Text(
            if (state.isLoading) booksAddSearchLoadingText() else bookSearchNotice(state.mode),
            Modifier.padding(top = Spacing.xs),
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
    if (state.isAnalyzing || state.analysisMessage != null) {
        AnalysisStatus(state.isAnalyzing, state.analysisStep, state.analysisMessage, Modifier.padding(top = Spacing.s))
    }
    if (state.error != null) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(state.error, Modifier.weight(1f), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
            TextButton(onClick = onRetry, enabled = state.failedAnalysis != null || state.canSubmit) {
                Text(if (state.failedAnalysis != null) "重新生成" else bookSearchRetryActionText())
            }
        }
    }
    if (sourceError != null) {
        Text(sourceError, Modifier.padding(top = Spacing.xs), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
    }
}

@Composable
private fun BookSearchEntry(
    result: BookSearchResult,
    mode: BookSearchMode?,
    isAnalyzing: Boolean,
    onAdd: () -> Unit,
    onOpenSource: (String) -> Unit,
) {
    val source = bookSourceUrl(result)
    val colors = MaterialTheme.colorScheme
    val typography = MaterialTheme.typography
    Column(Modifier.fillMaxWidth().padding(top = Spacing.s)) {
        HorizontalDivider(color = colors.outline, thickness = BorderWidth.xs)
        Row(Modifier.fillMaxWidth().padding(top = Spacing.s), verticalAlignment = Alignment.CenterVertically) {
            Text(result.title, Modifier.weight(1f), style = typography.titleMedium.editorial())
            if (source != null || mode == BookSearchMode.ModelOnly) {
                Text(
                    if (source != null) "联网来源" else "仅 AI 参考",
                    Modifier.padding(start = Spacing.s)
                        .background(if (source != null) colors.tertiaryContainer else colors.secondaryContainer, RoundedCornerShape(Radius.circular))
                        .padding(horizontal = Spacing.s, vertical = Spacing.xxs),
                    style = typography.labelSmall,
                    color = if (source != null) colors.onTertiaryContainer else colors.onSecondaryContainer,
                )
            }
        }
        if (result.author.isNotBlank()) {
            Text(result.author, Modifier.padding(top = Spacing.xs), style = typography.labelMedium, color = colors.onSurfaceVariant)
        }
        if (result.introduction.isNotBlank()) {
            Text(bookContentSearchPreview(result.introduction, bookResultIntroductionPreviewLength()),
                Modifier.padding(top = Spacing.xs), style = typography.bodySmall, color = colors.onSurfaceVariant)
        }
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            if (source != null) {
                Row(
                    Modifier.weight(1f).heightIn(min = Height.touchTarget)
                        .clickable(onClickLabel = bookResultSourceActionDescription(), role = Role.Button) { onOpenSource(source) },
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(Icons.AutoMirrored.Filled.OpenInNew, null, Modifier.size(IconSize.xs), tint = colors.primary)
                    Spacer(Modifier.width(Spacing.xs))
                    Text(bookResultSourceActionText(), style = typography.labelMedium, color = colors.primary)
                }
            } else Spacer(Modifier.weight(1f))
            Button(onClick = onAdd, enabled = !isAnalyzing,
                contentPadding = PaddingValues(horizontal = Spacing.m, vertical = Spacing.xs)) {
                Icon(Icons.Default.Add, null, Modifier.size(IconSize.xs))
                Spacer(Modifier.width(Spacing.xs))
                Text(bookResultPrimaryActionText(isAnalyzing), style = typography.bodySmall)
            }
        }
    }
}

@Composable
internal fun BookContentSearchSheet(
    state: BookContentSearchState,
    onQueryChange: (String) -> Unit,
    onResultClick: (BookContentSearchResultItem) -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = Spacing.m)
            .padding(bottom = Spacing.xxl),
    ) {
        Text(booksContentSearchSheetTitle(), style = MaterialTheme.typography.titleLarge.editorial(), fontWeight = FontWeight.SemiBold)
        Spacer(modifier = Modifier.height(Spacing.s))
        OutlinedTextField(
            value = state.query,
            onValueChange = onQueryChange,
            modifier = Modifier.fillMaxWidth(),
            placeholder = { Text("搜索书名、作者或观点...") },
            leadingIcon = { Icon(Icons.Default.Search, contentDescription = null) },
            singleLine = true,
            shape = RoundedCornerShape(Radius.s),
        )
        if (state.query.isNotBlank() && !state.hasSearched) SearchSheetStatus(booksContentSearchLoadingText())
        LazyColumn(modifier = Modifier.fillMaxWidth().height(420.dp)) {
            items(state.visibleResults.take(12)) { result ->
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { onResultClick(result) }
                        .padding(top = Spacing.s)
                        .clip(RoundedCornerShape(Radius.card))
                        .background(MaterialTheme.colorScheme.surface)
                        .border(BorderWidth.xs, MaterialTheme.colorScheme.outline, RoundedCornerShape(Radius.card))
                        .padding(Spacing.s),
                ) {
                    Text(result.title, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold)
                    Text(bookContentSearchBookLine(result.bookTitle, result.author), style = MaterialTheme.typography.labelSmall)
                    Text(
                        bookContentSearchPreview(result.content),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = Spacing.xxs),
                    )
                    if (result.example.isNotBlank()) {
                        Text(
                            "例子：${bookContentSearchPreview(result.example, 42)}",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(top = Spacing.xxs),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun SearchSheetStatus(text: String) {
    Text(
        text,
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.primary,
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = Spacing.s)
            .clip(RoundedCornerShape(Radius.s))
            .background(MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.35f))
            .padding(Spacing.s),
    )
}
