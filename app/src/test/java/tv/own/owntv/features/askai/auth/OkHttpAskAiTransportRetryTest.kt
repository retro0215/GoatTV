package tv.own.owntv.features.askai.auth

import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import java.io.BufferedReader
import java.io.IOException
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/**
 * The challenge -> key -> /v1/session gap (Reseller Intelligence Phase 0b, 26 Dec 2026): the first connection answers
 * one call and stays open, then is dropped when the next call arrives on it (a server, proxy or router that closed it
 * while idle). The shared client has retryOnConnectionFailure off; Ask AI must still get its answer.
 */
class OkHttpAskAiTransportRetryTest {
    private lateinit var server: ServerSocket
    private val connections = AtomicInteger()

    @Before
    fun start() {
        server = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
        thread(isDaemon = true) {
            while (!server.isClosed) {
                val socket = runCatching { server.accept() }.getOrNull() ?: break
                val n = connections.incrementAndGet()
                thread(isDaemon = true) { serve(socket, dropSecondRequest = n == 1) }
            }
        }
    }

    @After
    fun stop() = server.close()

    private fun serve(socket: Socket, dropSecondRequest: Boolean) = socket.use { s ->
        val input = BufferedReader(InputStreamReader(s.getInputStream(), Charsets.ISO_8859_1))
        val out = s.getOutputStream()
        var served = 0
        while (true) {
            val length = readRequest(input) ?: return
            if (length > 0) input.skip(length.toLong())
            if (dropSecondRequest && served == 1) return // closes without answering
            val body = "{\"ok\":$served}"
            out.write("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: ${body.length}\r\n\r\n$body".toByteArray())
            out.flush()
            served++
        }
    }

    /** Reads one request head; returns its Content-Length, or null at end of stream. */
    private fun readRequest(input: BufferedReader): Int? {
        var length = 0
        var first = true
        while (true) {
            val line = input.readLine() ?: return null
            if (line.isEmpty()) return if (first) null else length
            first = false
            if (line.startsWith("Content-Length:", ignoreCase = true)) length = line.substringAfter(':').trim().toInt()
        }
    }

    private fun sharedLikeClient() = OkHttpClient.Builder().retryOnConnectionFailure(false).build()

    private fun url() = "http://127.0.0.1:${server.localPort}"

    @Test
    fun `session call succeeds when the pooled connection was dropped`() = runBlocking {
        val transport = OkHttpAskAiTransport(url(), sharedLikeClient())
        assertEquals(200, transport.send("POST", "/v1/session/challenge", "{}".toByteArray(), emptyMap()).status)
        val session = transport.send("POST", "/v1/session", "{\"a\":1}".toByteArray(), mapOf("x-askai-proof" to "p"))
        assertEquals(200, session.status)
        assertEquals("a new connection carried the retried call", 2, connections.get())
    }

    @Test
    fun `without retry the same exchange fails as before the fix (control)`() = runBlocking {
        val client = sharedLikeClient()
        val call = { path: String ->
            client.newCall(okhttp3.Request.Builder().url(url() + path).post(ByteArray(2).let { okhttp3.RequestBody.create(null, it) }).build()).execute().use { it.code }
        }
        assertEquals(200, call("/v1/session/challenge"))
        try {
            call("/v1/session")
            fail("expected the dropped connection to fail without retry")
        } catch (expected: IOException) {
            // "unexpected end of stream", as seen on the emulators
        }
    }
}
