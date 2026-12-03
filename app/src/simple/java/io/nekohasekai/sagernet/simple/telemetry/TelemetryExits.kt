package io.nekohasekai.sagernet.simple.telemetry

import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest
import java.util.Calendar

/**
 * One exit record of a process of the app, as `ApplicationExitInfo` gives it (API 30+), or as the next `:bg` puts it
 * together from logcat on API 24-29. [trace] reads the tombstone / ANR dump on demand (it is large).
 */
class ExitRecord(
    val processName: String,
    val pid: Int,
    val reason: Int,
    val status: Int,
    val importance: Int,
    /** Wall time of the death, ms. */
    val timestamp: Long,
    val pssKb: Long = 0,
    val rssKb: Long = 0,
    val description: String? = null,
    val summary: ProcessSummary? = null,
    val trace: () -> ByteArray? = { null },
)

/**
 * What a process wrote with `setProcessStateSummary` (at most 128 bytes): versions, VPN state, start time, and
 * [selfExit] once the process ends itself (a handled crash, the database gate): its death is then no `process_death`.
 */
data class ProcessSummary(
    val vc: Long,
    val core: String,
    val vpn: String,
    val startWall: Long,
    val selfExit: Boolean = false,
) {

    fun encode(): ByteArray = listOf(
        VERSION, vc.toString(), core.take(16), vpn.take(16), startWall.toString(), if (selfExit) SELF_EXIT else "",
    ).joinToString(";") { it.replace(";", "") }.toByteArray(Charsets.US_ASCII).let { it.copyOf(minOf(it.size, 128)) }

    /** The VPN was on, or being brought up, when the process died: a crash of `:bg` is offered for a report. */
    val vpnOn: Boolean get() = vpn == VPN_CONNECTED || vpn == VPN_STARTING || vpn == VPN_RESTARTING

    companion object {
        private const val VERSION = "c1"
        private const val SELF_EXIT = "x"
        const val VPN_CONNECTED = "connected"
        const val VPN_STARTING = "starting"
        const val VPN_RESTARTING = "restarting"
        const val VPN_STOPPED = "stopped"

        @JvmStatic
        fun decode(bytes: ByteArray?): ProcessSummary? {
            val parts = bytes?.toString(Charsets.US_ASCII)?.split(';') ?: return null
            if (parts.size < 5 || parts[0] != VERSION) return null
            val vc = parts[1].toLongOrNull() ?: return null
            return ProcessSummary(vc, parts[2], parts[3], parts[4].toLongOrNull() ?: 0L, parts.getOrNull(5) == SELF_EXIT)
        }

        /** The `:bg` pid file: one `pid summary` line per `:bg` not read yet, this one last. */
        @JvmStatic
        fun encodeBgFile(entries: List<Pair<Int, ProcessSummary>>): String =
            entries.joinToString("\n") { (pid, summary) -> "$pid ${summary.encode().toString(Charsets.US_ASCII)}" }

        /** The entries of [encodeBgFile]'s text; lines that do not parse are skipped. */
        @JvmStatic
        fun decodeBgFile(text: String): List<Pair<Int, ProcessSummary>> = text.lineSequence().mapNotNull { line ->
            val pid = line.substringBefore(' ').trim().toIntOrNull() ?: return@mapNotNull null
            decode(line.substringAfter(' ', "").toByteArray(Charsets.US_ASCII))?.let { pid to it }
        }.toList()
    }
}

/** One line of `logcat -v threadtime`. */
data class LogLine(val pid: Int, val tag: String, val message: String, val month: Int, val day: Int, val timeOfDayMs: Long)

/** An event made from an exit record, plus what the reading process does besides queueing it. */
class ExitEvent(
    val id: String,
    val type: String,
    val fields: JSONObject,
    /** A crash of `:bg` while the VPN was on: the reader leaves a crash marker for the report (CrashReport). */
    val offerReport: Boolean,
    /** Short label of the crash for the marker and the log. */
    val label: String,
)

