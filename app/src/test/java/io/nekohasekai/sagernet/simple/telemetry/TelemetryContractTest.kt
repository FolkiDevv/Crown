package io.nekohasekai.sagernet.simple.telemetry

import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * The client against the contract (add-proactive-telemetry C6, task 12.5): the reference JSON of `crown-telemetry`
 * (`contract/fixtures/`, copied into `src/test/resources/telemetry/contract/`) and the Crown copy of `openapi.yaml`. A
 * packet is serialized as the reference request; every answer the D10 table reacts to is parsed to its reaction; a 200
 * without a parsed body deletes nothing (run on a real SQLite).
 */
class TelemetryContractTest {

    private fun fixture(name: String): String =
        javaClass.getResourceAsStream("/telemetry/contract/$name")!!.use { it.readBytes().toString(Charsets.UTF_8) }

    /** The Crown copy of the contract (tests run with the module as the working directory). */
    private val openapi: String by lazy {
        listOf(File("../openspec/changes/add-proactive-telemetry/openapi.yaml"), File("openspec/changes/add-proactive-telemetry/openapi.yaml"))
            .first { it.isFile }.readText()
    }

    /** `required: [...]` of schema [name] in the Crown copy. */
    private fun required(name: String): Set<String> {
        val start = openapi.indexOf("\n    $name:\n")
        assertTrue("schema $name in openapi.yaml", start >= 0)
        val section = openapi.substring(start + 1).let { text ->
            val next = Regex("\n    [A-Za-z]+:\n").find(text, 1)?.range?.first ?: text.length
            text.substring(0, next)
        }
        val line = Regex("required: \\[([^]]*)]").find(section)!!.groupValues[1]
        return line.split(',').map { it.trim() }.filter { it.isNotEmpty() }.toSet()
    }

    // ------------------------------------------------------------------------------------------------ requests

    @Test
    fun aPacketIsSerializedAsTheReferenceRequest() {
        val reference = JSONObject(fixture("events.request.json"))
        val identities = reference.getJSONArray("identities").let { array ->
            (0 until array.length()).map { TelemetryIdentity(array.getJSONObject(it).getString("sub"), array.getJSONObject(it).getString("hwid")) }
        }
        val header = TelemetryProtocol.Header(
            identities = identities,
            vc = reference.getLong("vc"),
            vn = reference.getString("vn"),
            core = reference.getString("core"),
            sdk = reference.getInt("sdk"),
            manufacturer = reference.getString("manufacturer"),
            model = reference.getString("model"),
            abi = reference.getString("abi"),
            sentT = reference.getLong("sent_t"),
            sentMono = reference.getLong("sent_mono"),
            boot = reference.getInt("boot"),
        )
        // The queue stores each event without `seq` (the queue's key); the packet adds it.
        val events = reference.getJSONArray("events")
        val rows = (0 until events.length()).map { i ->
            val event = JSONObject(events.getJSONObject(i).toString())
            val seq = event.remove("seq") as Number
            QueueRow(seq.toLong(), event.getString("id"), header.vc, event.getLong("t"), event.getLong("mono"), event.getInt("boot"), event.toString(), 0)
        }
        val packet = TelemetryProtocol.packet(header, rows)!!
        assertJson(reference.toString(), JSONObject(String(packet.bytes, Charsets.UTF_8)))
        assertEquals(rows.map { it.seq }, packet.seqs)
        // Every field the Crown copy requires of a batch header is there.
        val sent = JSONObject(String(packet.bytes, Charsets.UTF_8))
        for (field in required("BatchHeader") + "events") assertTrue("packet has $field", sent.has(field))
    }

    @Test
    fun theSyncRequestIsTheReferenceRequest() {
        val reference = JSONObject(fixture("sync.request.json"))
        val pair = reference.getJSONArray("identities").getJSONObject(0)
        val body = TelemetryProtocol.syncRequest(
            listOf(TelemetryIdentity(pair.getString("sub"), pair.getString("hwid"))), reference.getLong("vc"), reference.getLong("last_n"),
        )
        assertJson(reference.toString(), JSONObject(String(body, Charsets.UTF_8)))
        for (field in required("SyncRequest")) assertTrue("sync request has $field", reference.has(field))
    }

