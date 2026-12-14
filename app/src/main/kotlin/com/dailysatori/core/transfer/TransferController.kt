package com.dailysatori.core.transfer

import android.content.Context
import android.content.Intent
import android.net.*
import android.os.Build
import android.os.SystemClock.elapsedRealtime
import com.dailysatori.core.recording.*
import com.dailysatori.service.backup.*
import com.dailysatori.service.i18n.I18nService
import java.io.Closeable
import java.io.File
import java.net.*
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

internal enum class Stage { HOME, CONNECT, QR, APPROVE, WAIT, PREPARING, PREPARE, PREVIEW, TRANSFER, VERIFY, COMMIT, SENT, ERROR, PENDING }
internal data class TransferState(
    val stage: Stage = Stage.HOME, val qr: String = "", val expires: Long = 0,
    val code: String = "", val preview: Preview? = null, val local: LocalImpact? = null,
    val sent: Long = 0, val speed: Long = 0, val fraction: Float = 0f, val error: String = "",
    val undo: Boolean = false,
)

private data class Wifi(val network: Network, val address: Inet4Address, val prefix: Int) {
    fun checkPeer(other: InetAddress) {
        require(other is Inet4Address && other.isSiteLocalAddress && other != address)
        val bits = address.address.zip(other.address)
        require((0 until prefix).all { bit ->
            val (a, b) = bits[bit / 8]
            ((a.toInt() xor b.toInt()) and (128 shr (bit % 8))) == 0
        })
    }
}

/** Completion runs even when cancel wins before the first IO dispatch. */
internal fun CoroutineScope.transferTask(cleanup: () -> Unit, finished: (TransferState) -> Unit,
    work: suspend CoroutineScope.() -> TransferState): Job {
    var terminal = TransferState()
    val task = launch(start = CoroutineStart.LAZY) { terminal = work() }
    task.invokeOnCompletion {
        launch {
            try { cleanup() }
            finally { finished(if (task.isCancelled) TransferState() else terminal) }
        }
    }
    return task
}

@Suppress("DEPRECATION")
private fun Context.wifi(): Wifi {
    val manager = getSystemService(ConnectivityManager::class.java)
    for (network in manager.allNetworks) {
        val caps = manager.getNetworkCapabilities(network) ?: continue
        if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
            !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)) continue
        val link = manager.getLinkProperties(network)?.linkAddresses?.firstOrNull {
            it.address is Inet4Address && it.address.isSiteLocalAddress
        } ?: continue
        return Wifi(network, link.address as Inet4Address, link.prefixLength)
    }
    throw NoRouteToHostException()
}