/**
 * The pure rules of the stability events (spec «События стабильности», design D8, R1, R12): which exit records become
 * which events, with which fields; the Java crash fields; logcat and ANR dump parsing. JVM unit tests cover them.
 */
object TelemetryExits {

    // ApplicationExitInfo.REASON_* (API 30): constants copied so the rules run on the JVM.
    const val REASON_UNKNOWN = 0
    const val REASON_EXIT_SELF = 1
    const val REASON_SIGNALED = 2
    const val REASON_LOW_MEMORY = 3
    const val REASON_CRASH = 4
    const val REASON_CRASH_NATIVE = 5
    const val REASON_ANR = 6
    const val REASON_PERMISSION_CHANGE = 8
    const val REASON_EXCESSIVE_RESOURCE_USAGE = 9
    const val REASON_USER_REQUESTED = 10
    const val REASON_USER_STOPPED = 11
    const val REASON_OTHER = 13
    const val REASON_FREEZER = 14
    const val REASON_PACKAGE_STATE_CHANGE = 15
    const val REASON_PACKAGE_UPDATED = 16

    /** `RunningAppProcessInfo.IMPORTANCE_PERCEPTIBLE`: a smaller value is more important. */
    const val IMPORTANCE_PERCEPTIBLE = 230

    /** A record younger than this may still lack its signal and tombstone: it waits for the next start. */
    const val MIN_AGE_MS = 10_000L

    const val MAX_FRAMES = 30
    const val MAX_CAUSES = 3
    const val MAX_CAUSE_FRAMES = 10

    /** At most this many lines of the dead `:bg` go into `core.log`. */
    const val MAX_LOG_LINES = 60

    // ------------------------------------------------------------------------------------------------ records

    /** `ui`, `bg`, `watch`, or null for a process telemetry does not know (`:phoenix`). */
    @JvmStatic
    fun processKind(processName: String, packageName: String): String? = when {
        processName == packageName -> "ui"
        processName == "$packageName:bg" -> "bg"
        processName == "$packageName:watch" -> "watch"
        else -> null
    }

    /**
     * The id of an event made from an exit record (spec «Конверт пакета и события»): a hash of (process, pid, time of
     * death), 128 bits in hex like a random id, so the UI and `:bg` reading the same record queue it once.
     */
    @JvmStatic
    fun exitId(kind: String, pid: Int, timestamp: Long): String {
        val digest = MessageDigest.getInstance("SHA-256").digest("crown-exit:$kind:$pid:$timestamp".toByteArray())
        return digest.copyOf(16).joinToString("") { "%02x".format(it.toInt() and 0xff) }
    }

    /**
     * The id of the event of [record]. Android can leave two records for one death of one process (the "keeps
     * stopping" dialog: one at the crash, one at "Close app"), and the second has no summary. So the id is keyed by
     * the death, not by the record: the process start time from [summaryOf], else the earliest time among the records
     * of the same death in [history] (the whole list Android returned, read or not). The first record is still in the
     * list when the second appears, so both readings give one id.
     */
    @JvmStatic
    fun exitId(kind: String, record: ExitRecord, history: List<ExitRecord> = emptyList()): String {
        val start = summaryOf(record, history)?.startWall?.takeIf { it > 0 }
        return exitId(kind, record.pid, start ?: (history.filter { sameDeath(record, it) } + record).minOf { it.timestamp })
    }

    /** Two records of one death lie this close (15 s and 50 s seen); a pid used again within the history lies further. */
    const val PAIR_WINDOW_MS = 10 * 60_000L

    /** [other] is the second record of [record]'s death: same process and pid, close in time, a process started before. */
    private fun sameDeath(record: ExitRecord, other: ExitRecord): Boolean =
        other !== record && other.processName == record.processName && other.pid == record.pid &&
            kotlin.math.abs(other.timestamp - record.timestamp) <= PAIR_WINDOW_MS &&
            (other.summary?.startWall ?: 0L) <= record.timestamp