    @Test
    fun theFarewellAndQueueDroppedEventsCarryTheReferenceFields() {
        val farewell = JSONObject(fixture("farewell.json"))
        // Without fields: only the envelope (and `seq`, added by the packet).
        assertEquals(setOf("id", "seq", "type", "t", "mono", "boot", "process", "net"), farewell.keys().asSequence().toSet())
        val dropped = JSONObject(fixture("queue_dropped.json"))
        for (field in required("QueueDroppedEvent")) assertTrue(dropped.has(field))
        assertEquals("farewell", TelemetrySender.TYPE_FAREWELL)
        assertEquals("queue_dropped", TelemetrySender.TYPE_QUEUE_DROPPED)
    }

    @Test
    fun packetsKeepToTheirEventValueAndByteLimits() {
        val header = header()
        val small = (1L..501L).map { row(it, 100) }
        // The values run out before the 500 events of the contract (an event has at least two).
        val full = TelemetryProtocol.packet(header, small)!!
        assertTrue(full.seqs.size in 50..499 && valuesOf(full) <= TelemetryProtocol.MAX_VALUES)
        assertEquals(10, TelemetryProtocol.packet(header, small, maxEvents = 10)!!.seqs.size)
        // 40 KiB events: about 25 fit 1 MiB.
        val big = (1L..40L).map { row(it, 40 * 1024) }
        val packet = TelemetryProtocol.packet(header, big)!!
        assertTrue(packet.bytes.size <= TelemetryProtocol.MAX_BYTES)
        assertTrue(packet.seqs.size in 20..26)
        assertEquals((1L..packet.seqs.size).toList(), packet.seqs)
    }

    @Test
    fun aBrokenRowIsLeftOutAndReported() {
        val rows = listOf(row(1, 10), QueueRow(2, "b", 1, 1, 1, 1, "not json", 8), row(3, 10))
        val broken = mutableListOf<Long>()
        val packet = TelemetryProtocol.packet(header(), rows, broken)!!
        assertEquals(listOf(1L, 3L), packet.seqs)
        assertEquals(listOf(2L), broken)
        assertNull(TelemetryProtocol.packet(header(), emptyList()))
    }

    // ------------------------------------------------------------------------------------------------ answers

    @Test
    fun everyEventsAnswerOfTheTableHasItsReaction() {
        val ok = TelemetryProtocol.eventsReaction(TelemetryProtocol.Answer(200, fixture("events.200.json"), null))
        assertEquals(TelemetryProtocol.EventsReaction.Delivered(TelemetryProtocol.IngestResult(2, 1, 0)), ok)
        for (code in listOf(400, 413, 422)) {
            val reaction = TelemetryProtocol.eventsReaction(TelemetryProtocol.Answer(code, fixture("events.$code.json"), null))
            assertTrue("$code rejects", reaction is TelemetryProtocol.EventsReaction.Rejected)
        }
        assertEquals(
            TelemetryProtocol.EventsReaction.Rejected(422, "schema_unsupported"),
            TelemetryProtocol.eventsReaction(TelemetryProtocol.Answer(422, fixture("events.422.json"), null)),
        )
        assertEquals(
            TelemetryProtocol.EventsReaction.Wait(429, "rate_limited", 3600),
            TelemetryProtocol.eventsReaction(TelemetryProtocol.Answer(429, fixture("events.429.json"), "3600")),
        )
        assertEquals(
            TelemetryProtocol.EventsReaction.Wait(503, "overloaded", null),
            TelemetryProtocol.eventsReaction(TelemetryProtocol.Answer(503, fixture("events.503.json"), null)),
        )
        // B2: a schema newer than the backend knows is a 503 with its own code and Retry-After 3600.
        assertEquals(
            TelemetryProtocol.EventsReaction.Wait(503, "schema_too_new", 3600),
            TelemetryProtocol.eventsReaction(TelemetryProtocol.Answer(503, """{"error":"schema_too_new"}""", "3600")),
        )
        for (code in listOf(401, 404, 500, 502)) {
            assertTrue(TelemetryProtocol.eventsReaction(TelemetryProtocol.Answer(code, null, null)) is TelemetryProtocol.EventsReaction.Keep)
        }
    }

    @Test
    fun a403OfTheProxyIsRefusedAndOneOfTheBackendIsKept() {
        for (body in listOf(null, "", "<html>403 Forbidden</html>")) {
            assertEquals(TelemetryProtocol.EventsReaction.Refused(403), TelemetryProtocol.eventsReaction(TelemetryProtocol.Answer(403, body, null)))
        }
        assertEquals(TelemetryProtocol.EventsReaction.Keep(403, "blocked"),
            TelemetryProtocol.eventsReaction(TelemetryProtocol.Answer(403, """{"error":"blocked"}""", null)))
    }

