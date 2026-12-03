package io.nekohasekai.sagernet.simple.telemetry

import io.nekohasekai.sagernet.simple.CrashMarker
import io.nekohasekai.sagernet.simple.CrashRules
import io.nekohasekai.sagernet.simple.RestoreRules
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.util.Calendar
import java.util.TimeZone

class TelemetryExitsTest {

    private val pkg = "dev.folki.crown"
    private val current = TelemetryExits.Current(vc = 20, core = "8c91ac4c", abi = "x86_64")
    private val redact: (String) -> String = { it.replace(Regex("https?://\\S+"), "<url>") }
    private val throneId = "55fca3a9d2c1e0b4a7f3e1c2d4b5a6f7e8d9c0b1"

    // ------------------------------------------------------------------------------------------------ protobuf

    /** A minimal protobuf writer for reference tombstones (field numbers of AOSP tombstone.proto). */
    private class Pb {
        val out = ByteArrayOutputStream()
        private fun varint(v: Long) {
            var x = v
            while (true) {
                if (x and 0x7fL.inv() == 0L) {
                    out.write(x.toInt()); return
                }
                out.write(((x and 0x7f) or 0x80).toInt())
                x = x ushr 7
            }
        }

        fun int(field: Int, v: Long) = apply { varint((field shl 3).toLong()); varint(v) }
        fun bytes(field: Int, b: ByteArray) = apply { varint(((field shl 3) or 2).toLong()); varint(b.size.toLong()); out.write(b) }
        fun str(field: Int, s: String) = bytes(field, s.toByteArray())
        fun msg(field: Int, m: Pb) = bytes(field, m.out.toByteArray())
        fun fixed64(field: Int, v: Long) = apply {
            varint(((field shl 3) or 1).toLong()); repeat(8) { out.write(((v ushr (8 * it)) and 0xff).toInt()) }
        }
        fun build(): ByteArray = out.toByteArray()
    }

    private fun frame(relPc: Long, function: String, file: String, buildId: String = "") = Pb()
        .int(1, relPc).int(2, relPc + 0x7000_0000L).str(4, function).int(5, 8).str(6, file).also {
            if (buildId.isNotEmpty()) it.str(8, buildId)
        }

    private fun tombstone(tid: Int, signal: Pb, frames: List<Pb>, abort: String = ""): ByteArray {
        val thread = Pb().int(1, tid.toLong()).str(2, "probe")
        frames.forEach { thread.msg(4, it) }
        val other = Pb().int(1, 999).str(2, "other").msg(4, frame(0x10, "other_function", "/system/lib64/libc.so"))
        val t = Pb()
            .int(1, 3) // arch x86_64
            .str(2, "google/sdk/emu:17/fingerprint")
            .int(5, tid.toLong()).int(6, tid.toLong()).int(7, 10123)
            .str(9, "dev.folki.crown:bg")
            .msg(10, signal)
            .msg(16, Pb().int(1, 999).msg(2, other)) // another thread first: only the crashing one counts
            .msg(16, Pb().int(1, tid.toLong()).msg(2, thread))
            .msg(17, Pb().int(1, 0x7000_0000_0000L).int(2, 0x7000_0010_0000L).int(3, 0).str(7, "/system/lib64/libc.so").str(8, "aaaa0000bbbb1111"))
            .msg(17, Pb().int(1, 0x77c5_6c40_0000L).int(2, 0x77c5_6c50_0000L).int(3, 0).str(7, "/data/app/~~x/dev.folki.crown-y/lib/x86_64/libthrone.so").str(8, throneId))
            .msg(17, Pb().int(1, 0x77c5_6c50_0000L).int(2, 0x77c5_6d00_0000L).int(3, 0x100000).str(7, "/data/app/~~x/dev.folki.crown-y/lib/x86_64/libthrone.so").str(8, throneId))
            .fixed64(99, 42) // an unknown field is skipped
            .int(20, 321)
        if (abort.isNotEmpty()) t.str(14, abort)
        return t.build()
    }

    private fun record(
        process: String = "$pkg:bg",
        pid: Int = 4321,
        reason: Int,
        status: Int = 0,
        importance: Int = 125,
        timestamp: Long = 1_800_000_000_000L,
        summary: ProcessSummary? = ProcessSummary(19, "8c91ac4c", ProcessSummary.VPN_CONNECTED, 1_800_000_000_000L - 60_000),
        description: String? = null,
        trace: ByteArray? = null,
    ) = ExitRecord(process, pid, reason, status, importance, timestamp, 2048, 4096, description, summary, { trace })

