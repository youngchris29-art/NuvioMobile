package com.nuvio.app.features.watchstate

import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ProxySelector
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketAddress
import java.net.URI
import java.nio.file.Files
import java.security.KeyStore
import java.security.cert.X509Certificate
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager

/**
 * A fake for the network edge Trakt's sign-in code really uses (`HttpURLConnection` on the JVM
 * actual of `httpRequestRaw` / `httpGetTextWithHeaders` / `httpPostJsonWithHeaders`), because those
 * three functions have no test seam: every request of this JVM goes through a loopback proxy that
 * terminates TLS with a throwaway certificate and answers from a table. Nothing leaves the machine:
 * a request with no entry gets a 404, and a request made while this fake is closed fails to connect.
 *
 * [hold] parks the answer to a path until [Hold.release], with [Hold.arrived] counting down when
 * the request reached the server, so a test orders "request in flight / switch / answer lands"
 * without sleeping.
 */
internal class FakeTraktHttps : AutoCloseable {
    /**
     * [caller]: the app frames of every thread blocked in an HTTPS call when the request arrived (the
     * JVM transport is blocking, so the sender is still inside it), so a stray request names its sender.
     */
    /** [bearer]: the request's made-up bearer token (O2 B1a: whose credential a request carried). */
    class Recorded(val method: String, val path: String, val body: String, val caller: String = "", val bearer: String? = null)
    class Reply(val status: Int, val body: String)
    class Hold(val reply: Reply) {
        val arrived = CountDownLatch(1)
        private val released = CountDownLatch(1)
        fun release() = released.countDown()
        fun awaitArrived(seconds: Long = 30): Boolean = arrived.await(seconds, TimeUnit.SECONDS)
        internal fun awaitReleased() = released.await(60, TimeUnit.SECONDS)
    }

    val requests = CopyOnWriteArrayList<Recorded>()
    private val replies = ConcurrentHashMap<String, Reply>()
    private val holds = ConcurrentHashMap<String, Hold>()

    private val server = ServerSocket(0, 50, InetAddress.getLoopbackAddress())
    private val previousSelector: ProxySelector? = ProxySelector.getDefault()
    private val previousFactory: SSLSocketFactory = HttpsURLConnection.getDefaultSSLSocketFactory()
    @Volatile private var closed = false