    @Test
    fun a200WithoutAParsedBodyKeepsTheEvents() {
        for (body in listOf(null, "", "<html><body>proxy</body></html>", "{}", """{"accepted":"2","duplicates":0,"dropped":0}""",
            """{"accepted":-1,"duplicates":0,"dropped":0}""", """{"accepted":1.5,"duplicates":0,"dropped":0}""", "[]")) {
            assertEquals("body $body", TelemetryProtocol.EventsReaction.Keep(200, null),
                TelemetryProtocol.eventsReaction(TelemetryProtocol.Answer(200, body, null)))
        }
    }

    @Test
    fun everySyncAnswerOfTheTableHasItsReaction() {
        val changes = TelemetryProtocol.syncReaction(TelemetryProtocol.Answer(200, fixture("sync.200.json"), null))
        assertTrue(changes is TelemetryProtocol.SyncReaction.Changes)
        val change = (changes as TelemetryProtocol.SyncReaction.Changes).changes.single()
        assertEquals("k1", change.kid)
        assertEquals(86, change.sig.length)
        assertEquals(TelemetryProtocol.SyncReaction.Changes(emptyList()),
            TelemetryProtocol.syncReaction(TelemetryProtocol.Answer(200, fixture("sync.200.empty.json"), null)))
        assertEquals(TelemetryProtocol.SyncReaction.Skip(400, "bad_envelope"),
            TelemetryProtocol.syncReaction(TelemetryProtocol.Answer(400, fixture("sync.400.json"), null)))
        assertEquals(TelemetryProtocol.SyncReaction.Stop(429, "rate_limited", 120),
            TelemetryProtocol.syncReaction(TelemetryProtocol.Answer(429, fixture("sync.429.json"), "120")))
        assertEquals(TelemetryProtocol.SyncReaction.Stop(503, "overloaded", 5),
            TelemetryProtocol.syncReaction(TelemetryProtocol.Answer(503, fixture("sync.503.json"), "5")))
        // A proxy's page or another code: the route works, the step is skipped.
        assertEquals(TelemetryProtocol.SyncReaction.Skip(200, null), TelemetryProtocol.syncReaction(TelemetryProtocol.Answer(200, "<html/>", null)))
        assertEquals(TelemetryProtocol.SyncReaction.Skip(404, null), TelemetryProtocol.syncReaction(TelemetryProtocol.Answer(404, null, null)))
    }

    @Test
    fun everyLogAnswerOfTheTableHasItsReaction() {
        assertEquals(TelemetryProtocol.LogReaction.Accepted("K7F2"),
            TelemetryProtocol.logReaction(TelemetryProtocol.Answer(200, fixture("logs.200.json"), null)))
        for (code in listOf(400, 403, 413, 429)) {
            assertTrue("$code", TelemetryProtocol.logReaction(TelemetryProtocol.Answer(code, fixture("logs.$code.json"), null)) is TelemetryProtocol.LogReaction.Dropped)
        }
        assertTrue(TelemetryProtocol.logReaction(TelemetryProtocol.Answer(507, fixture("logs.507.json"), null)) is TelemetryProtocol.LogReaction.Keep)
        assertTrue(TelemetryProtocol.logReaction(TelemetryProtocol.Answer(200, "<html/>", null)) is TelemetryProtocol.LogReaction.Keep)
    }

    @Test
    fun everyErrorCodeOfTheFixturesIsInTheContractCopy() {
        val examples = Regex("examples: \\[(schema_unsupported[^]]*)]").find(openapi)!!.groupValues[1].split(',').map { it.trim() }.toSet()
        for (name in listOf("events.400.json", "events.413.json", "events.422.json", "events.429.json", "events.503.json",
            "sync.400.json", "sync.429.json", "sync.503.json", "logs.400.json", "logs.403.json", "logs.413.json", "logs.429.json", "logs.507.json")) {
            val code = TelemetryProtocol.errorCode(fixture(name))
            assertTrue("$name: $code", code != null && code in examples)
        }
        assertTrue("schema_too_new" in examples)
        // The Crown copy documents the 503 of /v1/events with its Retry-After (B2).
        assertTrue(openapi.contains("`schema_too_new` — `schema` пакета новее"))
    }

