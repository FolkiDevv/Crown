package io.nekohasekai.sagernet.update

import io.nekohasekai.sagernet.simple.guard.OwnerGuard
import io.nekohasekai.sagernet.utils.AlwaysOnVpn
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.Dns
import okhttp3.Request
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ServerSocket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

class UpdateTransportTest {
    private val loopback = InetAddress.getByName("127.0.0.1")

    private inner class Endpoint {
        val server = ServerSocket(0, 10, loopback)
        val requests = CopyOnWriteArrayList<String>()
        val received = CountDownLatch(1)
        @Volatile var respond: () -> String = { "200 OK\r\nContent-Length: 2\r\n\r\nok" }

        init {
            thread(isDaemon = true) {
                while (!server.isClosed) {
                    val socket = try { server.accept() } catch (_: IOException) { break }
                    socket.use {
                        val input = it.getInputStream().bufferedReader()
                        requests.add(input.readLine() ?: return@use)
                        while (!input.readLine().isNullOrEmpty()) Unit
                        received.countDown()
                        val reply = respond()
                        runCatching { it.getOutputStream().write("HTTP/1.1 $reply".toByteArray()) }
                    }
                }
            }
        }
    }

    private val proxy = Endpoint()
    private val origin = Endpoint()
    private val dns = CopyOnWriteArrayList<String>()
    private val release = CountDownLatch(1)
    @Volatile private var allowed = true
    private var connected = true
    private val request = Request.Builder().url("https://updates.test:${origin.server.localPort}/apk").build()

    // Substitute the Go decision and test-only plaintext loopback endpoints. Only the proxy sees
    // absolute-form URLs. Direct traffic must use the route's DNS even on a cross-host redirect.
    private val transport = UpdateTransport { previous, failure, status ->
        val tunnel = previous.isEmpty() && connected
        if (!tunnel && (!allowed || failure == "http" && status != 503)) return@UpdateTransport null
        val client = UpdateRoutes.updateClient(5)
            .proxy(if (tunnel) Proxy(Proxy.Type.HTTP, InetSocketAddress(loopback, proxy.server.localPort)) else Proxy.NO_PROXY)
            .dns(object : Dns {
                override fun lookup(hostname: String): List<InetAddress> {
                    dns.add(hostname)
                    return listOf(loopback)
                }
            })
            .addInterceptor { chain ->
                chain.proceed(chain.request().newBuilder().url(request.url.newBuilder().scheme("http").build()).build())
            }.build()
        UpdateTransport.Attempt(if (tunnel) "tunnel" else "direct", client)
    }

    private suspend fun get() = transport.get(request) { _, input -> String(input.readBytes()) }

    @After fun close() {
        release.countDown()
        proxy.server.close()
        origin.server.close()
    }

    @Test fun tunnelSuccessDoesNotResolveOrContactOrigin() = runBlocking {
        assertEquals("ok", get())
        assertTrue(proxy.requests.single().startsWith("GET http://updates.test:"))
        assertTrue(origin.requests.isEmpty())
        assertTrue(dns.isEmpty())
    }

    @Test fun retryStartsAtOriginalUrlAndBindsRedirectDns() = runBlocking {
        proxy.respond = { "503 Busy\r\nRetry-After: 0\r\nContent-Length: 0\r\n\r\n" }
        origin.respond = {
            if (origin.requests.size == 1) {
                "302 Found\r\nLocation: http://asset.test:${origin.server.localPort}/file\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
            } else "200 OK\r\nContent-Length: 2\r\n\r\nok"
        }
        assertEquals("ok", get())
        assertEquals(1, proxy.requests.size)
        assertEquals(listOf("updates.test", "asset.test"), dns)
        assertEquals(listOf("GET /apk HTTP/1.1", "GET /file HTTP/1.1"), origin.requests)
    }

    @Test fun interruptedBodyStartsOver() = runBlocking {
        proxy.respond = { "200 OK\r\nContent-Length: 6\r\n\r\nbad" }
        assertEquals("ok", get())
        assertEquals(1, proxy.requests.size)
        assertEquals(1, origin.requests.size)
    }

