package com.dailysatori.core.transfer

import com.dailysatori.core.diagnostics.DiagnosticExporter
import com.dailysatori.core.diagnostics.DiagnosticStore
import com.dailysatori.service.backup.*
import com.dailysatori.service.diagnostics.*
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.file.Files
import kotlin.test.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Test

class TransferExportErrorsTest {
    @Test fun realKeepaliveFailureAndLocalIoExportDifferentSafeReasons() = runBlocking {
        val root = Files.createTempDirectory("transfer-diagnostics").toFile()
        val previous = DiagnosticLog.diagnostics
        val synthetic = "/private/synthetic-attachment"
        try {
            DiagnosticStore(root).use { store ->
                DiagnosticLog.diagnostics = Diagnostics(store)
                val host = InetAddress.getLoopbackAddress()
                ServerSocket(0, 1, host).use { listener ->
                    Socket(host, listener.localPort).use { other ->
                        listener.accept().use { socket ->
                            val peer = TransferPeer(socket, pulseMs = 20, silenceMs = 200)
                            val local = assertFailsWith<TransferExportException> {
                                prepareTransferExport {
                                    peer.busy(exporting = true) {
                                        transferStep(TransferExportStage.DATABASE) { throw EOFException(synthetic) }
                                    }
                                }
                            }
                            assertEquals("snapshot_database", transferErrorKey(local, "connection"))
                            DataOutputStream(other.getOutputStream()).writeUTF(synthetic)
                            val network = assertFailsWith<TransferExportException> {
                                prepareTransferExport { peer.busy(exporting = true) { delay(5_000) } }
                            }
                            assertEquals("prepare_network", transferErrorKey(network, "snapshot"))
                        }
                    }
                }
                val space = TransferSpaceException(TransferExportStage.COMPRESSION)
                assertSame(space, assertFailsWith<TransferSpaceException> { prepareTransferExport { throw space } })
                val unknown = assertFailsWith<TransferExportException> { prepareTransferExport { error(synthetic) } }
                assertEquals("snapshot", transferErrorKey(unknown, "connection"))
                val cancel = CancellationException(synthetic)
                assertSame(cancel, assertFailsWith<CancellationException> { prepareTransferExport { throw cancel } })
                DiagnosticLog.diagnostics.emit(DiagnosticCode.OPERATION_FAILED, DiagnosticSource.BACKUP,
                    fields = mapOf("transferStage" to synthetic, "transferFailure" to synthetic, "path" to synthetic))
                store.snapshot(System.currentTimeMillis()).use { snapshot ->
                    val output = ByteArrayOutputStream()
                    DiagnosticExporter("test", 1, 26).write(snapshot, output)
                    val text = output.toString("UTF-8")
                    assertTrue(text.contains("\"transferStage\":\"database\",\"transferFailure\":\"snapshot_database\""))
                    assertTrue(text.contains("\"transferStage\":\"keepalive\",\"transferFailure\":\"prepare_network\""))
                    assertTrue(text.contains("\"transferStage\":\"compression\",\"transferFailure\":\"space\""))
                    assertTrue(text.contains("\"transferStage\":\"preparation\",\"transferFailure\":\"snapshot\""))
                    assertEquals(4, text.lineSequence().count { it.contains("\"operation\":\"device_transfer_export\"") })
                    assertFalse(text.contains(synthetic))
                }
            }
        } finally {
            DiagnosticLog.diagnostics = previous
            root.deleteRecursively()
        }
    }

    @Test fun receiverAttachmentValidationKeepsTheInvalidRestoreMessage() {
        val failure = TransferExportException(TransferExportStage.ATTACHMENTS)
        assertEquals("invalid", transferErrorKey(failure, "invalid"))
        assertEquals("snapshot_attachments", transferErrorKey(failure, "snapshot"))
    }

    @Test fun onlyConnectivityFailuresIncludeNetworkTroubleshooting() {
        for (error in listOf("wifi", "connection", "timeout", "prepare_network"))
            assertTrue(hasTransferNetworkHelp(error))
        for (error in listOf("snapshot", "snapshot_database", "snapshot_attachments", "snapshot_encryption",
            "snapshot_compression", "space", "conflict", "version", "invalid", "bad_qr"))
            assertFalse(hasTransferNetworkHelp(error))
    }
}
