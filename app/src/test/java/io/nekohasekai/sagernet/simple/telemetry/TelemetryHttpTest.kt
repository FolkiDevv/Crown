package io.nekohasekai.sagernet.simple.telemetry

import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/**
 * The sender's HTTP against a plain local HTTP/1.1 server (no mockwebserver in the test dependencies): one POST per
 * packet, and an attempt never depends on a connection the previous attempt left behind.
 */
class TelemetryHttpTest {

    /** What the server does with a request on a connection. */
    private enum class Mode {
        /** Answers 200 and keeps the connection. */
        KEEP_ALIVE,

        /** Answers 200 and closes the connection, as a server whose keep-alive ran out between two attempts. */
        ANSWER_THEN_CLOSE,

        /** Reads the whole request and closes without an answer (a reset after the body). */
        CLOSE_WITHOUT_ANSWER,
    }

    private class Server(private val mode: Mode) : AutoCloseable {
        val connections = AtomicInteger()
        val requests = AtomicInteger()
        private val socket = ServerSocket(0, 50, InetAddress.getLoopbackAddress())
        val url = "http://127.0.0.1:${socket.localPort}/v1/events"

        init {
            thread(isDaemon = true) {
                while (!socket.isClosed) {
                    val client = try {
                        socket.accept()
                    } catch (e: IOException) {
                        break
                    }
                    connections.incrementAndGet()
                    thread(isDaemon = true) { serve(client) }
                }
            }
        }

        private fun serve(client: Socket) = client.use {
            val input = it.getInputStream()
            val output = it.getOutputStream()
            while (true) {
                val length = readHead(input) ?: return
                input.readNBytes(length)
                requests.incrementAndGet()
                if (mode == Mode.CLOSE_WITHOUT_ANSWER) return
                output.write("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: 2\r\n\r\n{}".toByteArray())
                output.flush()
                if (mode == Mode.ANSWER_THEN_CLOSE) return
            }
        }

        /** The request's Content-Length after its head; null at the end of the stream. */
        private fun readHead(input: InputStream): Int? {
            val head = ByteArrayOutputStream()
            while (!head.toString(Charsets.ISO_8859_1).endsWith("\r\n\r\n")) {
                val b = try {
                    input.read()
                } catch (e: IOException) {
                    -1
                }
                if (b < 0) return null
                head.write(b)
            }
            return head.toString(Charsets.ISO_8859_1).lines()
                .firstOrNull { it.startsWith("content-length:", ignoreCase = true) }
                ?.substringAfter(':')?.trim()?.toInt() ?: 0
        }

        override fun close() = socket.close()
    }

    private val base = OkHttpClient.Builder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(5, TimeUnit.SECONDS)
        .callTimeout(5, TimeUnit.SECONDS)
        .build()

    private val servers = mutableListOf<Server>()

    private fun server(mode: Mode) = Server(mode).also { servers += it }

    @After
    fun stop() = servers.forEach { it.close() }

    private fun send(http: OkHttpClient, url: String) =
        TelemetryHttp.execute(http, url, "{}".toByteArray(), gzipped = false, maxBody = 1024)

    @Test
    fun anAttemptAfterTheServerClosedTheLastAttemptsConnectionStillGoesThrough() {
        val server = server(Mode.ANSWER_THEN_CLOSE)
        for (attempt in 1..3) {
            TelemetryHttp.forAttempt(TelemetryPath.DEFAULT, base).use { route ->
                assertEquals(200, send(route.http, server.url).code)
            }
        }
        assertEquals(3, server.requests.get())
        assertEquals(3, server.connections.get())
    }

    @Test
    fun aClientSharedAcrossAttemptsFailsOnTheClosedConnectionThatIsWhyEachAttemptHasItsOwnPool() {
        // The failure the per-attempt pool prevents: a one-shot body is not re-sent on a fresh connection.
        val server = server(Mode.ANSWER_THEN_CLOSE)
        assertEquals(200, send(base, server.url).code)
        try {
            send(base, server.url)
            fail("a one-shot body went out again on a fresh connection")
        } catch (e: IOException) {
            // expected: the pooled connection was closed by the server
        }
        assertEquals(1, server.connections.get())
    }

    @Test
    fun requestsOfOneAttemptShareTheConnection() {
        val server = server(Mode.KEEP_ALIVE)
        TelemetryHttp.forAttempt(TelemetryPath.DEFAULT, base).use { route ->
            repeat(3) { assertEquals(200, send(route.http, server.url).code) }
        }
        assertEquals(3, server.requests.get())
        assertEquals(1, server.connections.get())
    }

    @Test
    fun aPacketIsPostedOnceWhenTheConnectionDropsAfterItsBody() {
        val server = server(Mode.CLOSE_WITHOUT_ANSWER)
        TelemetryHttp.forAttempt(TelemetryPath.DEFAULT, base).use { route ->
            try {
                send(route.http, server.url)
                fail("no answer must be an IOException")
            } catch (e: IOException) {
                // expected: no answer (TelemetryProtocol.eventsReaction(null))
            }
        }
        assertEquals(1, server.requests.get())
    }

    /** As TelemetryHttp.post does it on the attempt's route, at the moment [nowMs]. */
    private fun sendOn(route: TelemetryHttp.Route, url: String, nowMs: Long) = try {
        send(route.client(nowMs), url)
    } finally {
        route.ended(nowMs)
    }

    @Test
    fun aPauseInsideAnAttemptLongerThanTheIdleLimitOpensAFreshConnection() {
        // C8: the /v1/sync step builds a remote change's log bundle (seconds); the server closed the connection by its
        // keep-alive meanwhile. The next request of the SAME attempt must not go on that dead connection.
        val server = server(Mode.ANSWER_THEN_CLOSE)
        TelemetryHttp.forAttempt(TelemetryPath.DEFAULT, base).use { route ->
            assertEquals(200, sendOn(route, server.url, nowMs = 10_000).code)
            assertEquals(200, sendOn(route, server.url, nowMs = 10_000 + TelemetryHttp.IDLE_MS + 1).code)
        }
        assertEquals(2, server.requests.get())
        assertEquals(2, server.connections.get())
    }

    @Test
    fun requestsThatFollowEachOtherAtOnceStillShareTheConnection() {
        val server = server(Mode.KEEP_ALIVE)
        TelemetryHttp.forAttempt(TelemetryPath.DEFAULT, base).use { route ->
            for (t in listOf(10_000L, 10_050L, 10_000L + TelemetryHttp.IDLE_MS)) assertEquals(200, sendOn(route, server.url, t).code)
        }
        assertEquals(3, server.requests.get())
        assertEquals(1, server.connections.get())
    }
}