    @Test
    fun retryAfterIsSecondsCutToADay() {
        assertEquals(3600L, TelemetryProtocol.retryAfterSeconds("3600"))
        assertEquals(86_400L, TelemetryProtocol.retryAfterSeconds("999999"))
        assertNull(TelemetryProtocol.retryAfterSeconds(null))
        assertNull(TelemetryProtocol.retryAfterSeconds("0"))
        assertNull(TelemetryProtocol.retryAfterSeconds("Wed, 21 Oct 2015 07:28:00 GMT"))
    }

    // ------------------------------------------------------------------------------------------------ on the queue

    private lateinit var dir: File
    private lateinit var sql: JdbcSql
    private lateinit var store: TelemetryStore

    @Before
    fun setUp() {
        dir = Files.createTempDirectory("contract").toFile()
        sql = JdbcSql(File(dir, "telemetry.db"))
        store = TelemetryStore(sql).apply { create() }
        store.reconcile(true, "[]")
    }

    @After
    fun tearDown() {
        sql.close()
        dir.deleteRecursively()
    }

    private val now = TelemetryNow(1_800_000_000_000L, 1000, 1)

    private fun queue(n: Int): List<Long> {
        repeat(n) { i ->
            val id = "%032x".format(i + 1)
            store.insert(QueuedEvent(id, 1, now.t, now.mono, 1, JSONObject().put("id", id).put("type", "t").toString()), now)
        }
        return store.oldest(n).map { it.seq }
    }

    /** An event of version [vc] with [values] JSON values of its own. */
    private fun queueEvent(i: Int, vc: Long, values: Int) {
        val id = "%032x".format(i)
        val body = JSONObject().put("id", id).put("type", "t").put("v", org.json.JSONArray(List(values) { it }))
        store.insert(QueuedEvent(id, vc, now.t, now.mono, 1, body.toString()), now)
    }

    /** The packets loop of the sender against a proxy that answers 403 by [refuses]; the delivered `vc`, in order. */
    private fun drain(maxPackets: Int = 20, refuses: (TelemetryProtocol.Packet) -> Boolean): Pair<List<Long>, Int> {
        val split = TelemetryProtocol.PacketSplit()
        val delivered = ArrayList<Long>()
        var packets = 0
        while (packets < maxPackets) {
            val vc = store.oldestVersion(split.aside) ?: break
            val packet = TelemetryProtocol.packet(header(), store.oldestOf(vc, split.maxEvents, split.aside), maxEvents = split.maxEvents)!!
            packets++
            val answer = if (refuses(packet)) TelemetryProtocol.Answer(403, "<html/>", null) else TelemetryProtocol.Answer(200, fixture("events.200.json"), null)
            val reaction = TelemetryProtocol.eventsReaction(answer)
            SenderState.applyEvents(store, packet.seqs, reaction)
            if (reaction is TelemetryProtocol.EventsReaction.Delivered) {
                repeat(packet.seqs.size) { delivered += vc }
                split.delivered()
            } else if (!split.refused(packet.seqs)) {
                break
            }
        }
        return delivered to packets
    }

    private fun valuesOf(packet: TelemetryProtocol.Packet) = TelemetryProtocol.values(JSONObject(String(packet.bytes, Charsets.UTF_8)))

    @Test
    fun aPacketStaysUnderTheValuesTheProxyAllows() {
        repeat(200) { queueEvent(it, 1, 15) }
        val packet = TelemetryProtocol.packet(header(), store.oldest(200))!!
        assertTrue("values ${valuesOf(packet)}", valuesOf(packet) in 850..TelemetryProtocol.MAX_VALUES)
        // One event over the limit still goes, alone.
        store.clearQueue()
        repeat(2) { queueEvent(it, 1, 2000) }
        assertEquals(1, TelemetryProtocol.packet(header(), store.oldest(2))!!.seqs.size)
    }

    @Test
    fun aRefusedPacketIsSplitAndTheQueueReachesTheNewVersion() {
        // Issue #183: events of an old version in front, the proxy refuses their packet.
        repeat(60) { queueEvent(it, 1, 10) }
        repeat(5) { queueEvent(100 + it, 2, 10) }
        val (delivered, _) = drain { valuesOf(it) > 300 }
        assertEquals(List(60) { 1L } + List(5) { 2L }, delivered)
        assertEquals(0L, store.size().first)
        assertEquals(0L, store.dropped().rejected)
    }

    @Test
    fun anEventRefusedAloneDoesNotHoldUpTheRest() {
        queueEvent(1, 1, 5000)
        repeat(30) { queueEvent(10 + it, 2, 10) }
        val (delivered, _) = drain { valuesOf(it) > 1000 }
        assertEquals(List(30) { 2L }, delivered)
        // It stays for the next attempt.
        assertEquals(listOf("%032x".format(1)), store.oldest(10).map { it.id })
    }

