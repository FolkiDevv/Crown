package io.nekohasekai.sagernet.simple.telemetry

import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.util.Random
import java.util.zip.ZipInputStream

/**
 * The Пакет журнала (add-proactive-telemetry C8, tasks 14.1, 14.3): the zip the backend's strict reader accepts, the cut
 * to 2 MiB from the START of the log (never inside the zip), the headers equal to `meta.json`, and the one pending bundle
 * in `telemetry.db` (replace, answers, 7 days, what the button sees).
 */
class LogBundleTest {

    private val pairs = listOf(
        TelemetryIdentity("a".repeat(64), "TESTHWID00000001"),
        TelemetryIdentity("b".repeat(64), "TESTHWID00000002"),
    )

    private fun meta(reason: LogReason = LogReason.BUTTON, crashId: String? = null) = LogMeta(
        id = "6f1c2d3e-4b5a-4c6d-8e7f-90a1b2c3d4e5",
        identities = pairs,
        reason = reason,
        vc = 1234,
        vn = "1.2.3",
        core = "abcdef12",
        process = "ui",
        crashId = crashId,
        exception = if (crashId != null) "java.lang.IllegalStateException" else null,
        markedT = if (crashId != null) 1_799_999_999_000L else null,
    )

    /** name → content of every entry, read with the platform reader. */
    private fun entries(zip: ByteArray): LinkedHashMap<String, ByteArray> {
        val out = LinkedHashMap<String, ByteArray>()
        ZipInputStream(ByteArrayInputStream(zip)).use { input ->
            while (true) {
                val entry = input.nextEntry ?: break
                out[entry.name] = input.readBytes()
            }
        }
        return out
    }

    /**
     * The backend's own checks (crown-telemetry `ingest/logzip.rs`): one end record that ends the file, one disk, no
     * zip64, ≤ 16 plain unique names, stored/deflate, no encryption, local headers agreeing with the central directory
     * (zero sizes only with a data descriptor), `meta.json` present.
     */
    private fun assertBackendAccepts(zip: ByteArray) {
        val b = ByteBuffer.wrap(zip).order(ByteOrder.LITTLE_ENDIAN)
        val eocd = zip.size - 22
        assertEquals("end record ends the file (no comment)", 0x06054b50, b.getInt(eocd))
        assertEquals("one disk", 0, b.getShort(eocd + 4).toInt())
        val count = b.getShort(eocd + 10).toInt() and 0xffff
        assertTrue(count in 1..16)
        val cdSize = b.getInt(eocd + 12)
        var at = b.getInt(eocd + 16)
        assertEquals("central directory right before the end record", eocd, at + cdSize)
        val names = HashSet<String>()
        repeat(count) {
            assertEquals(0x02014b50, b.getInt(at))
            val flags = b.getShort(at + 8).toInt() and 0xffff
            val method = b.getShort(at + 10).toInt()
            val crc = b.getInt(at + 16)
            val compressed = b.getInt(at + 20)
            val inflated = b.getInt(at + 24)
            val nameLen = b.getShort(at + 28).toInt() and 0xffff
            val extraLen = b.getShort(at + 30).toInt() and 0xffff
            val commentLen = b.getShort(at + 32).toInt() and 0xffff
            val local = b.getInt(at + 42)
            val name = String(zip, at + 46, nameLen, Charsets.UTF_8)
            assertTrue(name, Regex("[A-Za-z0-9][A-Za-z0-9._-]{0,63}").matches(name))
            assertTrue("unique $name", names.add(name))
            assertTrue(method == 0 || method == 8)
            assertEquals("no encryption", 0, flags and 0x41)
            assertTrue("no zip64", compressed != -1 && inflated != -1)
            // The local header.
            assertEquals(0x04034b50, b.getInt(local))
            val localFlags = b.getShort(local + 6).toInt() and 0xffff
            assertEquals(method, b.getShort(local + 8).toInt())
            assertEquals(0, localFlags and 0x41)
            val descriptor = localFlags and 0x08 != 0
            for ((offset, value) in listOf(14 to crc, 18 to compressed, 22 to inflated)) {
                val l = b.getInt(local + offset)
                assertTrue("local field $offset of $name", l == value || (descriptor && l == 0))
            }
            assertEquals(name, String(zip, local + 30, b.getShort(local + 26).toInt() and 0xffff, Charsets.UTF_8))
            at += 46 + nameLen + extraLen + commentLen
        }
        assertTrue("meta.json present", LogBundle.META in names)
    }