    init {
        val trustAll = object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) = Unit
            override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) = Unit
            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        }
        val clientContext = SSLContext.getInstance("TLS").apply { init(null, arrayOf<TrustManager>(trustAll), null) }
        HttpsURLConnection.setDefaultSSLSocketFactory(clientContext.socketFactory)
        val proxy = Proxy(Proxy.Type.HTTP, InetSocketAddress(InetAddress.getLoopbackAddress(), server.localPort))
        ProxySelector.setDefault(object : ProxySelector() {
            override fun select(uri: URI?): List<Proxy> = listOf(proxy)
            override fun connectFailed(uri: URI?, sa: SocketAddress?, ioe: java.io.IOException?) = Unit
        })
        val serverContext = serverContext()
        Thread({
            while (!closed) {
                val socket = try { server.accept() } catch (_: Exception) { break }
                Thread({ serve(socket, serverContext) }, "fake-trakt-conn").apply { isDaemon = true }.start()
            }
        }, "fake-trakt-accept").apply { isDaemon = true }.start()
    }

    fun reply(path: String, status: Int, body: String) {
        replies[path] = Reply(status, body)
    }

    fun hold(path: String, status: Int, body: String): Hold = Hold(Reply(status, body)).also { holds[path] = it }

    fun requestsTo(path: String): List<Recorded> = requests.filter { it.path == path }

    private fun senders(): String = Thread.getAllStackTraces().entries
        .filter { (thread, frames) ->
            !thread.name.startsWith("fake-trakt") &&
                frames.any { it.className.startsWith("javax.net.ssl") || it.className.contains("HttpURLConnection") || it.className.contains("HttpsURLConnection") }
        }
        .joinToString(" | ") { (thread, frames) ->
            thread.name + ": " + frames.filter { it.className.startsWith("com.nuvio") }.take(14)
                .joinToString(" < ") { "${it.className.substringAfterLast('.')}.${it.methodName}:${it.lineNumber}" }
        }

    private fun serve(raw: Socket, context: SSLContext) {
        try {
            raw.use {
                val connect = readHead(it.getInputStream())
                if (!connect.startsWith("CONNECT ")) return
                it.getOutputStream().apply { write("HTTP/1.1 200 Connection established\r\n\r\n".toByteArray()); flush() }
                val tls = context.socketFactory.createSocket(it, null, it.port, true) as SSLSocket
                tls.useClientMode = false
                tls.startHandshake()
                val input = tls.inputStream
                val head = readHead(input)
                val lines = head.split("\r\n")
                val (method, target) = lines.first().split(" ").let { parts -> parts[0] to parts[1] }
                val length = lines.firstNotNullOfOrNull { line ->
                    line.takeIf { l -> l.startsWith("content-length:", ignoreCase = true) }?.substringAfter(':')?.trim()?.toIntOrNull()
                } ?: 0
                val body = if (length > 0) String(input.readNBytes(length), Charsets.UTF_8) else ""
                val path = target.substringBefore('?')
                val bearer = lines.firstNotNullOfOrNull { line ->
                    line.takeIf { l -> l.startsWith("authorization:", ignoreCase = true) }?.substringAfter(':')?.trim()?.removePrefix("Bearer ")
                }
                // Only Trakt's: another feature's request from an earlier test's job is not this test's send.
                if (connect.removePrefix("CONNECT ").substringBefore(':').endsWith("trakt.tv")) requests += Recorded(method, path, body, senders(), bearer)
                val hold = holds[path]
                val reply = if (hold != null) {
                    hold.arrived.countDown()
                    hold.awaitReleased()
                    hold.reply
                } else {
                    replies[path] ?: Reply(404, "{}")
                }
                val payload = reply.body.toByteArray(Charsets.UTF_8)
                tls.outputStream.apply {
                    write(
                        ("HTTP/1.1 ${reply.status} X\r\nContent-Type: application/json\r\nContent-Length: ${payload.size}\r\nConnection: close\r\n\r\n")
                            .toByteArray(),
                    )
                    write(payload)
                    flush()
                }
            }
        } catch (_: Exception) {
            // A client that gave up (cancelled request) closes the socket under us.
        }
    }

    private fun readHead(input: InputStream): String {
        val out = ByteArrayOutputStream()
        val end = byteArrayOf('\r'.code.toByte(), '\n'.code.toByte(), '\r'.code.toByte(), '\n'.code.toByte())
        while (true) {
            val b = input.read()
            if (b < 0) break
            out.write(b)
            val bytes = out.toByteArray()
            if (bytes.size >= 4 && bytes.copyOfRange(bytes.size - 4, bytes.size).contentEquals(end)) break
        }
        return out.toString(Charsets.UTF_8).trimEnd('\r', '\n')
    }

    fun releaseAll() = holds.values.forEach { it.release() }

    override fun close() {
        closed = true
        // Release anything still parked so no connection thread outlives the test.
        releaseAll()
        runCatching { server.close() }
        ProxySelector.setDefault(previousSelector)
        HttpsURLConnection.setDefaultSSLSocketFactory(previousFactory)
    }

    private companion object {
        /** A throwaway self-signed certificate for api.trakt.tv, minted once per JVM with the JDK's own keytool. */
        fun serverContext(): SSLContext {
            val dir = Files.createTempDirectory("fake-trakt-tls")
            val keystoreFile = dir.resolve("keystore.p12")
            val keytool = java.io.File(System.getProperty("java.home"), "bin/keytool").absolutePath
            val process = ProcessBuilder(
                keytool, "-genkeypair", "-alias", "fake", "-keyalg", "RSA", "-keysize", "2048",
                "-dname", "CN=api.trakt.tv", "-ext", "san=dns:api.trakt.tv", "-validity", "2",
                "-storetype", "PKCS12", "-keystore", keystoreFile.toString(), "-storepass", "changeit",
            ).redirectErrorStream(true).start()
            val output = process.inputStream.readBytes().toString(Charsets.UTF_8)
            check(process.waitFor() == 0) { "keytool failed: $output" }
            val store = KeyStore.getInstance("PKCS12").apply {
                Files.newInputStream(keystoreFile).use { load(it, "changeit".toCharArray()) }
            }
            keystoreFile.toFile().delete()
            dir.toFile().delete()
            val keys = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply { init(store, "changeit".toCharArray()) }
            return SSLContext.getInstance("TLS").apply { init(keys.keyManagers, null, null) }
        }
    }
}