    @Test
    fun aProxyThatRefusesEverythingEndsTheAttemptAndKeepsTheQueue() {
        repeat(500) { queueEvent(it, 1, 10) }
        val (delivered, packets) = drain { true }
        assertEquals(emptyList<Long>(), delivered)
        assertTrue("packets $packets", packets <= 10)
        assertEquals(500L, store.size().first)
        assertEquals(0L, store.dropped().rejected)
    }

    @Test
    fun a200WithoutABodyDeletesNothingFromTheQueue() {
        val seqs = queue(3)
        for (body in listOf(null, "<html>proxy</html>", "{}")) {
            val reaction = TelemetryProtocol.eventsReaction(TelemetryProtocol.Answer(200, body, null))
            assertEquals(0, SenderState.applyEvents(store, seqs, reaction))
        }
        assertEquals(3L, store.size().first)
        assertEquals(0L, store.dropped().rejected)
    }

    @Test
    fun a422DeletesAndCountsAParsed200Deletes() {
        val seqs = queue(4)
        assertEquals(2, SenderState.applyEvents(store, seqs.take(2), TelemetryProtocol.eventsReaction(TelemetryProtocol.Answer(422, fixture("events.422.json"), null))))
        assertEquals(2L, store.dropped().rejected)
        assertEquals(2, SenderState.applyEvents(store, seqs.drop(2), TelemetryProtocol.eventsReaction(TelemetryProtocol.Answer(200, fixture("events.200.json"), null))))
        assertEquals(0L, store.size().first)
        assertEquals(2L, store.dropped().rejected)
        // 429 and 503 keep.
        val more = queue(1)
        assertEquals(0, SenderState.applyEvents(store, more, TelemetryProtocol.eventsReaction(TelemetryProtocol.Answer(429, null, "60"))))
        assertEquals(1L, store.size().first)
    }

    @Test
    fun noAnswerIsA503WithoutRetryAfterAndKeepsTheEvents() {
        // An answer lost to a reset during or after the body went (crown-telemetry 16e7a8f): never delivered, never dropped.
        val reaction = TelemetryProtocol.eventsReaction(null)
        assertEquals(TelemetryProtocol.EventsReaction.Wait(TelemetryProtocol.NO_ANSWER, null, null), reaction)
        assertEquals(
            TelemetryProtocol.eventsReaction(TelemetryProtocol.Answer(503, null, null))::class,
            reaction::class,
        )
        val seqs = queue(3)
        assertEquals(0, SenderState.applyEvents(store, seqs, reaction))
        assertEquals(3L, store.size().first)
        assertEquals(0L, store.dropped().rejected)
    }

    @Test
    fun aPacketStaysWellUnderTheBackendCeilings() {
        // Contract: 256 KiB gzipped, 1 MiB uncompressed, and the body within 10 s (503 `overloaded` otherwise).
        // The client keeps to 64 KiB gzipped (10 s at ~6.4 KiB/s) and 960 KiB of JSON.
        assertTrue(TelemetryProtocol.MAX_GZIP_BYTES <= 64 * 1024)
        assertTrue(TelemetryProtocol.MAX_BYTES <= 1024 * 1024 - 64 * 1024)
        assertTrue(openapi.contains("256 КиБ сжатого и 1 МиБ распакованного"))
        assertTrue(openapi.contains("тело не пришло за 10 с"))
        // Events that do not compress (random hex): 800 KiB of them would gzip to about 440 KiB, so the packet is halved.
        val packet = TelemetryProtocol.packet(header(), randomRows(200, 4000))!!
        assertTrue("gzip ${packet.gzip.size}", packet.gzip.size <= TelemetryProtocol.MAX_GZIP_BYTES)
        assertTrue(packet.bytes.size <= TelemetryProtocol.MAX_BYTES)
        assertTrue("halved: ${packet.seqs.size}", packet.seqs.size in 10..40)
        assertEquals((1L..packet.seqs.size).toList(), packet.seqs)
        // What goes out is the gzip of exactly the JSON, with exactly those events.
        val unzipped = java.util.zip.GZIPInputStream(packet.gzip.inputStream()).use { it.readBytes() }
        assertTrue(unzipped.contentEquals(packet.bytes))
        assertEquals(packet.seqs.size, JSONObject(String(packet.bytes, Charsets.UTF_8)).getJSONArray("events").length())
        // One event whose gzip alone is over the cap still goes, alone (it is never dropped for it).
        val single = TelemetryProtocol.packet(header(), randomRows(3, 140_000))!!
        assertEquals(listOf(1L), single.seqs)
        assertTrue(single.gzip.size > TelemetryProtocol.MAX_GZIP_BYTES)
    }