    /**
     * The deaths to handle among the [chosen] records of [history] ([kinds] per record, from [processKind]): id → index
     * of one of its records, for each death that makes an event and is not in [handled] (the ids of earlier reads).
     */
    @JvmStatic
    fun newDeaths(chosen: List<Int>, history: List<ExitRecord>, kinds: List<String?>, handled: Collection<String>): Map<String, Int> {
        val deaths = LinkedHashMap<String, Int>()
        for (i in chosen) {
            val kind = kinds[i] ?: continue
            if (typeOf(history[i], kind, history) == null) continue
            val id = exitId(kind, history[i], history)
            if (id !in handled && id !in deaths) deaths[id] = i
        }
        return deaths
    }

    /** The record's own summary, else the one of the other record of the same death in [history]. */
    @JvmStatic
    fun summaryOf(record: ExitRecord, history: List<ExitRecord>): ProcessSummary? =
        record.summary ?: history.firstOrNull { it.summary != null && sameDeath(record, it) }?.summary

    /** The records to read now ([timestamps] in any order) and the new "read up to" mark. */
    class Selection(val indices: List<Int>, val mark: Long)

    /**
     * Records newer than [mark] and at least [MIN_AGE_MS] old. Without a mark (first start, re-created queue), or with
     * one far in the future (the clock went back), nothing older than now is read: those deaths predate the reader.
     */
    @JvmStatic
    fun select(timestamps: List<Long>, mark: Long?, now: Long): Selection {
        val upTo = now - MIN_AGE_MS
        if (mark == null || mark > now + 24 * 3600_000L) return Selection(emptyList(), upTo)
        val chosen = timestamps.indices.filter { timestamps[it] > mark && timestamps[it] <= upTo }
            .sortedBy { timestamps[it] }
        return Selection(chosen, chosen.maxOfOrNull { timestamps[it] } ?: mark)
    }

    /** What a record is: `crash`, `process_death`, or null (nothing to send). [kind] from [processKind]. */
    @JvmStatic
    fun typeOf(record: ExitRecord, kind: String, history: List<ExitRecord> = emptyList()): String? = when (record.reason) {
        // An ANR at any importance: a startup ANR of a restored :bg is recorded at 400 (cached).
        REASON_CRASH_NATIVE, REASON_ANR -> "crash"
        // The process ended itself (a Java crash it handled, the database gate): no death by the system.
        else -> if (summaryOf(record, history)?.selfExit == true) null else typeOfOther(record, kind)
    }

    private fun typeOfOther(record: ExitRecord, kind: String): String? = when (record.reason) {
        // Our own exit with code 2 can only be the Go runtime's `fatal error` (research #76).
        REASON_EXIT_SELF -> if (kind == "bg" && record.status == 2) "crash" else null
        // A Java crash is written by the crashing process itself (CrashHandler), with its frames.
        REASON_CRASH, REASON_USER_REQUESTED, REASON_USER_STOPPED, REASON_PACKAGE_UPDATED,
        REASON_PACKAGE_STATE_CHANGE, REASON_PERMISSION_CHANGE -> null

        else -> if ((kind == "bg" || kind == "watch") && record.importance in 1..IMPORTANCE_PERCEPTIBLE) {
            "process_death"
        } else {
            null
        }
    }

    @JvmStatic
    fun deathReason(reason: Int, description: String?): String = when (reason) {
        REASON_SIGNALED -> "signaled"
        REASON_LOW_MEMORY -> "low_memory"
        REASON_EXCESSIVE_RESOURCE_USAGE -> "excessive_resource_usage"
        REASON_FREEZER -> "freezer"
        REASON_OTHER -> when {
            description?.contains("MemoryLimiter", ignoreCase = true) == true -> "memory_limiter"
            description?.contains("anomaly", ignoreCase = true) == true -> "anomaly"
            else -> "other"
        }

        else -> "other"
    }

    /** What the app knows of itself now, for the fields the dead process's summary lacks. */
    class Current(val vc: Long, val core: String, val abi: String)

