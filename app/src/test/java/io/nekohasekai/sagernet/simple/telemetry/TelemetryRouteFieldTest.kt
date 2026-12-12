package io.nekohasekai.sagernet.simple.telemetry

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.zip.GZIPInputStream

/**
 * The `route` of a request (add-proactive-telemetry C9, contract 1.2.0 `BatchHeader.route`, `SyncRequest.route`): the
 * body of `/v1/events` and of `/v1/sync` says which route that request takes, `core` through the app's core or `direct`
 * straight to the backend. One source: [TelemetryPath], the path the sender chose and logs as `route=…`.
 */
class TelemetryRouteFieldTest {

    private val pair = TelemetryIdentity("0".repeat(64), "TESTHWID00000001")

    private fun unzip(bytes: ByteArray) = JSONObject(String(GZIPInputStream(bytes.inputStream()).use { it.readBytes() }, Charsets.UTF_8))

    private fun header(route: TelemetryPath?) =
        TelemetryProtocol.Header(listOf(pair), 1, "1.0", "core", 36, "m", "p", "x86_64", 1, 1, 1, route)

    private fun rows(n: Int) = (1L..n.toLong()).map { seq ->
        QueueRow(seq, "%032x".format(seq), 1, 1, 1, 1, JSONObject().put("id", "%032x".format(seq)).put("type", "t").toString(), 8)
    }

    @Test
    fun everyPathHasAWireRouteOfTheContract() {
        assertEquals("core", TelemetryPath.CORE.wire)
        assertEquals("direct", TelemetryPath.DIRECT.wire)
        // Crown's VPN not connected: the ordinary default network, not through the core.
        assertEquals("direct", TelemetryPath.DEFAULT.wire)
        for (path in TelemetryPath.entries) assertTrue(path.wire in setOf("direct", "core"))
    }

    @Test
    fun theSyncBodyCarriesTheRouteOfItsPath() {
        for (path in TelemetryPath.entries) {
            val sent = unzip(TelemetryProtocol.syncBody(listOf(pair), 7, 3, path))
            assertEquals(path.wire, sent.getString("route"))
            // The rest of the request is unchanged.
            assertEquals(7, sent.getLong("vc"))
            assertEquals(3, sent.getLong("last_n"))
            assertEquals(1, sent.getJSONArray("identities").length())
        }
    }

    @Test
    fun theEventsPacketCarriesTheRouteOfItsPath() {
        for (path in TelemetryPath.entries) {
            val packet = TelemetryProtocol.packet(header(path), rows(3))!!
            assertEquals(path.wire, JSONObject(String(packet.bytes, Charsets.UTF_8)).getString("route"))
            // What goes out (the gzip) says the same.
            assertEquals(path.wire, unzip(packet.gzip).getString("route"))
            assertSame(packet, packet.on(path))
        }
    }

    @Test
    fun aPacketMovedToAnotherPathCarriesThatPathsRoute() {
        // A farewell builds its first packet for the plan's first path (core) and tries direct when core gives no answer.
        val built = TelemetryProtocol.packet(header(TelemetryPath.CORE), rows(5))!!
        val moved = built.on(TelemetryPath.DIRECT)
        assertNotSame(built, moved)
        assertEquals(built.seqs, moved.seqs)
        val sent = unzip(moved.gzip)
        assertEquals("direct", sent.getString("route"))
        // What goes out is the gzip of exactly its JSON.
        assertTrue(GZIPInputStream(moved.gzip.inputStream()).use { it.readBytes() }.contentEquals(moved.bytes))
        // Same events, same header otherwise.
        val before = JSONObject(String(built.bytes, Charsets.UTF_8))
        val keys = before.keys().asSequence().toSet()
        assertEquals(keys, sent.keys().asSequence().toSet())
        for (key in keys) if (key != "route") assertEquals(key, before.get(key).toString(), sent.get(key).toString())
        // And back: the route follows the path each time.
        assertEquals("core", unzip(moved.on(TelemetryPath.CORE).gzip).getString("route"))
    }

    /** The Crown copy of the contract (tests run with the module as the working directory). */
    private val openapi: String by lazy {
        listOf(java.io.File("../openspec/changes/add-proactive-telemetry/openapi.yaml"), java.io.File("openspec/changes/add-proactive-telemetry/openapi.yaml"))
            .first { it.isFile }.readText().replace("\r\n", "\n")
    }

    /** The text of schema [name] in the Crown copy, up to the next schema. */
    private fun schema(name: String): String {
        val start = openapi.indexOf("\n    $name:\n")
        assertTrue("schema $name in openapi.yaml", start >= 0)
        val text = openapi.substring(start + 1)
        val next = Regex("\n    [A-Za-z]+:\n").find(text, 1)?.range?.first ?: text.length
        return text.substring(0, next)
    }

    @Test
    fun theContractHasTheRouteFieldTheClientSends() {
        assertTrue(Regex("\ninfo:\n(?:  .*\n)*?  version: 1\\.3\\.0\n").containsMatchIn(openapi))
        assertTrue(Regex("type: string\\s+enum: \\[direct, core]").containsMatchIn(schema("SendRoute")))
        val values = Regex("enum: \\[([^]]*)]").find(schema("SendRoute"))!!.groupValues[1].split(',').map { it.trim() }.toSet()
        assertEquals(values, TelemetryPath.entries.map { it.wire }.toSet())
        for (name in listOf("BatchHeader", "SyncRequest")) {
            val text = schema(name)
            assertTrue("$name.route", Regex("\n        route:\n          \\\$ref: '#/components/schemas/SendRoute'(\n|$)").containsMatchIn(text))
            // Optional: an older client without it stays valid.
            val required = Regex("required: \\[([^]]*)]").find(text)!!.groupValues[1]
            assertTrue("$name: route not required", "route" !in required.split(',').map { it.trim() })
        }
    }

    @Test
    fun withoutARouteTheFieldIsLeftOut() {
        // The field is optional: only a caller without a path (none in the sender) leaves it out.
        assertTrue(!JSONObject(String(TelemetryProtocol.syncRequest(listOf(pair), 1, 0), Charsets.UTF_8)).has("route"))
        assertTrue(!header(null).json().has("route"))
    }
}
