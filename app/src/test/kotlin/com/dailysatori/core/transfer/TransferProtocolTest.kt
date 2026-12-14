package com.dailysatori.core.transfer

import java.net.InetAddress
import java.net.Socket
import java.io.*
import java.util.concurrent.*
import org.junit.Test
import kotlin.test.*
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking

class TransferProtocolTest {
    @Test fun cancellationBeforeFirstDispatchReleasesOnlyAfterCleanupAndAllowsImmediateRetry() =
        kotlinx.coroutines.test.runTest {
            val events = mutableListOf<String>()
            val scope = this
            val first = scope.transferTask(cleanup = { events.add("clean") }, finished = {
                assertEquals(Stage.HOME, it.stage)
                events.add("home")
                scope.transferTask(cleanup = { events.add("clean retry") }, finished = { result ->
                    events.add(result.stage.name)
                }) { TransferState(Stage.ERROR) }.start()
            }) { error("must not run") }
            first.start()
            first.cancel()
            assertTrue(events.isEmpty())
            testScheduler.advanceUntilIdle()
            assertEquals(listOf("clean", "home", "clean retry", "ERROR"), events)
        }

    @Test fun slowPreparationAndVerificationStayAliveButAnUnresponsivePeerExpires() {
        val host = InetAddress.getByName("127.0.0.1")
        val pool = Executors.newSingleThreadExecutor()
        val dir = java.nio.file.Files.createTempDirectory("heartbeat").toFile()
        try {
            java.net.ServerSocket(0, 1, host).use { server ->
                val ticket = Ticket.create("192.168.1.2", 3456, "ab".repeat(32), System.nanoTime()/1_000_000)
                val sending = pool.submit {
                    server.accept().use { socket ->
                        val peer = TransferPeer(socket, pulseMs = 20, silenceMs = 200)
                        val code = peer.claim(ticket)
                        peer.authorize(ticket, code)
                        runBlocking { peer.busy { delay(550) } }
                        val file = dir.resolve("source").apply { writeBytes(ByteArray(120)) }
                        peer.send(Preview("Test", 1, file.length(), emptyMap()), file, "aa".repeat(32)) {}
                    }
                }
                Socket(host, server.localPort).use { socket ->
                    val peer = TransferPeer(socket, pulseMs = 20, silenceMs = 200)
                    peer.join(ticket)
                    val offer = peer.preview()
                    peer.receive(offer, dir.resolve("dest")) {}
                    runBlocking { peer.busy { delay(550) } }
                    peer.ack()
                    sending.get(2, TimeUnit.SECONDS)
                }
                Socket(host, server.localPort).use {
                    server.accept().use { socket ->
                        val peer = TransferPeer(socket, pulseMs = 20, silenceMs = 200)
                        assertFailsWith<java.net.SocketTimeoutException> { runBlocking { peer.busy { delay(5_000) } } }
                    }
                }
            }
        } finally { pool.shutdownNow(); dir.deleteRecursively() }
    }

    @Test fun lostAcknowledgementCannotDiscardStagedRestoreAndFailedStageIsNeverAcknowledged() = runBlocking {
        val events = mutableListOf<String>()
        finishStaged({ staged -> events.add("stage"); staged() },
            { events.add("ack"); throw EOFException() }, { events.add("restart") })
        assertEquals(listOf("stage", "ack", "restart"), events)
        events.clear()
        assertFails { finishStaged({ error("stage failed") }, { events.add("ack") }, { events.add("restart") }) }
        assertTrue(events.isEmpty())
        finishStaged({ staged -> staged(); throw EOFException() }, {}, { events.add("restart") })
        assertEquals(listOf("restart"), events)
    }
    @Test fun consentGuardsSnapshotAndAckFollowsVerification() {
        val ticket = Ticket.create("192.168.1.2", 3456, "ab".repeat(32), System.nanoTime() / 1_000_000)
        val dir = java.nio.file.Files.createTempDirectory("peers").toFile()
        val pool = Executors.newSingleThreadExecutor()
        try {
            val source = dir.resolve("from")
            val target = dir.resolve("to")
            val approved = java.util.concurrent.atomic.AtomicBoolean()
            val checked = java.util.concurrent.atomic.AtomicBoolean()
            val code = CompletableFuture<String>()
            val allow = CountDownLatch(1)
            val host = InetAddress.getByName("127.0.0.1")
            val tls = TransferTls()
            tls.listen(host).use { server ->
                val session = pool.submit<Boolean> {
                    server.accept().use { peer ->
                        val wire = TransferPeer(peer)
                        val pin = wire.claim(ticket)
                        code.complete(pin)
                        check(allow.await(5, TimeUnit.SECONDS))
                        wire.authorize(ticket, pin)
                        check(approved.get())
                        source.writeText("authenticated".repeat(10))
                        wire.send(Preview("Test", 1, source.length(), mapOf("diary" to 2)), source, "ef".repeat(32)) {}
                        checked.get()
                    }
                }
                TransferTls.connect(Socket(host, server.localPort), tls.pin).use { peer ->
                    val wire = TransferPeer(peer)
                    val same = wire.join(ticket)
                    assertEquals(code.get(5, TimeUnit.SECONDS), same)
                    assertFalse(source.exists())
                    approved.set(true)
                    allow.countDown()
                    val preview = wire.preview()
                    assertEquals(2L, preview.counts["diary"])
                    assertEquals("ef".repeat(32), wire.receive(preview, target) {})
                    assertEquals("authenticated".repeat(10), target.readText())
                    assertFalse(session.isDone)
                    checked.set(true)
                    wire.ack()
                }
                assertTrue(session.get(5, TimeUnit.SECONDS))
            }
        } finally { pool.shutdownNow(); dir.deleteRecursively() }
    }