    /**
     * The event for [record] of process [kind], or null when it is not sent. [goLines]: the `Go`/`libc` logcat lines of
     * its pid (`:bg` only); [redact] hides addresses in free text (ReportRedactor); [history]: all records Android
     * returned, for the other record of the same death ([exitId]).
     */
    @JvmStatic
    fun eventOf(
        record: ExitRecord,
        kind: String,
        current: Current,
        goLines: List<String>,
        redact: (String) -> String,
        bgFile: ProcessSummary? = null,
        history: List<ExitRecord> = emptyList(),
    ): ExitEvent? {
        val type = typeOf(record, kind, history) ?: return null
        val summary = summaryOf(record, history) ?: bgFile?.takeIf { kind == "bg" }
        val fields = JSONObject()
        fields.put("exit_process", kind)
        fields.put("exit_t", record.timestamp)
        fields.put("vc", summary?.vc ?: current.vc)
        fields.put("core", (summary?.core?.takeIf { it.isNotEmpty() } ?: current.core).take(64))
        fields.put("abi", current.abi.take(32))
        summary?.vpn?.takeIf { it.isNotEmpty() }?.let { fields.put("vpn_state", it.take(32)) }
        summary?.startWall?.takeIf { it in 1..record.timestamp }?.let { fields.put("uptime_s", (record.timestamp - it) / 1000) }
        val id = exitId(kind, record, history)
        if (type == "process_death") {
            fields.put("reason", deathReason(record.reason, record.description))
            fields.put("status", record.status)
            fields.put("importance", record.importance)
            if (record.rssKb > 0) fields.put("rss_mb", record.rssKb / 1024)
            if (record.pssKb > 0) fields.put("pss_mb", record.pssKb / 1024)
            record.description?.takeIf { it.isNotBlank() }?.let { fields.put("description", redact(it).take(100)) }
            return ExitEvent(id, type, fields, offerReport = false, label = "process_death ${fields.getString("reason")}")
        }
        val label: String = when (record.reason) {
            REASON_ANR -> {
                fields.put("kind", "anr")
                anrFields(record.trace()?.let { String(it, Charsets.UTF_8) }, record.description, fields)
                "ANR"
            }

            REASON_EXIT_SELF -> {
                fields.put("kind", "go_fatal")
                goLines.firstOrNull { it.startsWith("fatal error: ") }?.let { fields.put("panic", it.take(300)) }
                "Go fatal error"
            }

            else -> nativeFields(record, goLines, redact, fields)
        }
        val offer = kind == "bg" && summary?.vpnOn == true
        return ExitEvent(id, type, fields, offer, label)
    }

    /** `native` or `go_panic` from the tombstone (API 31+) and the Go lines of the pid. */
    private fun nativeFields(record: ExitRecord, goLines: List<String>, redact: (String) -> String, fields: JSONObject): String {
        val tombstone = record.trace()?.let { Tombstone.parse(it) }
        tombstone?.uptimeS?.takeIf { it > 0 }?.let { fields.put("uptime_s", it) }
        val panicLine = goLines.firstOrNull { it.startsWith("panic: ") }
        // A Go panic always aborts (SIGABRT); an external kill -SEGV also leaves one frame in the core, so the signal
        // decides. The logcat line counts only with the abort too (API 30 has no tombstone: the status is the signal).
        val aborted = (tombstone?.signalNumber ?: record.status) == 6
        if (aborted && (tombstone?.isGoPanic == true || panicLine != null)) {
            fields.put("kind", "go_panic")
            panicLine?.let { panicText(it, redact) }?.let { fields.put("panic", it) }
            val pc = goLines.firstNotNullOfOrNull { SIGNAL_PC.find(it)?.groupValues?.get(1) }
                ?.let { java.lang.Long.parseUnsignedLong(it, 16) }
            val base = tombstone?.throneBase
            if (pc != null && base != null && java.lang.Long.compareUnsigned(pc, base) >= 0) {
                fields.put("fault_rel_pc", "0x" + java.lang.Long.toHexString(pc - base))
            }
            tombstone?.throneBuildId?.let(::buildId)?.let { fields.put("build_id", it) }
            return "Go panic"
        }
        fields.put("kind", "native")
        val signal = tombstone?.signalName?.takeIf { it.isNotEmpty() } ?: signalName(record.status)
        signal?.let { fields.put("signal", it.take(16)) }
        tombstone?.codeName?.takeIf { it.isNotEmpty() }?.let { fields.put("code", it.take(32)) }
        if (tombstone != null) {
            fields.put("fault", tombstone.faultAddress?.let { if (java.lang.Long.compareUnsigned(it, 4096) < 0) "near_zero" else "other" } ?: JSONObject.NULL)
            tombstone.abortMessage.takeIf { it.isNotBlank() }?.let { fields.put("abort", redact(it).take(200)) }
            if (tombstone.frames.isNotEmpty()) fields.put("frames", JSONArray().apply {
                tombstone.frames.take(MAX_FRAMES).forEach { put(nativeFrame(it)) }
            })
        }
        return "native ${signal ?: "signal"}"
    }

