package com.dailysatori.core.transfer

import com.dailysatori.config.DatabaseConfig
import com.dailysatori.service.backup.TransferExportStage
import com.dailysatori.service.backup.transferStep
import java.io.*
import java.net.Socket
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.*
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

internal class CommitGate {
    private val closed = AtomicBoolean()
    fun commit() = closed.compareAndSet(false, true)
    fun cancel() = closed.compareAndSet(false, true)
}

@Serializable
internal data class Preview(
    val source: String, val timestamp: Long, val bytes: Long, val counts: Map<String, Long>,
    val schema: Long = DatabaseConfig.currentSchemaVersion,
    val manifestHash: String = "",
)

internal class IncompatibleTransfer : IOException()

/** Strict sequential framing, bounded metadata. A disconnected channel cannot resume. */
internal class TransferPeer(
    private val socket: Socket,
    private val now: () -> Long = { System.nanoTime() / 1_000_000 },
    private val pulseMs: Long = 10_000,
    private val silenceMs: Int = 60_000,
    private val activity: () -> Unit = {},
) {
    private val input = DataInputStream(socket.getInputStream().buffered())
    private val output = DataOutputStream(socket.getOutputStream().buffered())
    private var allowed = false

    private fun write(value: String) {
        output.writeUTF(value)
        output.flush()
    }

    // Only this coroutine touches the socket. SQLCipher, hashing and staging run in the
    // child, which never owns a stream. No heartbeat can interleave with payload bytes.
    suspend fun <T> busy(exporting: Boolean = false, work: suspend () -> T): T = coroutineScope {
        val task = async(Dispatchers.IO) { work() }
        var pulses = 0
        while (withTimeoutOrNull(pulseMs) { task.join() } == null) {
            transferStep(TransferExportStage.KEEPALIVE, exporting) {
                check(++pulses <= MAX_PULSES)
                checkpoint()
            }
        }
        task.await()
    }

    fun checkpoint() {
        socket.soTimeout = silenceMs
        write("BUSY")
        require(input.readUTF() == "ALIVE")
        activity()
    }

    private fun awaitFrame(timeout: Int = silenceMs): String {
        socket.soTimeout = timeout
        repeat(MAX_PULSES + 1) {
            val frame = input.readUTF()
            if (frame != "BUSY") return frame
            write("ALIVE")
            activity()
        }
        throw java.net.SocketTimeoutException()
    }

    fun claim(ticket: Ticket): String {
        socket.soTimeout = (ticket.expires - now()).coerceIn(1, 10_000).toInt()
        val code = ticket.claim(input.readUTF(), now())
        write(code)
        return code
    }

    fun authorize(ticket: Ticket, code: String) {
        ticket.authorize(code, now())
        write("ALLOW")
        allowed = true
    }

    fun send(preview: Preview, file: File, key: String, progress: (Long) -> Unit) {
        check(allowed)
        allowed = false
        write(Json.encodeToString(preview))
        require(awaitFrame(300_000) == "RECEIVE")
        progress(0)
        write(key)
        file.inputStream().use { pipe(it, output, preview.bytes, progress) }
        require(awaitFrame() == "VERIFIED")
    }

    fun join(ticket: Ticket): String {
        socket.soTimeout = 10_000
        write(ticket.token)
        return input.readUTF().also { require(it.matches(Regex("[0-9]{4}"))) }
    }

    fun preview(approved: () -> Unit = {}): Preview {
        socket.soTimeout = 60_000
        require(input.readUTF() == "ALLOW")
        approved()
        val data = Json.decodeFromString<Preview>(awaitFrame())
        if (data.schema != DatabaseConfig.currentSchemaVersion) throw IncompatibleTransfer()
        require(data.bytes in 73..(32L shl 30) && data.timestamp > 0 && data.source.length in 1..100)
        require(data.counts.size <= 100 && data.counts.values.all { it >= 0 })
        return data
    }

    fun receive(preview: Preview, file: File, progress: (Long) -> Unit): String {
        socket.soTimeout = 60_000
        write("RECEIVE")
        val key = input.readUTF()
        require(key.matches(Regex("[a-f0-9]{64}")))
        file.outputStream().use { pipe(input, it, preview.bytes, progress) }
        return key
    }

    fun ack() = write("VERIFIED")

    private companion object { const val MAX_PULSES = 4320 }
}

/** The durable ready marker, not delivery of the receipt, is the point of no return. */
internal suspend fun finishStaged(
    stage: suspend (() -> Unit) -> Unit, acknowledge: () -> Unit, restart: () -> Unit,
) {
    val staged = AtomicBoolean()
    try {
        stage { staged.set(true) }
        check(staged.get())
        acknowledge()
    } catch (failure: Exception) {
        if (!staged.get()) throw failure
    } finally {
        if (staged.get()) restart()
    }
}
