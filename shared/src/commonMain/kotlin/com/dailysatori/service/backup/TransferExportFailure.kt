package com.dailysatori.service.backup

import kotlinx.coroutines.CancellationException

enum class TransferExportStage(val code: String) {
    PREPARATION("preparation"), DATABASE("database"), ATTACHMENTS("attachments"),
    COMPRESSION("compression"), ENCRYPTION("encryption"), KEEPALIVE("keepalive"),
}

class TransferExportException(val stage: TransferExportStage, cause: Exception? = null) : IllegalStateException(null, cause)
class TransferSpaceException(val stage: TransferExportStage = TransferExportStage.PREPARATION) : IllegalStateException()
class TransferConflictException : IllegalStateException()

inline fun <T> transferStep(stage: TransferExportStage, enabled: Boolean = true, block: () -> T): T {
    if (!enabled) return block()
    return try {
        block()
    } catch (failure: Exception) {
        when (failure) {
            is CancellationException, is TransferConflictException, is TransferSpaceException,
            is TransferExportException -> throw failure
            else -> throw TransferExportException(stage, failure)
        }
    }
}