    private fun nativeFrame(frame: Tombstone.Frame): JSONObject = JSONObject().apply {
        put("module", frame.module.ifEmpty { "?" }.take(200))
        put("rel_pc", "0x" + java.lang.Long.toHexString(frame.relPc))
        buildId(frame.buildId)?.let { put("build_id", it) }
        if (frame.function.isNotEmpty()) {
            put("function", frame.function.take(300))
            put("offset", frame.functionOffset)
        }
    }

    private fun buildId(raw: String): String? = raw.lowercase().takeIf { BUILD_ID.matches(it) }

    private val BUILD_ID = Regex("[0-9a-f]{16,64}")
    private val SIGNAL_PC = Regex("""^\[signal .*\bpc=0x([0-9a-fA-F]{1,16})""")

    /**
     * The `panic` field: a `runtime error: …` line whole (fixed runtime text), a value of the code's own `panic(…)`
     * only after [redact] and cut to 200 characters (spec: no free text unredacted).
     */
    @JvmStatic
    fun panicText(line: String, redact: (String) -> String): String {
        val value = line.removePrefix("panic: ").removeSuffix(" [recovered]")
        return if (value.startsWith("runtime error: ")) value.take(300) else redact(value).take(200)
    }

    @JvmStatic
    fun signalName(number: Int): String? = when (number) {
        4 -> "SIGILL"
        5 -> "SIGTRAP"
        6 -> "SIGABRT"
        7 -> "SIGBUS"
        8 -> "SIGFPE"
        9 -> "SIGKILL"
        11 -> "SIGSEGV"
        31 -> "SIGSYS"
        else -> null
    }

    // ------------------------------------------------------------------------------------------------ ANR

    private val ANR_HEADER = Regex("""^"(.*)" .*\btid=(\d+) (\S+)""")
    private val JAVA_AT = Regex("""^\s+at (\S+)\.([^.(\s]+)\(([^)]*)\)""")
    /** A native frame: `native: #NN pc` inside a Java thread, `#NN pc` in the native-only form. */
    private val NATIVE_AT = Regex("""^\s+(?:native: )?#\d+ pc ([0-9a-fA-F]+)\s+(\S+)(?: \(([^()]+?)\+(\d+)\))?(?:.*\(BuildId: ([0-9a-fA-F]+)\))?""")
    /** The native-only form of a dump (a process stuck before ART could dump Java stacks): thread headers. */
    private val NATIVE_THREAD = Regex("""^"(.*)" sysTid=(\d+)\s*$""")
    private val DUMP_PID = Regex("""^----- pid (\d+) at """)
    private val HELD_BY = Regex("""held by (?:thread|tid=)\s*(\d+)""")