    private fun randomRows(n: Int, hexChars: Int): List<QueueRow> {
        val random = java.util.Random(7)
        return (1L..n.toLong()).map { seq ->
            val pad = buildString { repeat(hexChars) { append("%x".format(random.nextInt(16))) } }
            QueueRow(seq, "%032x".format(seq), 1, 1, 1, 1, JSONObject().put("id", "%032x".format(seq)).put("type", "t").put("pad", pad).toString(), hexChars)
        }
    }

    @Test
    fun theSyncBodyIsGzipAsTheContractRequires() {
        // crown-telemetry feat/telemetry-b3 4f1f8b9c: `/v1/sync` takes only a gzip body (`Content-Encoding: gzip`).
        val sync = openapi.substring(openapi.indexOf("\n  /v1/sync:"), openapi.indexOf("\n  /v1/logs:"))
        assertTrue(Regex("name: Content-Encoding\\s+in: header\\s+required: true\\s+schema:\\s+type: string\\s+const: gzip").containsMatchIn(sync))
        val reference = JSONObject(fixture("sync.request.json"))
        val pair = reference.getJSONArray("identities").getJSONObject(0)
        val identities = listOf(TelemetryIdentity(pair.getString("sub"), pair.getString("hwid")))
        val body = TelemetryProtocol.syncBody(identities, reference.getLong("vc"), reference.getLong("last_n"))
        val unzipped = java.util.zip.GZIPInputStream(body.inputStream()).use { it.readBytes() }
        assertJson(reference.toString(), JSONObject(String(unzipped, Charsets.UTF_8)))
        // 16 pairs (the most a request carries) stay far under the 16 KiB limit, compressed and not.
        val many = (1..20).map { TelemetryIdentity("%064x".format(it), "HWID%012d".format(it)) }
        val plain = TelemetryProtocol.syncRequest(many, 1, 0)
        assertEquals(16, JSONObject(String(plain, Charsets.UTF_8)).getJSONArray("identities").length())
        assertTrue(plain.size < 4 * 1024)
        assertTrue(TelemetryProtocol.syncBody(many, 1, 0).size < 4 * 1024)
    }

    @Test
    fun onlyPairsTheContractAcceptsAreSent() {
        val good = TelemetryIdentity("a".repeat(64), "TESTHWID00000001")
        // A HWID the user typed (a space, an underscore, too short) or a malformed sub would get the whole packet refused.
        val bad = listOf(
            TelemetryIdentity("b".repeat(64), "my phone 1"),
            TelemetryIdentity("c".repeat(64), "my_phone_01"),
            TelemetryIdentity("d".repeat(64), "short"),
            TelemetryIdentity("E".repeat(64), "TESTHWID00000002"),
        )
        assertEquals(listOf(good), TelemetryProtocol.sendable(bad + good + good))
        assertTrue(TelemetryProtocol.sendable(bad).isEmpty())
        // The contract's own patterns.
        assertTrue(openapi.contains("pattern: '^[0-9a-f]{64}\$'"))
        assertTrue(openapi.contains("pattern: '^[a-zA-Z0-9=-]{10,64}\$'"))
        // Header and stored pairs go through the same filter.
        val header = TelemetryProtocol.Header(bad + good, 1, "1", "c", 36, "m", "p", "x86_64", 1, 1, 1).json()
        assertEquals(1, header.getJSONArray("identities").length())
        val stored = TelemetryProtocol.identitiesJson(bad + good).toString()
        assertEquals(listOf(good), TelemetryProtocol.parsePairs(stored))
    }

    private fun header() = TelemetryProtocol.Header(
        listOf(TelemetryIdentity("0".repeat(64), "TESTHWID00000001")), 1, "1.0", "core", 36, "m", "p", "x86_64", 1, 1, 1,
    )

    private fun row(seq: Long, pad: Int) = QueueRow(
        seq, "%032x".format(seq), 1, 1, 1, 1,
        JSONObject().put("id", "%032x".format(seq)).put("type", "t").put("pad", "x".repeat(pad)).toString(), pad,
    )
}
