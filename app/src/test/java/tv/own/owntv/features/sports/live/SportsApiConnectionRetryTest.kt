package tv.own.owntv.features.sports.live

import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread

/**
 * onn, 14 Dec 2026: the Sports API closes idle keep-alive connections after 5 s and the app polls every 30 s. The
 * shared client disables OkHttp's connection-failure retry, so every other refresh failed at once on the dead pooled
 * connection, marked the slate stale and showed healthy leagues as "temporarily unavailable".
 *
 * A real loopback server that closes each connection right after answering (like an expired keep-alive) shows:
 * - the Sports client recovers on a fresh connection;
 * - each refresh reaches the server exactly once (no duplicate request, no extra polling);
 * - every socket is closed afterwards (no leak);
 * - negative control: the same scenario without the retry fails, so the test really reproduces the defect.
 */
class SportsApiConnectionRetryTest {

    private val server = ServerSocket(0, 50, InetAddress.getLoopbackAddress())
    private val requests = CopyOnWriteArrayList<String>()
    private val sockets = CopyOnWriteArrayList<Socket>()
    private val acceptor = thread(isDaemon = true, name = "sports-retry-test-server") {
        while (!server.isClosed) {
            val s = try { server.accept() } catch (_: IOException) { break }
            sockets += s
            thread(isDaemon = true) { serveOnceThenClose(s) }
        }
    }
    private val base = "http://127.0.0.1:${server.localPort}"

    private fun serveOnceThenClose(s: Socket) {
        s.use { sock ->
            val input = sock.getInputStream().bufferedReader(Charsets.ISO_8859_1)
            val requestLine = input.readLine() ?: return
            while (true) { val l = input.readLine() ?: return; if (l.isEmpty()) break }
            requests += requestLine
            val body = """{"cursor":"c1","events":[],"leagues":[{"id":"nba","name":"NBA","sport":"basketball"}]}"""
            val bytes = body.toByteArray(Charsets.UTF_8)
            // Advertises keep-alive (no "Connection: close"), then closes: exactly an expired idle connection.
            sock.getOutputStream().write(
                ("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: ${bytes.size}\r\n" +
                    "Connection: keep-alive\r\n\r\n").toByteArray(Charsets.ISO_8859_1) + bytes,
            )
            sock.getOutputStream().flush()
        }
    }

    /** Like the app's shared client: OkHttp's own connection-failure retry is off. */
    private fun sharedLikeApp() = OkHttpClient.Builder().retryOnConnectionFailure(false).build()

    @After fun tearDown() {
        server.close()
        acceptor.join(2_000)
    }

    @Test fun repeatedRefreshesOverExpiredKeepAliveConnectionsAllSucceedOncePerRefresh() = runBlocking {
        val shared = sharedLikeApp()
        val client = SportsApiClient(shared, baseUrl = base, brand = "goat")
        repeat(5) { i ->
            val r = client.home()
            assertTrue("refresh ${i + 1} must succeed, was $r", r is SportsApiResult.Success)
            Thread.sleep(150) // let the server's close reach the pooled connection
        }
        // Exactly one request per refresh reached the server: the retry only replays a request that never arrived.
        assertEquals(5, requests.size)
        assertTrue(requests.all { it.startsWith("GET /sports/home") })
        // No leaked server sockets; the client pool holds nothing usable after the server closed everything.
        Thread.sleep(150)
        assertTrue(sockets.all { it.isClosed })
        shared.connectionPool.evictAll()
        assertEquals(0, shared.connectionPool.connectionCount())
    }

    @Test fun negativeControl_withoutTheRetryTheSecondRefreshFailsOnTheDeadConnection() {
        val http = sharedLikeApp()
        fun get() = http.newCall(Request.Builder().url("$base/sports/home?brand=goat").build()).execute().use { it.code }
        assertEquals(200, get())
        Thread.sleep(150)
        try {
            get()
            fail("expected the dead pooled connection to fail the call without a retry")
        } catch (_: IOException) {
            // the defect seen on the onn
        }
        assertEquals(1, requests.size)
    }

    @Test fun theSportsClientEnablesTheRetryAndKeepsItsTimeoutBound() {
        val src = java.io.File("src/main/java/tv/own/owntv/features/sports/live/SportsApiClient.kt").readText()
        assertTrue(src.contains(".retryOnConnectionFailure(true)"))
        assertTrue(src.contains(".callTimeout(15, TimeUnit.SECONDS)"))
    }
}