    // ------------------------------------------------------------------------------------------------ tombstones

    @Test
    fun aGoPanicTombstoneWithItsLogLinesIsAGoPanic() {
        val bytes = tombstone(
            4400, Pb().int(1, 6).str(2, "SIGABRT").int(3, -6).str(4, "SI_TKILL"),
            listOf(frame(0x7b979, "runtime.raise", "/data/app/~~x/dev.folki.crown-y/lib/x86_64/libthrone.so", throneId)),
        )
        val parsed = assertNotNullAndGet(Tombstone.parse(bytes))
        assertTrue(parsed.isGoPanic)
        assertEquals(0x77c5_6c40_0000L, parsed.throneBase)

        val lines = listOf(
            "panic: runtime error: invalid memory address or nil pointer dereference",
            "[signal SIGSEGV: segmentation violation code=0x1 addr=0x0 pc=0x77c56c60b979]",
        )
        val event = assertNotNullAndGet(
            TelemetryExits.eventOf(record(reason = TelemetryExits.REASON_CRASH_NATIVE, status = 6, trace = bytes), "bg", current, lines, redact),
        )
        assertEquals("crash", event.type)
        val f = event.fields
        assertEquals("go_panic", f.getString("kind"))
        assertEquals("runtime error: invalid memory address or nil pointer dereference", f.getString("panic"))
        assertEquals("0x20b979", f.getString("fault_rel_pc"))
        assertEquals(throneId, f.getString("build_id"))
        assertEquals(19, f.getInt("vc")) // the dead process's version, not this one's
        assertEquals("bg", f.getString("exit_process"))
        assertEquals(321, f.getInt("uptime_s"))
        assertFalse(f.has("frames"))
        assertTrue(event.offerReport) // the VPN was connected
    }

    @Test
    fun aGoPanicWithItsOwnValueIsRedactedAndCut() {
        val lines = listOf("panic: seq.Inc: unknown refnum: -2000000000 at https://secret.example/sub?token=1 " + "x".repeat(400))
        val event = assertNotNullAndGet(
            TelemetryExits.eventOf(record(reason = TelemetryExits.REASON_CRASH_NATIVE, status = 6), "bg", current, lines, redact),
        )
        val panic = event.fields.getString("panic")
        assertEquals("go_panic", event.fields.getString("kind"))
        assertFalse("secret" in panic)
        assertTrue(panic.startsWith("seq.Inc: unknown refnum: -2000000000 at <url>"))
        assertEquals(200, panic.length)
        assertFalse(event.fields.has("fault_rel_pc"))
    }

    @Test
    fun aSigsegvTombstoneIsNativeWithFramesOfTheCrashingThread() {
        val frames = (0 until 40).map { frame(0x1000L + it, "f$it", "/system/lib64/libc.so", "abcdef0123456789") }
        val bytes = tombstone(
            4500, Pb().int(1, 11).str(2, "SIGSEGV").int(3, 1).str(4, "SEGV_MAPERR").int(8, 1).int(9, 0x8),
            frames, abort = "abort at https://x.example/y",
        )
        val event = assertNotNullAndGet(
            TelemetryExits.eventOf(record(reason = TelemetryExits.REASON_CRASH_NATIVE, status = 11, trace = bytes), "bg", current, emptyList(), redact),
        )
        val f = event.fields
        assertEquals("native", f.getString("kind"))
        assertEquals("SIGSEGV", f.getString("signal"))
        assertEquals("SEGV_MAPERR", f.getString("code"))
        assertEquals("near_zero", f.getString("fault"))
        assertEquals("abort at <url>", f.getString("abort"))
        val out = f.getJSONArray("frames")
        assertEquals(30, out.length())
        assertEquals("libc.so", out.getJSONObject(0).getString("module"))
        assertEquals("0x1000", out.getJSONObject(0).getString("rel_pc"))
        assertEquals("f0", out.getJSONObject(0).getString("function"))
        assertEquals("abcdef0123456789", out.getJSONObject(0).getString("build_id"))
    }

