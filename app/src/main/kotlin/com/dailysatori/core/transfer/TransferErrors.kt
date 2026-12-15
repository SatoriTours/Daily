package com.dailysatori.core.transfer

import com.dailysatori.service.backup.*
import com.dailysatori.service.diagnostics.*
import java.net.NoRouteToHostException
import java.net.SocketTimeoutException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal fun transferErrorKey(failure: Exception, fallback: String): String = when (failure) {
    is TransferConflictException -> "conflict"
    is TransferSpaceException -> "space"
    is IncompatibleTransfer -> "version"
    is TransferExportException -> when (failure.stage) {
        TransferExportStage.PREPARATION -> "snapshot"
        TransferExportStage.KEEPALIVE -> "prepare_network"
        TransferExportStage.ATTACHMENTS -> if (fallback == "invalid") fallback else "snapshot_attachments"
        else -> "snapshot_${failure.stage.code}"
    }
    is NoRouteToHostException -> "wifi"
    is SocketTimeoutException -> "timeout"
    else -> fallback
}

internal fun hasTransferNetworkHelp(error: String) =
    error in setOf("wifi", "connection", "timeout", "prepare_network")

internal suspend fun <T> prepareTransferExport(block: suspend () -> T): T = try {
    transferStep(TransferExportStage.PREPARATION) { block() }
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (failure: Exception) {
    currentCoroutineContext().ensureActive()
    val stage = when (failure) {
        is TransferExportException -> failure.stage
        is TransferSpaceException -> failure.stage
        else -> TransferExportStage.PREPARATION
    }
    DiagnosticLog.diagnostics.emit(DiagnosticCode.OPERATION_FAILED, DiagnosticSource.BACKUP, DiagnosticLevel.WARNING,
        fields = mapOf("operation" to "device_transfer_export", "transferStage" to stage.code,
            "transferFailure" to transferErrorKey(failure, "snapshot")))
    throw failure
}