    /** `anr_type`, `main_state`, `blocked_by` and the main thread's frames from the ANR dump [text]. */
    @JvmStatic
    fun anrFields(text: String?, description: String?, fields: JSONObject) {
        fields.put("anr_type", anrType(description))
        if (text == null) return
        val lines = text.lineSequence().toList()
        val threads = HashMap<Int, String>()
        for (line in lines) ANR_HEADER.find(line)?.let { threads[it.groupValues[2].toInt()] = it.groupValues[1] }
        val start = lines.indexOfFirst { line -> ANR_HEADER.find(line)?.groupValues?.get(2) == "1" }
        if (start < 0) {
            nativeOnlyMain(lines)?.let { fields.put("frames", it) }
            return
        }
        ANR_HEADER.find(lines[start])?.let { fields.put("main_state", it.groupValues[3].take(32)) }
        // The main thread's Java frames; only when it has none (stuck before any Java code ran), its native frames.
        val java = JSONArray()
        val native = JSONArray()
        var blocked: String? = null
        for (line in lines.drop(start + 1)) {
            if (line.isBlank() || ANR_HEADER.containsMatchIn(line)) break
            if (blocked == null) HELD_BY.find(line)?.let { blocked = threads[it.groupValues[1].toInt()] ?: "" }
            val at = JAVA_AT.find(line)
            if (at != null) {
                if (java.length() < MAX_FRAMES) java.put(javaFrame(at.groupValues[1], at.groupValues[2], at.groupValues[3]))
                continue
            }
            val m = NATIVE_AT.find(line) ?: continue
            if (native.length() < MAX_FRAMES) native.put(nativeFrame(m))
        }
        val frames = if (java.length() > 0) java else native
        if (frames.length() > 0) fields.put("frames", frames)
        blocked?.let { fields.put("blocked_by", threadCategory(it, isMain = it == "main")) }
    }

    /**
     * The native-only form has no `tid=1` header and no thread states: the main thread is the one whose `sysTid` is
     * the dumped pid. Its `#NN pc` frames, or null when the dump has neither.
     */
    private fun nativeOnlyMain(lines: List<String>): JSONArray? {
        val pid = lines.firstNotNullOfOrNull { DUMP_PID.find(it)?.groupValues?.get(1) } ?: return null
        val main = lines.indexOfFirst { NATIVE_THREAD.find(it)?.groupValues?.get(2) == pid }
        if (main < 0) return null
        val frames = JSONArray()
        for (line in lines.drop(main + 1)) {
            if (line.isBlank() || NATIVE_THREAD.containsMatchIn(line) || frames.length() >= MAX_FRAMES) break
            NATIVE_AT.find(line)?.let { frames.put(nativeFrame(it)) }
        }
        return frames.takeIf { it.length() > 0 }
    }

    private fun nativeFrame(m: MatchResult): JSONObject = JSONObject().apply {
        put("module", m.groupValues[2].substringAfterLast('/').take(200))
        put("rel_pc", "0x" + m.groupValues[1].trimStart('0').lowercase().ifEmpty { "0" })
        if (m.groupValues[3].isNotEmpty()) {
            put("function", m.groupValues[3].trim().take(300))
            m.groupValues[4].toLongOrNull()?.let { put("offset", it) }
        }
        m.groupValues[5].lowercase().takeIf { BUILD_ID.matches(it) }?.let { put("build_id", it) }
    }

    private fun javaFrame(cls: String, method: String, location: String): JSONObject = JSONObject().apply {
        put("class", cls.take(300))
        put("method", method.take(200))
        val file = location.substringBefore(':')
        if (file.isNotEmpty() && !file.equals("Native Method", true) && !file.equals("Unknown Source", true)) put("file", file.take(200))
        location.substringAfter(':', "").toIntOrNull()?.let { put("line", it) }
    }

