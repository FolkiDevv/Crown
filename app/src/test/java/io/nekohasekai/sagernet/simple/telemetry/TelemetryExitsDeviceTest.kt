package io.nekohasekai.sagernet.simple.telemetry

import io.nekohasekai.sagernet.simple.CrashMarker
import io.nekohasekai.sagernet.simple.CrashRules
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The stability rules on inputs taken from the Android 17 emulator (C3 `before` phase, cut to the fields the parser
 * reads, install paths replaced): `segv-bg.tombstone.pb` is a real `kill -SEGV` of `:bg` (SIGSEGV, SI_TKILL, one frame
 * in libthrone.so without a function name); `abrt-bg-synthetic.tombstone.pb` is the same with the signal set to
 * SIGABRT, the shape of a Go panic (research #76); the ANR files are the main threads of two real ANR dumps.
 */
class TelemetryExitsDeviceTest {

    private val pkg = "dev.folki.crown.debug"
    private val current = TelemetryExits.Current(vc = 20, core = "8c91ac4c", abi = "x86_64")
    private val redact: (String) -> String = { it }
    private val throneBuildId = "55fca3a954a41052f749509004ff004184c3b34f"
    private val summary = ProcessSummary(19, "8c91ac4c", ProcessSummary.VPN_CONNECTED, 1_800_000_000_000L - 60_000)

    private fun resource(name: String): ByteArray =
        assertNotNullAndGet(javaClass.getResourceAsStream("/telemetry/$name")).use { it.readBytes() }

    private fun record(
        reason: Int,
        status: Int = 0,
        importance: Int = 100,
        process: String = "$pkg:bg",
        description: String? = null,
        summary: ProcessSummary? = this.summary,
        timestamp: Long = 1_800_000_000_000L,
        trace: ByteArray? = null,
    ) = ExitRecord(process, 22042, reason, status, importance, timestamp, 0, 0, description, summary, { trace })

    @Test
    fun aRealKillSegvIsNativeNotAGoPanic() {
        val bytes = resource("segv-bg.tombstone.pb")
        val tombstone = assertNotNullAndGet(Tombstone.parse(bytes))
        assertEquals(11, tombstone.signalNumber)
        assertEquals("SI_TKILL", tombstone.codeName)
        assertEquals(1, tombstone.frames.size)
        assertEquals("libthrone.so", tombstone.frames[0].module)
        assertEquals("", tombstone.frames[0].function) // no .symtab in the shipped core
        assertFalse(tombstone.isGoPanic)

        // Even with a panic line in logcat (another death of the pid would be needed for that): SIGSEGV is no panic.
        val event = assertNotNullAndGet(TelemetryExits.eventOf(
            record(TelemetryExits.REASON_CRASH_NATIVE, status = 11, trace = bytes), "bg", current, listOf("panic: x"), redact,
        ))
        val f = event.fields
        assertEquals("native", f.getString("kind"))
        assertEquals("SIGSEGV", f.getString("signal"))
        assertEquals("SI_TKILL", f.getString("code"))
        val frame = f.getJSONArray("frames").getJSONObject(0)
        assertEquals("libthrone.so", frame.getString("module"))
        assertEquals("0x26e2b41", frame.getString("rel_pc"))
        assertEquals(throneBuildId, frame.getString("build_id"))
        assertFalse(frame.has("function"))
        assertEquals(19, f.getInt("vc"))
        assertTrue(event.offerReport)
    }

    @Test
    fun theSameTombstoneWithSigabrtIsAGoPanic() {
        val bytes = resource("abrt-bg-synthetic.tombstone.pb")
        assertTrue(assertNotNullAndGet(Tombstone.parse(bytes)).isGoPanic)
        // Without the logcat line (rotated away): still go_panic, the build id of the core, no panic text.
        val event = assertNotNullAndGet(TelemetryExits.eventOf(
            record(TelemetryExits.REASON_CRASH_NATIVE, status = 6, trace = bytes), "bg", current, emptyList(), redact,
        ))
        assertEquals("go_panic", event.fields.getString("kind"))
        assertEquals(throneBuildId, event.fields.getString("build_id"))
        assertFalse(event.fields.has("panic"))
        assertFalse(event.fields.has("fault_rel_pc"))
        // With the line: its text.
        val withLine = TelemetryExits.eventOf(
            record(TelemetryExits.REASON_CRASH_NATIVE, status = 6, trace = bytes), "bg", current,
            listOf("panic: seq.Inc: unknown refnum: -2000000000"), redact,
        )!!
        assertEquals("seq.Inc: unknown refnum: -2000000000", withLine.fields.getString("panic"))
        // A runtime error: `pc=` of the signal line minus the core's base, on the same basis as the frame's rel_pc
        // (the real frame: pc 0x77b58333fb41, rel_pc 0x26e2b41).
        val runtime = TelemetryExits.eventOf(
            record(TelemetryExits.REASON_CRASH_NATIVE, status = 6, trace = bytes), "bg", current,
            listOf(
                "panic: runtime error: invalid memory address or nil pointer dereference",
                "[signal SIGSEGV: segmentation violation code=0x1 addr=0x0 pc=0x77b58333fb41]",
            ),
            redact,
        )!!
        assertEquals("0x26e2b41", runtime.fields.getString("fault_rel_pc"))
        assertEquals("runtime error: invalid memory address or nil pointer dereference", runtime.fields.getString("panic"))
    }

    @Test
    fun aRealInputAnrOfTheUi() {
        val event = assertNotNullAndGet(TelemetryExits.eventOf(
            record(
                TelemetryExits.REASON_ANR, process = pkg, importance = 100,
                description = "user request after error: Input dispatching timed out (48617b3 x is not responding.)",
                trace = resource("anr-ui-input.main.txt"),
            ),
            "ui", current, emptyList(), redact,
        ))
        val f = event.fields
        assertEquals("anr", f.getString("kind"))
        assertEquals("input", f.getString("anr_type"))
        assertEquals("Runnable", f.getString("main_state"))
        val frames = f.getJSONArray("frames")
        assertEquals(30, frames.length())
        assertEquals("androidx.compose.ui.input.pointer.PointerInputChangeEventProducer", frames.getJSONObject(0).getString("class"))
        assertEquals("produce", frames.getJSONObject(0).getString("method"))
        assertEquals(196, frames.getJSONObject(0).getInt("line"))
        assertFalse(event.offerReport)
    }

    @Test
    fun aRealStartupAnrOfBgAtImportance400IsKept() {
        val description = "[BIND APPLICATION ANR] bg anr: Process ProcessRecord{618c4 26293:$pkg:bg/u0a257} failed to complete startup"
        val r = record(
            TelemetryExits.REASON_ANR, importance = 400, description = description, summary = null,
            trace = resource("anr-bg-bind-application.main.txt"),
        )
        assertEquals("crash", TelemetryExits.typeOf(r, "bg"))
        val event = assertNotNullAndGet(TelemetryExits.eventOf(r, "bg", current, emptyList(), redact))
        val f = event.fields
        assertEquals("anr", f.getString("kind"))
        assertEquals("other", f.getString("anr_type"))
        // Died before its summary was set: this build's versions.
        assertEquals(20, f.getInt("vc"))
        assertEquals("8c91ac4c", f.getString("core"))
        // Java frames only (the native ones above them are ART dumping the stack).
        val first = f.getJSONArray("frames").getJSONObject(0)
        assertEquals("java.lang.Class", first.getString("class"))
        assertEquals("newInstance", first.getString("method"))
        assertFalse(first.has("file"))
        assertFalse(event.offerReport) // no summary: the VPN state is unknown
    }

    @Test
    fun theAppsOwnExitsAreNoProcessDeath() {
        val self = summary.copy(selfExit = true)
        assertNull(TelemetryExits.typeOf(record(TelemetryExits.REASON_SIGNALED, 9, importance = 125, summary = self), "bg"))
        assertNull(TelemetryExits.typeOf(record(TelemetryExits.REASON_SIGNALED, 9, importance = 100, summary = self, process = "$pkg:watch"), "watch"))
        assertEquals("process_death", TelemetryExits.typeOf(record(TelemetryExits.REASON_SIGNALED, 9, importance = 125), "bg"))
        // A crash or an ANR is still one, whatever came before.
        assertEquals("crash", TelemetryExits.typeOf(record(TelemetryExits.REASON_CRASH_NATIVE, 11, summary = self), "bg"))
        val bytes = self.encode()
        assertTrue(bytes.size <= 128)
        assertEquals(self, ProcessSummary.decode(bytes))
        assertFalse(ProcessSummary.decode(summary.encode())!!.selfExit)
    }

    @Test
    fun twoRecordsOfOneDeathShareTheId() {
        // The "keeps stopping" dialog: REASON_CRASH at the crash, again at "Close app" 50 s later; neither is an event.
        val first = record(TelemetryExits.REASON_CRASH, importance = 100, timestamp = 1_800_000_000_000L)
        val second = record(TelemetryExits.REASON_CRASH, importance = 125, timestamp = 1_800_000_049_788L)
        assertNull(TelemetryExits.typeOf(first, "bg"))
        assertNull(TelemetryExits.typeOf(second, "bg"))
        assertEquals(TelemetryExits.exitId("bg", first), TelemetryExits.exitId("bg", second))
    }

    @Test
    fun theSecondRecordWithoutASummaryGetsTheFirstOnesId() {
        // Probe, pid 14348 (`:bg`, "keeps stopping", then "Close app"): the first record has a summary, the second,
        // 15 s later, has none. The list comes newest first.
        val start = 1_796_278_189_000L
        fun real(reason: Int, timestamp: Long, rssKb: Long, summary: ProcessSummary?, pid: Int = 14348) = ExitRecord(
            "$pkg:bg", pid, reason, 0, 100, timestamp, 0, rssKb, "crash", summary, { null },
        )
        val withSummary = ProcessSummary(20, "8c91ac4c", ProcessSummary.VPN_CONNECTED, start)
        for (reason in listOf(TelemetryExits.REASON_CRASH, TelemetryExits.REASON_CRASH_NATIVE, TelemetryExits.REASON_ANR)) {
            val first = real(reason, 1_796_278_290_244L, 0, withSummary)
            val second = real(reason, 1_796_278_305_639L, 275_396, null)
            val other = real(reason, 1_796_278_268_095L, 0, withSummary.copy(startWall = start - 100_000), pid = 13707)
            val history = listOf(second, first, other)
            val id = TelemetryExits.exitId("bg", first, listOf(first)) // read before the second record existed
            assertEquals(id, TelemetryExits.exitId("bg", first, history))
            assertEquals(id, TelemetryExits.exitId("bg", second, history))
            assertTrue(id != TelemetryExits.exitId("bg", other, history))
            // Read alone, the second would get another id: the pairing is what keeps it one event.
            assertTrue(id != TelemetryExits.exitId("bg", second))
            if (reason == TelemetryExits.REASON_CRASH) continue
            // Its event also takes the versions and the VPN state from the first record.
            val event = assertNotNullAndGet(TelemetryExits.eventOf(second, "bg", current, emptyList(), redact, null, history))
            assertEquals(id, event.id)
            assertEquals(20, event.fields.getInt("vc"))
            assertEquals("connected", event.fields.getString("vpn_state"))
        }
        // No summary on either: keyed by the earlier time, the same from both.
        val a = real(TelemetryExits.REASON_ANR, 1_796_278_290_244L, 0, null)
        val b = real(TelemetryExits.REASON_ANR, 1_796_278_305_639L, 0, null)
        assertEquals(TelemetryExits.exitId("bg", a, listOf(a)), TelemetryExits.exitId("bg", b, listOf(b, a)))
    }

    @Test
    fun aPidUsedAgainIsAnotherDeath() {
        val t = 1_796_278_290_244L
        fun rec(reason: Int, timestamp: Long, summary: ProcessSummary?, importance: Int = 100) = ExitRecord(
            "$pkg:bg", 14348, reason, 0, importance, timestamp, 0, 0, null, summary, { null },
        )
        val old = rec(TelemetryExits.REASON_CRASH_NATIVE, t, ProcessSummary(19, "8c91ac4c", ProcessSummary.VPN_CONNECTED, t - 100_000))
        // Days later the same pid dies of a startup ANR before its summary was set.
        val later = rec(TelemetryExits.REASON_ANR, t + 3 * 86_400_000L, null, importance = 400)
        val history = listOf(later, old)
        assertTrue(TelemetryExits.exitId("bg", later, history) != TelemetryExits.exitId("bg", old, listOf(old)))
        assertEquals(TelemetryExits.exitId("bg", later), TelemetryExits.exitId("bg", later, history))
        val event = assertNotNullAndGet(TelemetryExits.eventOf(later, "bg", current, emptyList(), redact, null, history))
        assertEquals(20, event.fields.getInt("vc")) // not the old death's 19
        assertFalse(event.fields.has("vpn_state"))
        // Two deaths of one pid close together, each with its own summary: each keeps its own.
        val a = rec(TelemetryExits.REASON_CRASH_NATIVE, t, ProcessSummary(20, "8c91ac4c", ProcessSummary.VPN_CONNECTED, t - 50_000))
        val b = rec(TelemetryExits.REASON_CRASH_NATIVE, t + 60_000, ProcessSummary(20, "8c91ac4c", ProcessSummary.VPN_CONNECTED, t + 5_000))
        assertTrue(TelemetryExits.exitId("bg", a, listOf(b, a)) != TelemetryExits.exitId("bg", b, listOf(b, a)))
        // A record without a summary never takes the one of a process started after it died.
        val bare = rec(TelemetryExits.REASON_CRASH_NATIVE, t, null)
        assertEquals(TelemetryExits.exitId("bg", bare), TelemetryExits.exitId("bg", bare, listOf(b, bare)))
    }

    @Test
    fun theSecondRecordOfASelfEndedProcessIsNoDeath() {
        val t = 1_796_278_290_244L
        val self = ProcessSummary(20, "8c91ac4c", ProcessSummary.VPN_CONNECTED, t - 60_000, selfExit = true)
        val first = ExitRecord("$pkg:bg", 15274, TelemetryExits.REASON_CRASH, 0, 100, t, summary = self)
        val second = ExitRecord("$pkg:bg", 15274, TelemetryExits.REASON_SIGNALED, 9, 125, t + 15_000, summary = null)
        assertEquals("process_death", TelemetryExits.typeOf(second, "bg"))
        assertNull(TelemetryExits.typeOf(second, "bg", listOf(second, first)))
    }

    @Test
    fun aDeathHandledInAnEarlierReadIsNotHandledAgain() {
        // The first record was read and sent (or telemetry was off); its second record comes up in a later read.
        val t = 1_796_278_290_244L
        val summary = ProcessSummary(20, "8c91ac4c", ProcessSummary.VPN_CONNECTED, t - 60_000)
        val first = ExitRecord("$pkg:bg", 14348, TelemetryExits.REASON_CRASH_NATIVE, 6, 100, t, summary = summary)
        val second = ExitRecord("$pkg:bg", 14348, TelemetryExits.REASON_CRASH_NATIVE, 6, 125, t + 15_000)
        val history = listOf(second, first)
        val kinds = listOf("bg", "bg")
        val firstRead = TelemetryExits.newDeaths(listOf(0), listOf(first), listOf("bg"), emptyList())
        assertEquals(1, firstRead.size)
        assertTrue(TelemetryExits.newDeaths(listOf(0), history, kinds, firstRead.keys).isEmpty())
        // Both in one read: one death.
        assertEquals(1, TelemetryExits.newDeaths(listOf(0, 1), history, kinds, emptyList()).size)
        // A record that makes no event, or of another process, is no death to handle.
        val ui = ExitRecord(pkg, 1, TelemetryExits.REASON_USER_REQUESTED, 0, 400, t)
        assertTrue(TelemetryExits.newDeaths(listOf(0, 1), listOf(ui, ui), listOf("ui", null), emptyList()).isEmpty())
    }

    @Test
    fun theBgFileKeepsEveryUnreadBg() {
        val a = 101 to ProcessSummary(20, "8c91ac4c", ProcessSummary.VPN_CONNECTED, 1_000L)
        val b = 102 to ProcessSummary(20, "8c91ac4c", ProcessSummary.VPN_RESTARTING, 2_000L, selfExit = true)
        val c = 103 to ProcessSummary(20, "8c91ac4c", ProcessSummary.VPN_STOPPED, 3_000L)
        assertEquals(listOf(a, b, c), ProcessSummary.decodeBgFile(ProcessSummary.encodeBgFile(listOf(a, b, c))))
        // The one-entry file of an earlier build ("pid\nsummary") and garbage give nothing.
        val oldFile = "101\n" + a.second.encode().toString(Charsets.US_ASCII)
        assertTrue(ProcessSummary.decodeBgFile(oldFile).isEmpty())
        assertTrue(ProcessSummary.decodeBgFile("x y\n\n").isEmpty())
    }

    @Test
    fun aLogcatTimeOnADstDayIsTheWallTime() {
        val berlin = java.util.Calendar.getInstance(java.util.TimeZone.getTimeZone("Europe/Berlin"))
        // 2026-03-29: clocks go from 02:00 to 03:00; 03:30 local is 01:30 UTC.
        val line = LogLine(4321, "Go", "panic: x", 3, 29, (3 * 3600 + 30 * 60) * 1000L)
        val now = java.time.Instant.parse("2026-06-01T00:00:00Z").toEpochMilli()
        assertEquals(java.time.Instant.parse("2026-03-29T01:30:00Z").toEpochMilli(), TelemetryExits.wallOf(line, now, berlin))
    }

    @Test
    fun dataUnavailableKeepsTheClassOfTheFailedOpen() {
        val failure = IllegalStateException("database at /data/x", RuntimeException("inner"))
        assertEquals(IllegalStateException::class.java.name, TelemetryExits.dataUnavailableFields(failure).getString("exception"))
        assertFalse(TelemetryExits.dataUnavailableFields(failure).toString().contains("/data/x"))
        assertFalse(TelemetryExits.dataUnavailableFields(null).has("exception"))
    }

    @Test
    fun aLateExitRecordKeepsANewerPendingReport() {
        val bg = "$pkg:bg"
        assertTrue(CrashRules.keepsPending(CrashMarker(bg, 2_000L, "java.lang.X", 0), 1_000L))
        assertFalse(CrashRules.keepsPending(CrashMarker(bg, 500L, "java.lang.X", 0), 1_000L))
        assertFalse(CrashRules.keepsPending(null, 1_000L))
    }

    private fun <T> assertNotNullAndGet(value: T?): T {
        assertNotNull(value)
        return value!!
    }
}