    @Test
    fun withoutATombstoneANativeCrashKeepsOnlyTheSignal() {
        // API 30: no tombstone; the status is the signal.
        val event = assertNotNullAndGet(
            TelemetryExits.eventOf(record(reason = TelemetryExits.REASON_CRASH_NATIVE, status = 11), "bg", current, emptyList(), redact),
        )
        assertEquals("native", event.fields.getString("kind"))
        assertEquals("SIGSEGV", event.fields.getString("signal"))
        assertFalse(event.fields.has("frames"))
    }

    @Test
    fun garbageIsNotATombstone() {
        assertNull(Tombstone.parse(ByteArray(0)))
        assertNull(Tombstone.parse(byteArrayOf(0x0a, 0x7f, 1, 2))) // a length past the end
        assertNull(Tombstone.parse("not a tombstone at all\n".toByteArray()))
    }

    // ------------------------------------------------------------------------------------------------ ANR

    @Test
    fun anAnrDumpGivesTheMainThreadFramesAndWhatBlocksIt() {
        val dump = """
            ----- pid 4321 at 2026-12-03 10:00:00 -----
            Cmd line: dev.folki.crown

            "main" prio=5 tid=1 Blocked
              | group="main" sCount=1 ucsCount=0 flags=1 obj=0x72a1 self=0xb400
              at io.nekohasekai.sagernet.Foo.bar(Foo.kt:42)
              - waiting to lock <0x0abc> (a java.lang.Object) held by thread 23
              at io.nekohasekai.sagernet.Foo.baz(Native Method)
              native: #00 pc 000000000004e0e8  /apex/com.android.runtime/lib64/bionic/libc.so (syscall+24)

            "DefaultDispatcher-worker-3" prio=5 tid=23 Runnable
              at io.nekohasekai.sagernet.Other.run(Other.kt:7)
        """.trimIndent()
        val event = assertNotNullAndGet(
            TelemetryExits.eventOf(
                record(process = pkg, reason = TelemetryExits.REASON_ANR, description = "Input dispatching timed out (x)", trace = dump.toByteArray()),
                "ui", current, emptyList(), redact,
            ),
        )
        val f = event.fields
        assertEquals("anr", f.getString("kind"))
        assertEquals("input", f.getString("anr_type"))
        assertEquals("Blocked", f.getString("main_state"))
        assertEquals("dispatcher", f.getString("blocked_by"))
        val frames = f.getJSONArray("frames")
        // Java frames only, when there are any.
        assertEquals(2, frames.length())
        assertEquals("io.nekohasekai.sagernet.Foo", frames.getJSONObject(0).getString("class"))
        assertEquals("bar", frames.getJSONObject(0).getString("method"))
        assertEquals(42, frames.getJSONObject(0).getInt("line"))
        assertFalse(frames.getJSONObject(1).has("file"))
        assertFalse(event.offerReport) // the UI's ANR is not a crash of the VPN service
        // A main thread with native frames only keeps them.
        val native = """
            "main" prio=5 tid=1 Native
              native: #00 pc 000000000004e0e8  /apex/com.android.runtime/lib64/bionic/libc.so (syscall+24)
        """.trimIndent()
        val nativeFrames = TelemetryExits.eventOf(
            record(process = pkg, reason = TelemetryExits.REASON_ANR, description = "Input dispatching timed out (x)", trace = native.toByteArray()),
            "ui", current, emptyList(), redact,
        )!!.fields.getJSONArray("frames")
        assertEquals(1, nativeFrames.length())
        assertEquals("libc.so", nativeFrames.getJSONObject(0).getString("module"))
        assertEquals("0x4e0e8", nativeFrames.getJSONObject(0).getString("rel_pc"))
        assertEquals("service", TelemetryExits.anrType("executing service dev.folki.crown/.bg.VpnService"))
        assertEquals("broadcast", TelemetryExits.anrType("Broadcast of Intent { act=x }"))
        assertEquals("other", TelemetryExits.anrType(null))
    }

    // ------------------------------------------------------------------------------------------------ filter