    @JvmStatic
    fun anrType(description: String?): String {
        // Android prefixes the reason ("user request after error: Input dispatching timed out (…)", "[BIND APPLICATION
        // ANR] bg anr: … failed to complete startup"): matched anywhere in the text.
        val d = description ?: return "other"
        return when {
            d.contains("Input dispatching timed out", ignoreCase = true) -> "input"
            d.contains("executing service", ignoreCase = true) || d.contains("startForeground", ignoreCase = true) -> "service"
            d.contains("Broadcast of", ignoreCase = true) -> "broadcast"
            d.contains("ContentProvider", ignoreCase = true) -> "provider"
            else -> "other"
        }
    }

    // ------------------------------------------------------------------------------------------------ data

    /**
     * `data_unavailable`: the class of what failed the open (the cause of `DatabaseUnavailableException` when that is
     * what came, else [failure] itself), never a message.
     */
    @JvmStatic
    fun dataUnavailableFields(failure: Throwable?): JSONObject {
        val fields = JSONObject()
        val chain = generateSequence(failure) { it.cause }.take(8).toList()
        val gate = chain.indexOfFirst { it.javaClass.simpleName == "DatabaseUnavailableException" }
        val cause = if (gate >= 0) chain.getOrNull(gate + 1) else chain.firstOrNull()
        cause?.let { fields.put("exception", it.javaClass.name.take(300)) }
        return fields
    }

    // ------------------------------------------------------------------------------------------------ Java

    /** `main | binder | dispatcher | other` of a thread named [name]. */
    @JvmStatic
    fun threadCategory(name: String, isMain: Boolean): String = when {
        isMain || name == "main" -> "main"
        name.startsWith("binder:", ignoreCase = true) || name.startsWith("Binder") -> "binder"
        name.startsWith("DefaultDispatcher-worker") || name.startsWith("kotlinx.coroutines") -> "dispatcher"
        else -> "other"
    }

    /**
     * The fields of a `java` crash of [throwable] on a thread named [threadName] (spec: class and frames, never the
     * message): at most 30 frames, at most 3 causes with 10 frames each.
     */
    @JvmStatic
    fun javaCrashFields(throwable: Throwable, threadName: String, isMain: Boolean): JSONObject {
        val fields = JSONObject()
        fields.put("kind", "java")
        fields.put("exception", throwable.javaClass.name.take(300))
        fields.put("thread", threadCategory(threadName, isMain))
        fields.put("frames", framesOf(throwable, MAX_FRAMES))
        val causes = JSONArray()
        val seen = HashSet<Throwable>().apply { add(throwable) }
        var cause = throwable.cause
        while (cause != null && causes.length() < MAX_CAUSES && seen.add(cause)) {
            causes.put(JSONObject().put("exception", cause.javaClass.name.take(300)).put("frames", framesOf(cause, MAX_CAUSE_FRAMES)))
            cause = cause.cause
        }
        if (causes.length() > 0) fields.put("causes", causes)
        return fields
    }

    private fun framesOf(throwable: Throwable, max: Int): JSONArray = JSONArray().apply {
        throwable.stackTrace.take(max).forEach { e ->
            put(JSONObject().apply {
                put("class", e.className.take(300))
                put("method", e.methodName.take(200))
                e.fileName?.let { put("file", it.take(200)) }
                if (e.lineNumber >= 0) put("line", e.lineNumber)
            })
        }
    }

    // ------------------------------------------------------------------------------------------------ logcat

    private val THREADTIME = Regex("""^(\d\d)-(\d\d) (\d\d):(\d\d):(\d\d)\.(\d{3})\s+(\d+)\s+\d+\s+[VDIWEFA]\s+(.*?)\s*: ?(.*)$""")

    @JvmStatic
    fun parseLogLine(line: String): LogLine? {
        val m = THREADTIME.find(line) ?: return null
        val g = m.groupValues
        val time = ((g[3].toLong() * 60 + g[4].toLong()) * 60 + g[5].toLong()) * 1000 + g[6].toLong()
        return LogLine(g[7].toInt(), g[8], g[9], g[1].toInt(), g[2].toInt(), time)
    }

