package com.dailysatori.ui.feature.book

import com.dailysatori.core.diagnostics.performanceContent
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.dailysatori.ui.component.indicator.LoadingIndicator
import com.dailysatori.ui.component.scaffold.AppScaffold
import com.dailysatori.ui.theme.BorderWidth
import com.dailysatori.ui.theme.Radius
import com.dailysatori.ui.theme.Spacing
import com.dailysatori.ui.feature.book.component.BookAddSearchSheet
import org.koin.androidx.compose.koinViewModel

@Composable
fun BookSearchScreen(
    onBack: () -> Unit = {},
    onBookAdded: (Long, String?) -> Unit = { _, _ -> },
) {
    val viewModel: BookSearchViewModel = koinViewModel()
    val state by viewModel.state.collectAsState()

    LaunchedEffect(state.addedBookId) {
        state.addedBookId?.let { onBookAdded(it, state.analysisMessage) }
    }

    AppScaffold(title = "搜索书籍", onBack = onBack) { modifier ->
        Column(modifier = modifier.fillMaxSize().imePadding().performanceContent()) {
            BookAddSearchSheet(
                state = state,
                onQueryChange = viewModel::updateQuery,
                onSearch = viewModel::search,
                onCancel = viewModel::cancelSearch,
                onRetry = viewModel::retry,
                onAdd = viewModel::addAndAnalyzeBook,
            )
        }
    }
}

@Composable
fun AnalysisStatus(
    isAnalyzing: Boolean,
    step: String,
    message: String?,
    modifier: Modifier = Modifier,
) {
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(Radius.card),
        color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.45f),
        border = BorderStroke(BorderWidth.xs, MaterialTheme.colorScheme.primary.copy(alpha = 0.22f)),
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(Spacing.m),
        ) {
            if (isAnalyzing) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    LoadingIndicator(modifier = Modifier.size(20.dp), size = 20.dp, strokeWidth = 2.dp)
                    Spacer(modifier = Modifier.width(Spacing.xs))
                    Text(
                        step.ifBlank { "正在分析书籍" },
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
            }
            if (message != null) {
                if (isAnalyzing) Spacer(modifier = Modifier.height(Spacing.xs))
                Text(
                    message,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

fun bookAnalysisShowsProgressIndicator(isAnalyzing: Boolean): Boolean = isAnalyzing
