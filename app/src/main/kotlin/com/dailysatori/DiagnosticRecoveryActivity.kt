package com.dailysatori

import android.content.Intent
import android.os.Bundle
import android.net.Uri
import android.provider.Settings
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import com.dailysatori.core.diagnostics.DiagnosticRecoveryReader
import com.dailysatori.core.diagnostics.DiagnosticExitInfoReader
import com.dailysatori.ui.feature.settings.diagnostics.DiagnosticRecoveryScreen
import com.dailysatori.ui.feature.settings.diagnostics.DiagnosticRecoveryViewModel
import com.dailysatori.ui.theme.*
import java.io.File

/** Launcher and manual export shortcut run independently of the normal startup pipeline. */
class DiagnosticRecoveryActivity : ComponentActivity() {
    private val installer = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { }
    private val installPermission = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        if (packageManager.canRequestPackageInstalls()) installUpdate() else viewModel.installFailed()
    }
    private val viewModel by viewModels<DiagnosticRecoveryViewModel> {
        object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T = DiagnosticRecoveryViewModel(
                DiagnosticRecoveryReader(File(noBackupFilesDir, "diagnostics"), File(noBackupFilesDir, "diagnostic-recovery"),
                    installedAtMs = packageManager.getPackageInfo(packageName, 0).lastUpdateTime,
                    previousExit = { since -> DiagnosticExitInfoReader.read(applicationContext, since, packageName) }),
                applicationContext, intent.action == ACTION_EXPORT,
            ) as T
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        val splashScreen = installSplashScreen()
        super.onCreate(savedInstanceState)
        if (savedInstanceState == null && intent.action == Intent.ACTION_MAIN && intent.hasCategory(Intent.CATEGORY_LAUNCHER) &&
            intent.data == null && DiagnosticRecoveryReader.hasNoRecoveryInputs(
                File(noBackupFilesDir, "diagnostics"), File(noBackupFilesDir, "diagnostic-recovery"),
            )) {
            splashScreen.setKeepOnScreenCondition { true }
            continueToMain()
            return
        }
        // Transfer the launch window to MainActivity without drawing an empty routing frame.
        splashScreen.setKeepOnScreenCondition { !viewModel.state.value.showRecovery }
        var recoveryAttached = false
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch { viewModel.startup.collect { if (!isFinishing) continueToMain() } }
                if (!recoveryAttached) launch {
                    viewModel.state.first { it.showRecovery }
                    recoveryAttached = true
                    enableEdgeToEdge()
                    setContent { DailySatoriTheme { DiagnosticRecoveryScreen(viewModel, ::installUpdate) } }
                }
            }
        }
    }

    private fun continueToMain() {
        // Keep consuming the one-shot startup event and routing atomic across Activity recreation.
        DiagnosticRecoveryReader.startupStarted(File(noBackupFilesDir, "diagnostics"))
        startActivity(Intent(this, MainActivity::class.java).addFlags(
            Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_NO_ANIMATION,
        ))
        finish()
        @Suppress("DEPRECATION")
        overridePendingTransition(0, 0)
    }

    private fun installUpdate() {
        try {
            if (!packageManager.canRequestPackageInstalls()) {
                installPermission.launch(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:$packageName")))
                return
            }
            val installIntent = viewModel.createInstallIntent()
            if (installIntent == null) viewModel.installFailed() else installer.launch(installIntent)
        } catch (_: Exception) { viewModel.installFailed() }
    }

    companion object { const val ACTION_EXPORT = "com.dailysatori.action.EXPORT_DIAGNOSTICS" }
}