    @Test fun disconnectedUsesDirectOnlyOnce() = runBlocking {
        connected = false
        assertEquals("ok", get())
        assertTrue(proxy.requests.isEmpty())
        assertEquals(1, origin.requests.size)
    }

    @Test fun bothFailWithoutThirdAttempt() = runBlocking {
        proxy.respond = { "503 Busy\r\nRetry-After: 0\r\nContent-Length: 0\r\n\r\n" }
        origin.respond = proxy.respond
        assertTrue(runCatching { get() }.exceptionOrNull() is IOException)
        assertEquals(1, proxy.requests.size)
        assertEquals(1, origin.requests.size)
    }

    @Test fun permissionIsRecheckedBeforeRetry() = runBlocking {
        proxy.respond = {
            allowed = false
            "503 Busy\r\nRetry-After: 0\r\nContent-Length: 0\r\n\r\n"
        }
        assertTrue(runCatching { get() }.isFailure)
        assertEquals(1, proxy.requests.size)
        assertTrue(origin.requests.isEmpty())
    }

    @Test fun cancellationAbortsTheInFlightCall() = runBlocking {
        proxy.respond = {
            release.await(8, TimeUnit.SECONDS)
            "503 Busy\r\nRetry-After: 0\r\nContent-Length: 0\r\n\r\n"
        }
        val job = launch(Dispatchers.IO) { get() }
        assertTrue(proxy.received.await(3, TimeUnit.SECONDS))
        withTimeout(2000) { job.cancelAndJoin() }
        assertTrue(origin.requests.isEmpty())
    }

    @Test fun rejectionAndLocalIoNeverSwitchRoutes() = runBlocking {
        assertTrue(runCatching { transport.get(request) { _, input -> JSONObject(String(input.readBytes())) } }.isFailure)
        assertTrue(runCatching { transport.get(request) { _, _ -> throw IOException("disk full") } }.isFailure)
        assertTrue(runCatching { transport.get(request) { _, _ -> throw UpdateVerifier.Rejected("signature") } }.isFailure)
        proxy.respond = { "404 Missing\r\nContent-Length: 0\r\n\r\n" }
        assertTrue(runCatching { get() }.isFailure)
        assertEquals(4, proxy.requests.size)
        assertTrue(origin.requests.isEmpty())
    }

    @Test fun onlyHttpsAndTrustedBrowserPages() = runBlocking {
        assertTrue(runCatching { transport.get(Request.Builder().url("http://updates.test").build()) { _, _ -> } }.isFailure)
        assertFalse(UpdateRoutes.updateClient(5).build().followSslRedirects)
        assertEquals(UpdateChecker.RELEASES_PAGE, UpdateChecker.releasePage("https://example.test/"))
        assertEquals("${UpdateChecker.RELEASES_PAGE}/tag/v1.2.3", UpdateChecker.releasePage("v1.2.3"))
        assertTrue(proxy.requests.isEmpty())
    }

    @Test fun failClosedOnUnknownLockdownForeignVpnAndRestrictiveSettings() {
        fun permitted(
            lockdown: AlwaysOnVpn.State = AlwaysOnVpn.State.OFF,
            bypass: Boolean = true,
            proxyOnly: Boolean = false,
            owned: Boolean = true,
            physical: Boolean = true,
        ) = UpdateRoutes.directAllowed(physical, true, owned, true, false, true, proxyOnly, bypass, lockdown)
        assertTrue(permitted())
        assertFalse(permitted(AlwaysOnVpn.State.LOCKDOWN))
        assertFalse(permitted(AlwaysOnVpn.State.UNKNOWN))
        assertFalse(permitted(bypass = false))
        assertFalse(permitted(proxyOnly = true))
        assertFalse(permitted(owned = false))
        assertFalse(permitted(physical = false))
        assertFalse(UpdateRoutes.permitsRules("""{"route":{"rules":[{"action":"reject"}]}}"""))
        assertTrue(UpdateRoutes.permitsRules("""{"route":{"rules":[{"inbound":"dns-in","action":"reject"}]}}"""))
        assertTrue(UpdateRoutes.permitsRules("""{"route":{"rules":[${OwnerGuard.rule()},${OwnerGuard.pingRule()}]}}"""))
    }
}