    @Test
    fun aBundleIsAZipTheBackendAccepts() {
        val zip = LogBundle.assemble(
            meta(), "line 1\nline 2\n",
            listOf(LogBundle.REPORT to "{\"a\":1}", LogBundle.CONFIG to "{\"b\":2}"),
        )!!
        assertBackendAccepts(zip)
        assertEquals(listOf("meta.json", "log.txt", "report.json", "config.json"), entries(zip).keys.toList())
        assertEquals("line 1\nline 2\n", String(entries(zip).getValue("log.txt")))
    }

    @Test
    fun theHeadersEqualMetaJson() {
        for (m in listOf(meta(), meta(LogReason.CRASH, crashId = "0123456789abcdef0123456789abcdef"))) {
            val zip = LogBundle.assemble(m, "x\n")!!
            val json = JSONObject(String(entries(zip).getValue("meta.json")))
            val headers = LogBundle.headers(m)
            assertEquals(json.getString("id"), headers.getValue("Crown-Log-Id"))
            val header = JSONArray(headers.getValue("Crown-Identity"))
            val inMeta = json.getJSONArray("identities")
            assertEquals(inMeta.toString(), header.toString())
            // As the backend parses them: each pair exactly {sub, hwid}.
            for (i in 0 until header.length()) assertEquals(setOf("sub", "hwid"), header.getJSONObject(i).keys().asSequence().toSet())
            // The stored form gives the same headers.
            assertEquals(headers, LogBundle.headers(m.id, TelemetryProtocol.parsePairs(inMeta.toString())))
            assertEquals(m.reason.wire, json.getString("reason"))
            // A UUID, as the backend's `Crown-Log-Id` must be.
            assertTrue(Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}").matches(json.getString("id")))
        }
        val crash = JSONObject(String(entries(LogBundle.assemble(meta(LogReason.CRASH, "0123456789abcdef0123456789abcdef"), "")!!).getValue("meta.json")))
        assertEquals("0123456789abcdef0123456789abcdef", crash.getString("crash_id"))
        assertEquals("java.lang.IllegalStateException", crash.getString("exception"))
        assertEquals(1_799_999_999_000L, crash.getLong("marked_t"))
    }

    /** Lines of random hex: they do not compress below about half, so 5 MiB of them must be cut. */
    private fun noisyLog(lines: Int): String {
        val random = Random(7)
        val sb = StringBuilder()
        for (i in 0 until lines) {
            sb.append("line ").append(i).append(' ')
            repeat(16) { sb.append(Integer.toHexString(random.nextInt())) }
            sb.append('\n')
        }
        return sb.toString()
    }

    @Test
    fun aBigLogLosesItsStartAndTheZipFits() {
        val log = noisyLog(40_000) // about 5.5 MiB
        assertTrue(log.length > 4 * LogBundle.MAX_BYTES / 2)
        val zip = LogBundle.assemble(meta(), log, listOf(LogBundle.REPORT to "{\"r\":true}"))!!
        assertTrue("${zip.size}", zip.size <= LogBundle.MAX_BYTES)
        assertBackendAccepts(zip)
        val files = entries(zip)
        val text = String(files.getValue("log.txt"))
        // The newest lines stay, the first ones went; the cut starts at a whole line and says so.
        assertTrue(text.endsWith(log.lines()[39999] + "\n"))
        assertFalse(text.contains("\nline 0 "))
        assertTrue(text.startsWith("["))
        val firstKept = text.lines()[1]
        assertTrue(firstKept, Regex("line \\d+ [0-9a-f]+").matches(firstKept))
        // The other files are whole.
        assertEquals("{\"r\":true}", String(files.getValue("report.json")))
        assertNotNull(files["meta.json"])
    }

    @Test
    fun aBundleThatCannotFitIsNotMade() {
        val huge = noisyLog(40_000)
        assertNull(LogBundle.assemble(meta(), "x", listOf(LogBundle.CONFIG to huge)))
    }

    @Test
    fun tailStartsAtAWholeLine() {
        val text = "first line\nsecond line\nthird\n".toByteArray()
        val tail = String(LogBundle.tail(text, 10))
        assertTrue(tail, tail.endsWith("\nthird\n"))
        assertFalse(tail.contains("second"))
        assertEquals("abc\n", String(LogBundle.tail("abc\n".toByteArray(), 100)))
        // Multibyte text is never split inside a character.
        val ru = "журнал один\nжурнал два\n".toByteArray()
        assertTrue(String(LogBundle.tail(ru, 25)).endsWith("журнал два\n"))
    }

    // ------------------------------------------------------------------------------------------------ pending state

    private lateinit var dir: File
    private lateinit var sql: JdbcSql
    private lateinit var store: TelemetryStore

    @Before
    fun setUp() {
        dir = Files.createTempDirectory("logbundle").toFile()
        sql = JdbcSql(File(dir, "telemetry.db"))
        store = TelemetryStore(sql).apply { create() }
    }

    @After
    fun tearDown() {
        sql.close()
        dir.deleteRecursively()
    }