internal class TransferController(
    private val context: Context,
    val store: DeviceTransferStore,
    private val recording: DiaryRecordingStore,
    private val i18n: I18nService,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val current = MutableStateFlow(TransferState())
    val state = current.asStateFlow()
    @Volatile private var session: Session? = null

    @Synchronized fun start(qr: String? = null, undo: Boolean = false) {
        if (session != null) return
        val next = Session()
        next.job = scope.transferTask(cleanup = {
            next.close()
            runCatching { store.clear() }
            runCatching { context.stopService(Intent(context, TransferService::class.java)) }
        }, finished = { terminal ->
            synchronized(this) {
                if (session === next) {
                    session = null
                    current.value = terminal
                }
            }
        }) {
            try {
                next.run(qr, undo)
                TransferState(if (qr == null && !undo) Stage.SENT else Stage.PENDING)
            } catch (_: CancellationException) {
                TransferState()
            } catch (failure: Exception) {
                if (!isActive) TransferState() else TransferState(Stage.ERROR, error = when (failure) {
                    is NoRouteToHostException -> "wifi"
                    is TransferConflictException -> "conflict"
                    is TransferSpaceException -> "space"
                    is IncompatibleTransfer -> "version"
                    is SocketTimeoutException -> "timeout"
                    else -> next.reason
                })
            }
        }
        session = next
        current.value = TransferState(Stage.CONNECT)
        next.job.start()
    }

    fun approve() {
        val state = current.value
        if (state.stage == Stage.APPROVE || (state.stage == Stage.PREVIEW && state.local != null))
            session?.decision?.trySend(Unit)
    }
    @Synchronized fun cancel() {
        val active = session
        if (active == null) current.value = TransferState()
        else if (active.gate.cancel()) {
            active.job.cancel()
            scope.launch { active.close() }
        }
    }

    private inner class Session : Closeable {
        lateinit var job: Job
        val gate = CommitGate()
        val decision = Channel<Unit>(capacity = 1)
        @Volatile var reason = "connection"
        @Volatile private var listener: ServerSocket? = null
        @Volatile private var socket: Socket? = null
        @Volatile private var deadline = Long.MAX_VALUE

        override fun close() {
            runCatching { listener?.close() }
            runCatching { socket?.close() }
        }

        private fun checkRecording() {
            val state = recording.state.value
            if (state !is DiaryRecordingState.Idle && state !is DiaryRecordingState.Failed) throw TransferConflictException()
        }

        suspend fun run(qr: String?, undo: Boolean) = coroutineScope {
            checkRecording()
            context.startForegroundService(Intent(context, TransferService::class.java)
                .putExtra("title", i18n.t("transfer.running")))
            store.begin()
            if (undo) {
                reason = "invalid"
                current.value = TransferState(Stage.VERIFY)
                val local = store.impact(store.safetyBytes)
                val ready = store.prepare(null, progress = ::progress)
                val preview = Preview(Build.MODEL, store.safetyDate, store.safetyBytes, store.preparedCounts(ready))
                current.value = TransferState(Stage.PREVIEW, preview = preview, local = local, undo = true)
                awaitApproval(300_000)
                commit(ready, local, null)
                return@coroutineScope
            }
            val wifi = context.wifi()
            val guard = launch(Dispatchers.IO) {
                while (isActive) {
                    delay(750)
                    val changed = runCatching { context.wifi() }.getOrNull() != wifi
                    if (changed || elapsedRealtime() >= deadline) {
                        reason = if (changed) "wifi" else "timeout"
                        close()
                        decision.close(SocketTimeoutException())
                        break
                    }
                }
            }
            try {
                if (qr == null) send(wifi) else receive(wifi, qr)
            } finally { guard.cancel() }
        }

        private suspend fun send(wifi: Wifi) {
            val tls = TransferTls()
            val server = tls.listen(wifi.address)
            listener = server
            server.soTimeout = 1000
            while (true) {
                job.ensureActive()
                deadline = elapsedRealtime() + 300_000
                val ticket = Ticket.create(wifi.address.hostAddress!!, server.localPort, tls.pin, elapsedRealtime())
                current.value = TransferState(Stage.QR, ticket.encode(), ticket.expires)
                val pair = accept(server, wifi, ticket) ?: continue
                server.close()
                val (peer, code) = pair
                current.value = TransferState(Stage.APPROVE, code = code)
                awaitApproval(60_000)
                peer.authorize(ticket, code)
                sendApproved(peer)
                return
            }
        }

        private fun accept(server: ServerSocket, wifi: Wifi, ticket: Ticket): Pair<TransferPeer, String>? {
            while (elapsedRealtime() < ticket.expires) {
                job.ensureActive()
                val candidate = try { server.accept() } catch (_: SocketTimeoutException) { continue }
                socket = candidate
                try {
                    wifi.checkPeer(candidate.inetAddress)
                    candidate.soTimeout = (ticket.expires - elapsedRealtime()).coerceIn(1, 10_000).toInt()
                    val peer = TransferPeer(candidate, ::elapsedRealtime, activity = ::alive)
                    return peer to peer.claim(ticket)
                } catch (_: Exception) { candidate.close() }
            }
            return null
        }

        private suspend fun sendApproved(peer: TransferPeer) {
            checkRecording()
            reason = "snapshot"
            current.value = TransferState(Stage.PREPARE)
            val key = secret()
            val time = System.currentTimeMillis()
            val snapshot = peer.busy { store.export(key, ::progress) }
            val preview = Preview(Build.MODEL.take(100), time, store.payload.length(), snapshot.counts,
                manifestHash = snapshot.manifestHash)
            current.value = TransferState(Stage.PREVIEW, preview = preview)
            reason = "connection"
            deadline = elapsedRealtime() + 300_000
            peer.send(preview, store.payload, key, meter(preview))
        }

        private suspend fun receive(wifi: Wifi, qr: String) {
            reason = "bad_qr"
            val ticket = Ticket.parse(qr)
            val address = privateAddress(ticket.host)
            wifi.checkPeer(address)
            reason = "connection"
            deadline = elapsedRealtime() + 10_000
            val raw = wifi.network.socketFactory.createSocket()
            socket = raw
            raw.connect(InetSocketAddress(address, ticket.port), 10_000)
            val ssl = TransferTls.connect(raw, ticket.pin)
            socket = ssl
            val peer = TransferPeer(ssl, activity = ::alive)
            val code = peer.join(ticket)
            deadline = elapsedRealtime() + 300_000
            current.value = TransferState(Stage.WAIT, code = code)
            val preview = peer.preview {
                deadline = elapsedRealtime() + 300_000
                current.value = TransferState(Stage.PREPARING)
            }
            val unpacked = preview.counts.getValue("unpacked")
            require(unpacked in 1..(32L shl 30))
            val snapshot = TransferSnapshot(preview.counts, preview.manifestHash)
            val local = peer.busy { store.impact(maxOf(preview.bytes, unpacked)) }
            current.value = TransferState(Stage.PREVIEW, code = code, preview = preview, local = local)
            awaitApproval(300_000)
            if (local.available < local.required) throw TransferSpaceException()
            checkRecording()
            val key = peer.receive(preview, store.payload, meter(preview))
            reason = "invalid"
            current.value = TransferState(Stage.VERIFY)
            val ready = peer.busy { store.prepare(key, snapshot, ::progress) }
            peer.checkpoint() // Disconnects before the install boundary must still abort.
            commit(ready, local, peer)
        }

        private fun alive() { deadline = elapsedRealtime() + 300_000 }

        private suspend fun awaitApproval(timeout: Long) {
            deadline = elapsedRealtime() + timeout
            if (withTimeoutOrNull(timeout) { decision.receive() } == null) throw SocketTimeoutException()
            deadline = elapsedRealtime() + 300_000
        }

        private suspend fun commit(ready: File, confirmed: LocalImpact, peer: TransferPeer?) {
            checkRecording()
            job.ensureActive()
            if (!gate.commit()) throw CancellationException()
            alive()
            current.value = TransferState(Stage.COMMIT)
            finishStaged(stage = { published ->
                suspend fun stage() = withContext(NonCancellable) {
                    store.stage(ready, confirmed)
                    published()
                }
                if (peer == null) stage() else peer.busy { stage() }
            }, acknowledge = { peer?.ack() }, restart = {
                // If Android refuses immediate relaunch, keep the pending intent and ask for a restart.
                runCatching { store.restart() }
            })
        }

        private fun progress(fraction: Double) {
            job.ensureActive()
            deadline = elapsedRealtime() + 300_000
            current.value = current.value.copy(fraction = fraction.toFloat())
        }

        private fun meter(preview: Preview): (Long) -> Unit {
            var started = 0L
            var published = 0L
            return { bytes ->
                job.ensureActive()
                val now = elapsedRealtime()
                if (started == 0L) started = now
                deadline = now + if (bytes == preview.bytes) 300_000 else 60_000
                if (now - published > 200 || bytes == preview.bytes) {
                    published = now
                    current.value = TransferState(Stage.TRANSFER, preview = preview, sent = bytes,
                        speed = bytes * 1000 / (now - started).coerceAtLeast(1), fraction = bytes.toFloat() / preview.bytes)
                }
            }
        }
    }
}