    @Test
    fun whichRecordsBecomeWhichEvents() {
        fun type(process: String, reason: Int, status: Int = 0, importance: Int = 125) =
            TelemetryExits.typeOf(record(process = process, reason = reason, status = status, importance = importance),
                TelemetryExits.processKind(process, pkg)!!)
        val bg = "$pkg:bg"
        val watch = "$pkg:watch"
        assertEquals("crash", type(bg, TelemetryExits.REASON_CRASH_NATIVE, 11))
        assertEquals("crash", type(pkg, TelemetryExits.REASON_CRASH_NATIVE, 6))
        assertEquals("crash", type(pkg, TelemetryExits.REASON_ANR))
        assertEquals("crash", type(bg, TelemetryExits.REASON_EXIT_SELF, 2)) // go_fatal
        assertNull(type(pkg, TelemetryExits.REASON_EXIT_SELF, 2)) // only :bg runs the core
        assertNull(type(bg, TelemetryExits.REASON_EXIT_SELF, 0))
        assertNull(type(bg, TelemetryExits.REASON_CRASH)) // the handler wrote it
        for (r in listOf(TelemetryExits.REASON_USER_REQUESTED, TelemetryExits.REASON_USER_STOPPED,
            TelemetryExits.REASON_PACKAGE_UPDATED, TelemetryExits.REASON_PACKAGE_STATE_CHANGE, TelemetryExits.REASON_PERMISSION_CHANGE)) {
            assertNull("reason $r", type(bg, r))
        }
        assertEquals("process_death", type(bg, TelemetryExits.REASON_LOW_MEMORY, importance = 125))
        assertEquals("process_death", type(watch, TelemetryExits.REASON_SIGNALED, 9, importance = 230))
        assertNull(type(bg, TelemetryExits.REASON_LOW_MEMORY, importance = 300)) // below perceptible
        assertNull(type(pkg, TelemetryExits.REASON_LOW_MEMORY, importance = 100)) // the UI killed in the background
        assertNull(TelemetryExits.processKind("$pkg:phoenix", pkg))

        val death = assertNotNullAndGet(TelemetryExits.eventOf(
            record(reason = TelemetryExits.REASON_OTHER, importance = 125, description = "MemoryLimiter:AnonSwap at https://a.example"),
            "bg", current, emptyList(), redact,
        ))
        assertEquals("process_death", death.type)
        assertEquals("memory_limiter", death.fields.getString("reason"))
        assertEquals(4, death.fields.getInt("rss_mb"))
        assertEquals(2, death.fields.getInt("pss_mb"))
        assertEquals("MemoryLimiter:AnonSwap at <url>", death.fields.getString("description"))
        assertFalse(death.offerReport)

        val fatal = assertNotNullAndGet(TelemetryExits.eventOf(
            record(reason = TelemetryExits.REASON_EXIT_SELF, status = 2), "bg", current,
            listOf("fatal error: concurrent map writes"), redact,
        ))
        assertEquals("go_fatal", fatal.fields.getString("kind"))
        assertEquals("fatal error: concurrent map writes", fatal.fields.getString("panic"))
    }

    @Test
    fun theReportIsOfferedOnlyForACrashOfBgWithTheVpnOn() {
        val stopped = ProcessSummary(19, "c", ProcessSummary.VPN_STOPPED, 1)
        assertFalse(TelemetryExits.eventOf(record(reason = TelemetryExits.REASON_CRASH_NATIVE, status = 11, summary = stopped), "bg", current, emptyList(), redact)!!.offerReport)
        assertFalse(TelemetryExits.eventOf(record(reason = TelemetryExits.REASON_CRASH_NATIVE, status = 11, summary = null), "bg", current, emptyList(), redact)!!.offerReport)
        assertTrue(TelemetryExits.eventOf(record(reason = TelemetryExits.REASON_CRASH_NATIVE, status = 11,
            summary = stopped.copy(vpn = ProcessSummary.VPN_STARTING)), "bg", current, emptyList(), redact)!!.offerReport)
    }

    // ------------------------------------------------------------------------------------------------ id, mark