    private fun pending(id: String, t: Long = 1_000L) = LogBundles.Pending(id, "$id.zip", t, 100, "button", pairs)

    @Test
    fun oneBundleWaitsAndANewOneReplacesIt() {
        assertNull(LogBundles.put(store, pending("a")))
        assertEquals("a", LogBundles.pending(store)!!.id)
        val replaced = LogBundles.put(store, pending("b"))
        assertEquals("a", replaced!!.id)
        assertEquals("b", LogBundles.pending(store)!!.id)
        assertEquals(pairs, LogBundles.pending(store)!!.identities)
        // The answer to the replaced one changes nothing: the newer one stays.
        assertFalse(LogBundles.done(store, "a", 2_000L, "K7F2", null))
        assertEquals("b", LogBundles.pending(store)!!.id)
    }

    @Test
    fun theButtonSeesItsOwnAnswer() {
        LogBundles.put(store, pending("a"))
        assertEquals(LogBundles.Outcome.Waiting, LogBundles.outcome(store, "a", since = 500L))
        // Tried before this press (an earlier attempt): still waiting for the new one.
        LogBundles.tried(store, "a", 400L)
        assertEquals(LogBundles.Outcome.Waiting, LogBundles.outcome(store, "a", since = 500L))
        // Tried after the press and kept (507, no answer): "when online".
        LogBundles.tried(store, "a", 600L)
        assertEquals(LogBundles.Outcome.Later, LogBundles.outcome(store, "a", since = 500L))
        assertTrue(LogBundles.done(store, "a", 700L, "K7F2", null))
        assertEquals(LogBundles.Outcome.Sent("K7F2"), LogBundles.outcome(store, "a", since = 500L))
        assertNull(LogBundles.pending(store))
        assertEquals("K7F2", LogBundles.last(store)!!.logId)

        LogBundles.put(store, pending("b"))
        assertTrue(LogBundles.done(store, "b", 800L, null, 429))
        assertEquals(LogBundles.Outcome.Refused(429), LogBundles.outcome(store, "b", since = 750L))
        // Replaced by another bundle before an answer: "when online" (the newer one goes instead).
        LogBundles.put(store, pending("c"))
        LogBundles.put(store, pending("d"))
        assertEquals(LogBundles.Outcome.Later, LogBundles.outcome(store, "c", since = 750L))
        // Replaced while its upload was under way, then accepted: its button still gets the number; the newer one stays.
        assertFalse(LogBundles.done(store, "c", 900L, "K8A1", null))
        assertEquals(LogBundles.Outcome.Sent("K8A1"), LogBundles.outcome(store, "c", since = 750L))
        assertEquals("d", LogBundles.pending(store)!!.id)
    }

    @Test
    fun anAttemptThatStoppedEarlyAnswersTheButton() {
        // Stored at 1000, pressed at 900: an attempt from 1500 to 2000 that never reached step 4 (sync 503, Retry-After).
        LogBundles.put(store, pending("a", t = 1_000L))
        LogBundles.attemptEnded(store, startedAt = 1_500L, now = 2_000L)
        assertEquals(LogBundles.Outcome.Later, LogBundles.outcome(store, "a", since = 900L))
        // A bundle stored while an attempt ran is not that attempt's: its button keeps waiting.
        LogBundles.put(store, pending("b", t = 3_000L))
        LogBundles.attemptEnded(store, startedAt = 2_500L, now = 3_500L)
        assertEquals(LogBundles.Outcome.Waiting, LogBundles.outcome(store, "b", since = 2_900L))
    }

    @Test
    fun aBundleWaitsSevenDaysAtMost() {
        val p = pending("a", t = 10_000_000_000L)
        assertFalse(LogBundles.expired(p, p.t + LogBundles.MAX_AGE_MS))
        assertTrue(LogBundles.expired(p, p.t + LogBundles.MAX_AGE_MS + 1))
        // A clock that went back by more than that.
        assertTrue(LogBundles.expired(p, p.t - LogBundles.MAX_AGE_MS - 1))
        // Expired or file gone: it leaves without an answer, nothing for the screens.
        LogBundles.put(store, p)
        assertTrue(LogBundles.done(store, "a", p.t, null, null))
        assertNull(LogBundles.last(store))
    }

    @Test
    fun theFarewellEndClearsTheBundle() {
        store.reconcile(true, TelemetryProtocol.identitiesJson(pairs).toString(), 1_000L)
        LogBundles.put(store, pending("a"))
        store.reconcile(false, null, 2_000L)
        assertTrue(SenderState.farewellPending(store))
        assertTrue(SenderState.endFarewell(store))
        assertNull(LogBundles.pending(store))
        assertNull(LogBundles.last(store))
    }
}
