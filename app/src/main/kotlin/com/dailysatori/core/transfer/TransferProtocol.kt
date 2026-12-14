package com.dailysatori.core.transfer

import java.io.*
import java.math.BigInteger
import java.net.*
import java.security.*
import java.security.cert.CertificateException
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.util.Date
import javax.net.ssl.*
import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder

private val random = SecureRandom()

internal fun ByteArray.hex() = joinToString("") { "%02x".format(it) }
internal fun secret() = ByteArray(32).also(random::nextBytes).hex()

internal fun privateAddress(value: String): Inet4Address {
    val parts = value.split('.')
    require(parts.size == 4)
    val bytes = parts.map {
        val n = it.toInt()
        require(n in 0..255 && n.toString() == it)
        n.toByte()
    }.toByteArray()
    return (InetAddress.getByAddress(bytes) as Inet4Address).also { require(it.isSiteLocalAddress) }
}

/** One claimed ticket owns exactly one TLS channel, including its confirmation and payload. */
internal class Ticket private constructor(
    val host: String, val port: Int, val pin: String, val expires: Long, val token: String,
) {
    private var claimed: String? = null
    private var deadline = 0L
    private var authorized = false

    fun encode() = "DS2:$host:$port:$pin:$expires:$token"

    @Synchronized fun claim(value: String, now: Long): String {
        require(now < expires && claimed == null && MessageDigest.isEqual(token.toByteArray(), value.toByteArray()))
        deadline = now + 60_000
        return random.nextInt(10_000).toString().padStart(4, '0').also { claimed = it }
    }

    @Synchronized fun authorize(code: String, now: Long) {
        require(!authorized && code == claimed && now < deadline)
        authorized = true
    }

    companion object {
        fun create(host: String, port: Int, pin: String, now: Long) =
            parse("DS2:$host:$port:$pin:${now + 180_000}:${secret()}")

        // Expiry belongs to the issuer's monotonic clock. A scanner cannot compare it with its own.
        fun parse(qr: String): Ticket {
            require(qr.length <= 200)
            val fields = qr.split(':')
            require(fields.size == 6 && fields[0] == "DS2")
            privateAddress(fields[1])
            val port = fields[2].toInt()
            val expiry = fields[4].toLong()
            require(port in 1024..65535 && expiry > 0)
            require(listOf(fields[3], fields[5]).all { it.matches(Regex("[0-9a-f]{64}")) })
            return Ticket(fields[1], port, fields[3], expiry, fields[5]).also { require(it.encode() == qr) }
        }
    }
}

/** CIO's cleartext listener is not reused. Android JSSE gives one pinned, non-HTTP
 * socket (no proxies, redirects, URL handlers or shared Web session credentials). */
internal class TransferTls {
    private val pair = KeyPairGenerator.getInstance("EC").apply { initialize(256) }.generateKeyPair()
    private val name = X500Name("CN=DailyTransfer")
    private val cert = run {
        val now = System.currentTimeMillis()
        val holder = JcaX509v3CertificateBuilder(name, BigInteger(128, random), Date(now - 60_000),
            Date(now + 86_400_000L), name, pair.public)
            .build(JcaContentSignerBuilder("SHA256withECDSA").build(pair.private))
        CertificateFactory.getInstance("X.509").generateCertificate(holder.encoded.inputStream()) as X509Certificate
    }
    val pin = digest(cert)

    fun listen(address: InetAddress): SSLServerSocket {
        val password = secret().toCharArray()
        val store = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
            load(null, null)
            setKeyEntry("transfer", pair.private, password, arrayOf(cert))
        }
        val keys = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply { init(store, password) }
        password.fill('\u0000')
        val ssl = SSLContext.getInstance("TLS").apply { init(keys.keyManagers, null, random) }
        return (ssl.serverSocketFactory.createServerSocket(0, 1, address) as SSLServerSocket).apply {
            enabledProtocols = supportedProtocols.filter { it in versions }.toTypedArray()
        }
    }

    companion object {
        private val versions = setOf("TLSv1.2", "TLSv1.3")
        private fun digest(cert: X509Certificate) = MessageDigest.getInstance("SHA-256").digest(cert.encoded).hex()

        fun connect(socket: Socket, pin: String): SSLSocket {
            val trust = object : X509TrustManager {
                override fun getAcceptedIssuers() = emptyArray<X509Certificate>()
                override fun checkClientTrusted(chain: Array<out X509Certificate>, authType: String) =
                    throw CertificateException()
                override fun checkServerTrusted(chain: Array<out X509Certificate>, authType: String) {
                    if (chain.size != 1 || digest(chain[0]) != pin) throw CertificateException()
                }
            }
            val ssl = SSLContext.getInstance("TLS").apply { init(null, arrayOf(trust), random) }
            val secure = ssl.socketFactory.createSocket(socket, socket.inetAddress.hostAddress, socket.port, true) as SSLSocket
            try {
                secure.enabledProtocols = secure.supportedProtocols.filter { it in versions }.toTypedArray()
                secure.soTimeout = 10_000
                secure.startHandshake()
                return secure
            } catch (failure: Exception) {
                secure.close()
                throw failure
            }
        }
    }
}

internal fun pipe(input: InputStream, output: OutputStream, size: Long, progress: (Long) -> Unit) {
    require(size in 1..(32L shl 30))
    val buffer = ByteArray(128 * 1024)
    var done = 0L
    while (done < size) {
        val count = input.read(buffer, 0, minOf(buffer.size.toLong(), size - done).toInt())
        if (count <= 0) throw EOFException()
        output.write(buffer, 0, count)
        done += count
        progress(done)
    }
    output.flush()
}