    @Test
    fun theIdIsAHashOfProcessPidAndTime() {
        val a = TelemetryExits.exitId("bg", 4321, 1_800_000_000_000L)
        assertEquals(a, TelemetryExits.exitId("bg", 4321, 1_800_000_000_000L)) // UI and :bg agree
        assertTrue(Regex("[0-9a-f]{32}").matches(a))
        assertNotEquals(a, TelemetryExits.exitId("ui", 4321, 1_800_000_000_000L))
        assertNotEquals(a, TelemetryExits.exitId("bg", 4322, 1_800_000_000_000L))
        assertNotEquals(a, TelemetryExits.exitId("bg", 4321, 1_800_000_000_001L))
        // The event is keyed by the start of the dead process (its summary), so two records of one death share it;
        // without a summary, by the time of death.
        val event = TelemetryExits.eventOf(record(reason = TelemetryExits.REASON_CRASH_NATIVE, status = 11), "bg", current, emptyList(), redact)!!
        assertEquals(TelemetryExits.exitId("bg", 4321, 1_800_000_000_000L - 60_000), event.id)
        val bare = TelemetryExits.eventOf(record(reason = TelemetryExits.REASON_CRASH_NATIVE, status = 11, summary = null), "bg", current, emptyList(), redact)!!
        assertEquals(a, bare.id)
    }

    @Test
    fun theMarkReadsEachRecordOnce() {
        val now = 1_000_000L
        // No mark: nothing before the reader counts.
        val first = TelemetryExits.select(listOf(10L, 500_000L), null, now)
        assertEquals(emptyList<Int>(), first.indices)
        assertEquals(now - TelemetryExits.MIN_AGE_MS, first.mark)
        // Newer than the mark and old enough, oldest first; a record of the last 5 s waits.
        val times = listOf(now - 1_000, 990_000L, 980_000L, 900_000L)
        val second = TelemetryExits.select(times, 950_000L, now)
        assertEquals(listOf(2, 1), second.indices)
        assertEquals(990_000L, second.mark)
        // The second reader (the other process) finds nothing left.
        assertEquals(emptyList<Int>(), TelemetryExits.select(times, second.mark, now).indices)
        // Later, the young one is read.
        assertEquals(listOf(0), TelemetryExits.select(times, second.mark, now + 10_000).indices)
        // A mark from a clock far ahead is replaced.
        assertEquals(now - TelemetryExits.MIN_AGE_MS, TelemetryExits.select(times, now + 2 * 86_400_000L, now).mark)
    }

    @Test
    fun theSummaryFitsAndRoundTrips() {
        val s = ProcessSummary(1234567, "8c91ac4c", ProcessSummary.VPN_CONNECTED, 1_800_000_000_000L)
        val bytes = s.encode()
        assertTrue(bytes.size <= 128)
        assertEquals(s, ProcessSummary.decode(bytes))
        assertNull(ProcessSummary.decode("garbage".toByteArray()))
        assertNull(ProcessSummary.decode(null))
    }

    // ------------------------------------------------------------------------------------------------ Java

    @Test
    fun aJavaCrashCarriesClassesAndFramesButNoMessage() {
        val root = IllegalArgumentException("root https://secret.example/sub")
        val middle = RuntimeException("middle", root)
        val deep = (1..5).fold<Int, Throwable>(middle) { acc, i -> IllegalStateException("level $i", acc) }
        deep.stackTrace = Array(50) { StackTraceElement("a.B$it", "m$it", "B.kt", it) }
        val f = TelemetryExits.javaCrashFields(deep, "main", isMain = true)
        val text = f.toString()
        assertFalse("secret" in text)
        assertFalse("level" in text)
        assertEquals("java", f.getString("kind"))
        assertEquals(IllegalStateException::class.java.name, f.getString("exception"))
        assertEquals("main", f.getString("thread"))
        assertEquals(30, f.getJSONArray("frames").length())
        assertEquals("a.B0", f.getJSONArray("frames").getJSONObject(0).getString("class"))
        val causes = f.getJSONArray("causes")
        assertEquals(3, causes.length())
        assertTrue(causes.getJSONObject(0).getJSONArray("frames").length() <= 10)
        assertEquals("binder", TelemetryExits.threadCategory("binder:4321_2", false))
        assertEquals("dispatcher", TelemetryExits.threadCategory("DefaultDispatcher-worker-1", false))
        assertEquals("other", TelemetryExits.threadCategory("crown-telemetry", false))
        // A cause cycle ends.
        val a = RuntimeException("a")
        val b = RuntimeException("b", a)
        a.initCause(b)
        assertEquals(1, TelemetryExits.javaCrashFields(b, "x", false).getJSONArray("causes").length())
    }

    // ------------------------------------------------------------------------------------------------ logcat, API 24-29

