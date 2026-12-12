package com.dailysatori.core.startup

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import com.dailysatori.R
import com.dailysatori.service.security.PreparationProgress
import com.dailysatori.service.security.PreparationStep
import com.dailysatori.ui.theme.*

@Composable
internal fun StartupScreen(state: StartupState, progress: PreparationProgress?, onRetry: () -> Unit, onDiagnostics: () -> Unit) {
    val failed = state == StartupState.Failed
    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        Box(Modifier.safeDrawingPadding().padding(Spacing.l), contentAlignment = Alignment.Center) {
            Column(
                Modifier.widthIn(max = Breakpoint.mobile).fillMaxWidth().verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(Spacing.m),
            ) {
                val current = progress?.current
                val rolledBack = progress?.rolledBack == true
                if (failed || progress != null) {
                    val label = if (!failed && progress != null && current != null)
                        stringResource(R.string.startup_step, progress.completed.size + 1)
                    else stringResource(R.string.startup_preparing)
                    Text(label, style = AppTypography.labelLarge, color = MaterialTheme.colorScheme.primary)
                }
                val title = when {
                    failed -> R.string.startup_failed
                    rolledBack -> R.string.startup_rolled_back
                    current != null -> current.label
                    progress == null -> R.string.startup_loading
                    else -> R.string.startup_checking
                }
                Text(stringResource(title), style = AppTypography.headlineSmall,
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                if (!failed && !rolledBack) LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                if (failed && (rolledBack || current == PreparationStep.ROLLBACK)) {
                    Text(stringResource(if (rolledBack) R.string.startup_rolled_back else R.string.startup_rollback_unconfirmed),
                        style = AppTypography.bodyMedium, color = MaterialTheme.colorScheme.onSurface)
                } else if (!rolledBack && progress != null && progress.completed.isNotEmpty()) {
                    val recent = progress.completed.takeLast(2).map { stringResource(it.label) }
                    Text(stringResource(R.string.startup_completed, progress.completed.size,
                        recent.joinToString(stringResource(R.string.startup_separator))),
                        style = AppTypography.bodyMedium, color = MaterialTheme.colorScheme.tertiary)
                }
                if (failed || progress != null) {
                    Text(stringResource(if (failed) R.string.startup_failed_description else R.string.startup_preparing_description),
                        style = AppTypography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                if (failed) {
                    Button(onClick = onRetry) { Text(stringResource(R.string.startup_retry)) }
                    TextButton(onClick = onDiagnostics) { Text(stringResource(R.string.startup_diagnostics)) }
                }
            }
        }
    }
}

private val PreparationStep.label: Int get() = when (this) {
    PreparationStep.CHECK_SOURCE -> R.string.startup_check_source
    PreparationStep.SNAPSHOT -> R.string.startup_snapshot
    PreparationStep.COPY -> R.string.startup_copy
    PreparationStep.MIGRATE -> R.string.startup_migrate
    PreparationStep.VERIFY_COPY -> R.string.startup_verify_copy
    PreparationStep.COMPARE_COPY -> R.string.startup_compare_copy
    PreparationStep.COMPARE_SOURCE -> R.string.startup_compare_source
    PreparationStep.STAGE_INSTALL -> R.string.startup_stage_install
    PreparationStep.INSTALL_FILES -> R.string.startup_install_files
    PreparationStep.VERIFY_INSTALLED -> R.string.startup_verify_installed
    PreparationStep.ROLLBACK -> R.string.startup_rollback
    PreparationStep.CREATE_ENCRYPTED -> R.string.startup_create_encrypted
    PreparationStep.ENCRYPT_COPY -> R.string.startup_encrypt_copy
    PreparationStep.CONVERT_FIELDS -> R.string.startup_convert_fields
    PreparationStep.CHECK_BACKUP -> R.string.startup_check_backup
    PreparationStep.RESTORE_FILES -> R.string.startup_restore_files
    PreparationStep.OPEN_APP -> R.string.startup_open_app
}