    @Test fun commitAndCancelAreMutuallyExclusive() {
        val cancelled = CommitGate()
        assertTrue(cancelled.cancel())
        assertFalse(cancelled.commit())
        val active = CommitGate()
        assertTrue(active.commit())
        assertFalse(active.cancel())
        assertFalse(active.commit())
    }
    private val now = 1_800_000_000_000L

    @Test fun qrIsNotAUrlAndOnlyPrivateIpv4IsAcceptedOnceBeforeExpiry() {
        val ticket = Ticket.create("192.168.20.9", 3456, "ab".repeat(32), now)
        val qr = ticket.encode()
        assertEquals(3456, Ticket.parse(qr).port)
        for (host in listOf("8.8.8.8", "127.0.0.1", "169.254.1.1", "10.0.0.256", "192.168.01.2",
            "172.32.1.1", "example.com", "10.0.0.1/path", "https://10.1.1.1")) {
            assertFails { Ticket.parse(qr.replace(ticket.host, host)) }
        }
        assertFails { Ticket.parse("https://$qr") }
        for (issuer in listOf(now + 5_000, now - 600_000, 1L)) {
            val other = Ticket.create(ticket.host, ticket.port, ticket.pin, issuer)
            assertEquals(other.token, Ticket.parse(other.encode()).token)
        }
        assertFails { ticket.claim(ticket.token, now + 180_000) }
        assertFails { Ticket.parse(qr + ":extra") }
        assertFails { ticket.claim("wrong", now) }
        val code = ticket.claim(ticket.token, now)
        assertEquals(4, code.length)
        assertFails { ticket.claim(ticket.token, now) }
        assertFails { ticket.authorize(code, now + 60_000) }
        val fresh = Ticket.create(ticket.host, ticket.port, ticket.pin, now + 180_000)
        val pin = fresh.claim(fresh.token, now + 359_999)
        fresh.authorize(pin, now + 400_000)
        assertFails { fresh.authorize(pin, now + 400_001) }
    }

    @Test fun tlsIsPinnedAndStreamIsExactAndCancellable() {
        val identity = TransferTls()
        val host = InetAddress.getByName("127.0.0.1")
        val pool = Executors.newSingleThreadExecutor()
        try {
            identity.listen(host).use { listener ->
                val bytes = ByteArray(2_000_001) { it.toByte() }
                val server = pool.submit<Boolean> {
                    listener.accept().use { socket -> runCatching { socket.getInputStream().read() } }
                    listener.accept().use { socket ->
                        val out = socket.getOutputStream()
                        pipe(ByteArrayInputStream(bytes), out, bytes.size.toLong()) {}
                        out.flush()
                        socket.getInputStream().read() == 7
                    }
                }
                fun connect(pin: String) = TransferTls.connect(Socket(host, listener.localPort), pin)
                assertFails { connect("00".repeat(32)).close() }
                connect(identity.pin).use { socket ->
                    val target = ByteArrayOutputStream()
                    pipe(socket.getInputStream(), target, bytes.size.toLong()) {}
                    assertContentEquals(bytes, target.toByteArray())
                    socket.getOutputStream().write(7)
                }
                assertTrue(server.get(10, TimeUnit.SECONDS))
                assertFails { pipe(ByteArrayInputStream(bytes), ByteArrayOutputStream(), bytes.size + 1L) {} }
                assertFailsWith<CancellationException> {
                    pipe(ByteArrayInputStream(bytes), ByteArrayOutputStream(), bytes.size.toLong()) { throw CancellationException() }
                }
            }
        } finally { pool.shutdownNow() }
    }
}
