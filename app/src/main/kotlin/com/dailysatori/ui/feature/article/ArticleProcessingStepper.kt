package com.dailysatori.ui.feature.article

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import com.dailysatori.ui.theme.BorderWidth
import com.dailysatori.ui.theme.Spacing

@Composable
internal fun ArticleProcessingStepper(
    status: String?,
    progress: String?,
    modifier: Modifier = Modifier,
) {
    val githubStep = when (progress) {
        "Fetching GitHub README" -> 0
        "Generating GitHub overview" -> 1
        else -> null
    }
    val step = githubStep ?: if (status == "retrying") -1 else articleProcessingStepIndex(status, progress)
    val steps = if (githubStep == null) articleProcessingStepLabels.size else 2
    val label = when {
        status == "retrying" -> "等待自动重试"
        progress == "Fetching GitHub README" -> "获取项目资料"
        progress == "Generating GitHub overview" -> "生成项目简介"
        progress == "Fetching X post" -> "获取 X 内容"
        progress == "Translating article" -> "翻译全文"
        progress == "Running AI tasks" -> "整理文章"
        progress == "Content ready" || progress == "Original saved" -> "正文已保存"
        progress == "Cover saved" -> "封面已保存"
        else -> articleProcessingStepLabels.getOrNull(step)
    }
    Column(
        modifier = modifier.fillMaxWidth().padding(horizontal = Spacing.l, vertical = Spacing.xs)
            .semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite },
        verticalArrangement = Arrangement.spacedBy(Spacing.xxs),
    ) {
        Row(
            horizontalArrangement = Arrangement.spacedBy(Spacing.s),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(listOfNotNull("正在更新", label).joinToString(" · "), Modifier.weight(1f),
                style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurface)
            if (step >= 0) Text("${step + 1}/$steps",
                style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Box(Modifier.fillMaxWidth().height(BorderWidth.m).clip(CircleShape)
            .background(MaterialTheme.colorScheme.outlineVariant)) {
            if (step >= 0) Box(Modifier.fillMaxWidth((step + 1f) / steps)
                .height(BorderWidth.m).background(MaterialTheme.colorScheme.primary))
        }
    }
}