    @Test
    fun theDeadPidsGoAndLibcLinesAreFound() {
        val output = """
            12-03 10:15:41.000  4321  4321 I Crown   : started
            12-03 10:15:42.123  4321  4400 E Go      : panic: seq.Inc: unknown refnum: -2000000000
            12-03 10:15:42.124  9999  9999 E Go      : panic: another process
            12-03 10:15:42.200  4321  4400 F libc    : Fatal signal 6 (SIGABRT), code -6 (SI_TKILL) in tid 4400 (x), pid 4321 (y)
            garbage
        """.trimIndent()
        val lines = TelemetryExits.deathLines(output, 4321)
        assertEquals(listOf("Go", "libc"), lines.map { it.tag })
        assertEquals("panic: seq.Inc: unknown refnum: -2000000000", lines[0].message)

        val utc = Calendar.getInstance(TimeZone.getTimeZone("UTC"))
        val now = utc.apply { clear(); set(2026, 11, 3, 12, 0, 0) }.timeInMillis
        val previous = ProcessSummary(19, "8c91ac4c", ProcessSummary.VPN_CONNECTED, now - 3_600_000)
        val event = assertNotNullAndGet(TelemetryExits.legacyCrash(4321, previous, lines, now, current, redact, utc))
        assertEquals("go_panic", event.fields.getString("kind"))
        assertEquals(19, event.fields.getInt("vc"))
        assertEquals(TelemetryExits.exitId("bg", 4321, previous.startWall), event.id)
        assertTrue(event.offerReport)
        val expected = Calendar.getInstance(TimeZone.getTimeZone("UTC")).apply { clear(); set(2026, 11, 3, 10, 15, 42) }.timeInMillis + 200
        assertEquals(expected, event.fields.getLong("exit_t"))

        val native = TelemetryExits.legacyCrash(4321, previous, lines.filter { it.tag == "libc" }, now, current, redact, utc)!!
        assertEquals("native", native.fields.getString("kind"))
        assertEquals("SIGABRT", native.fields.getString("signal"))
        assertEquals("SI_TKILL", native.fields.getString("code"))
        assertNull(TelemetryExits.legacyCrash(4321, previous, TelemetryExits.deathLines("12-03 10:15:41.000  4321  4321 I Go : hello", 4321), now, current, redact, utc))
        // A line of late December read in January belongs to the last year.
        val january = Calendar.getInstance(TimeZone.getTimeZone("UTC")).apply { clear(); set(2027, 0, 2, 0, 0, 0) }.timeInMillis
        val december = TelemetryExits.wallOf(lines[0], january, utc)
        assertTrue(december < january && january - december < 40L * 86_400_000)
    }

    // ------------------------------------------------------------------------------------------------ neighbours

    @Test
    fun theCrashMarkerKeepsTheEventIdAndReadsOldMarkers() {
        val bg = "$pkg:bg"
        val id = "0123456789abcdef0123456789abcdef"
        val marker = CrashMarker(bg, 1234L, "native SIGSEGV", 0, id)
        assertEquals(marker, CrashRules.decode(CrashRules.encode(marker)))
        // A marker of the previous build (five lines) still reads, without an id.
        assertEquals(CrashMarker(bg, 12L, "X", 0, null), CrashRules.decode("1\n$bg\n12\nX\n0"))
        assertNull(CrashRules.decode("1\n$bg\n12\nX\n0\nnot-an-id")!!.id)
    }

    @Test
    fun theRestoreTriggerComesFromTheIntent() {
        assertEquals("system_restart", RestoreRules.triggerOf(nullIntent = true, extra = null))
        assertEquals("periodic_check", RestoreRules.triggerOf(false, "periodic_check"))
        assertEquals("watchdog", RestoreRules.triggerOf(false, "watchdog"))
        assertEquals("watchdog", RestoreRules.triggerOf(false, null))
        assertEquals("watchdog", RestoreRules.triggerOf(false, "bogus"))
        assertEquals(2, RestoreRules.recent(listOf(1_000L, 500_000L, 600_000L, 700_000L), 1_100_000L))
    }

    private fun <T> assertNotNullAndGet(value: T?): T {
        assertNotNull(value)
        return value!!
    }

    @Suppress("unused")
    private fun json(text: String) = JSONObject(text)
}