    /** The `Go` and `libc` lines of [pid] in [output] of `logcat -v threadtime` (the last [MAX_LOG_LINES]). */
    @JvmStatic
    fun deathLines(output: String, pid: Int): List<LogLine> = output.lineSequence()
        .mapNotNull { parseLogLine(it) }
        .filter { it.pid == pid && (it.tag == "Go" || it.tag == "libc") }
        .toList().takeLast(MAX_LOG_LINES)

    private val FATAL_SIGNAL = Regex("""Fatal signal (\d+) \((\w+)\), code -?\d+ \((\w+)\)(?:, fault addr 0x([0-9a-fA-F]+))?""")

    /**
     * API 24-29 (no exit records): the crash of the previous `:bg` (pid and start in [previous]) from its [lines];
     * null when its lines show no crash. The death time is the last line's, in the year that puts it before [now].
     */
    @JvmStatic
    fun legacyCrash(
        pid: Int,
        previous: ProcessSummary,
        lines: List<LogLine>,
        now: Long,
        current: Current,
        redact: (String) -> String,
        calendar: Calendar = Calendar.getInstance(),
    ): ExitEvent? {
        val messages = lines.filter { it.tag == "Go" }.map { it.message }
        val fatal = lines.firstNotNullOfOrNull { line -> if (line.tag == "libc") FATAL_SIGNAL.find(line.message) else null }
        val panic = messages.firstOrNull { it.startsWith("panic: ") }
        val goFatal = messages.firstOrNull { it.startsWith("fatal error: ") }
        if (panic == null && goFatal == null && fatal == null) return null
        val last = lines.last()
        val time = wallOf(last, now, calendar)
        val fields = JSONObject()
        fields.put("exit_process", "bg")
        fields.put("exit_t", time)
        fields.put("vc", previous.vc)
        fields.put("core", previous.core.ifEmpty { current.core }.take(64))
        fields.put("abi", current.abi.take(32))
        if (previous.vpn.isNotEmpty()) fields.put("vpn_state", previous.vpn.take(32))
        if (previous.startWall in 1..time) fields.put("uptime_s", (time - previous.startWall) / 1000)
        val label = when {
            panic != null -> {
                fields.put("kind", "go_panic")
                fields.put("panic", panicText(panic, redact))
                "Go panic"
            }

            goFatal != null -> {
                fields.put("kind", "go_fatal")
                fields.put("panic", goFatal.take(300))
                "Go fatal error"
            }

            else -> {
                val f = fatal!!.groupValues
                fields.put("kind", "native")
                fields.put("signal", f[2].take(16))
                fields.put("code", f[3].take(32))
                fields.put("fault", f[4].takeIf { it.isNotEmpty() }
                    ?.let { if (java.lang.Long.parseUnsignedLong(it, 16).let { a -> java.lang.Long.compareUnsigned(a, 4096) < 0 }) "near_zero" else "other" }
                    ?: JSONObject.NULL)
                "native ${f[2]}"
            }
        }
        val id = exitId("bg", pid, previous.startWall)
        return ExitEvent(id, "crash", fields, offerReport = previous.vpnOn, label = label)
    }

    /** The wall time of a logcat line (no year in it): this year, or the last one if that is in the future. */
    @JvmStatic
    fun wallOf(line: LogLine, now: Long, calendar: Calendar): Long {
        calendar.timeInMillis = now
        val year = calendar.get(Calendar.YEAR)
        fun at(y: Int): Long {
            calendar.clear()
            // Fields, not midnight + ms: a day with a DST change is not 24 h long.
            val ms = line.timeOfDayMs
            calendar.set(y, line.month - 1, line.day, (ms / 3_600_000).toInt(), (ms / 60_000 % 60).toInt(), (ms / 1000 % 60).toInt())
            calendar.set(Calendar.MILLISECOND, (ms % 1000).toInt())
            return calendar.timeInMillis
        }
        val guess = at(year)
        return if (guess > now + 60_000) at(year - 1) else guess
    }
}
