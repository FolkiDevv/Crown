package io.nekohasekai.sagernet.simple.telemetry

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import android.util.Log
import androidx.annotation.RequiresApi
import io.nekohasekai.sagernet.BuildConfig
import io.nekohasekai.sagernet.SagerNet
import io.nekohasekai.sagernet.simple.CrashReport
import io.nekohasekai.sagernet.simple.repair.RepairReportExport
import moe.matsuri.nb4a.utils.CoreLog
import java.io.File
import java.io.InputStream

/**
 * The stability events on the device (spec «События стабильности», «Запись падения без базы данных», «Восстановление
 * сервиса»; design D3, D8): the crash file of a Java crash, `data_unavailable`, `service_restore`, the process state
 * summary, the `:bg` pid file, and the exit records the system keeps (`crash`/`process_death`), read at the start of
 * UI and `:bg`. The rules are in [TelemetryExits]; this is the Android side. Never throws into its callers.
 */
object TelemetryStability {

    private const val TAG = TelemetryQueue.TAG

    /** The "read up to" mark of the exit records (wall ms) in `telemetry.db`: shared by UI and `:bg`. */
    const val KEY_EXITS_READ_TO = "exits_read_to"

    /** pid, versionCode, core, start time of the last `:bg` (no backup), for API 24-29 and as the summary's fallback. */
    private const val BG_FILE = "telemetry-bg.pid"

    /** The exit record of a death just before the start may still lack its signal and tombstone (assumptions 5). */
    private const val READ_DELAY_MS = 10_000L

    /** A tombstone is about 340 KB; anything far bigger is not read. */
    private const val MAX_TRACE_BYTES = 8 * 1024 * 1024

    private val enabled: Boolean get() = BuildConfig.TELEMETRY_URL.isNotEmpty()

    /** This process's VPN state as last put in the summary (`:bg`). */
    @Volatile
    private var vpnState = ""

    /** Wall time this process started. */
    private val startWall: Long by lazy {
        System.currentTimeMillis() - (SystemClock.elapsedRealtime() - Process.getStartElapsedRealtime())
    }

    /**
     * The ids of the deaths already handled (the last [MAX_HANDLED]), next to the mark: the second record of a death
     * that comes up in a later read adds nothing, also when the first event was sent already or telemetry is off.
     */
    const val KEY_EXITS_HANDLED = "exits_handled"
    private const val MAX_HANDLED = 32

    /** The earlier `:bg` processes the pid file held at the start of this one, not read yet (`:bg` only), oldest first. */
    @Volatile
    private var previousBgs: List<Pair<Int, ProcessSummary>> = emptyList()

    /** A crash loop leaves one line per `:bg` that died before reading its predecessors. */
    private const val MAX_BG_ENTRIES = 8

    // ------------------------------------------------------------------------------------------------ start

    /**
     * Application.onCreate of every process (UI, `:bg`, `:watch`), right after CrashHandler: the process state summary,
     * and in `:bg` its pid file. In the background; nothing without a backend address.
     */
    @JvmStatic
    fun onProcessCreate() {
        if (!enabled) return
        try {
            if (TelemetryQueue.process == "bg") vpnState = ProcessSummary.VPN_STOPPED
            // At once (one binder call): a process can die before its onCreate ends (a startup ANR), and a summary
            // set later would not be in its record.
            updateSummary()
            if (TelemetryQueue.process == "bg") TelemetryQueue.executor.execute { swapBgFile() }
        } catch (e: Throwable) {
            Log.w(TAG, "telemetry summary not set", e)
        }
    }

    /** This process is ending itself (a handled crash, the database gate): its exit record is no `process_death`. */
    @Volatile
    private var selfExit = false

    /** Marks the summary at once, on the calling thread: the process may be gone a moment later. Never throws. */
    @JvmStatic
    fun onSelfExit() {
        try {
            if (!enabled || selfExit) return
            selfExit = true
            updateSummary()
        } catch (e: Throwable) {
        }
    }

    /**
     * UI and `:bg` once `sager_net.db` is open: the exit records (API 30+) or, in `:bg` on API 24-29, the logcat lines
     * of the previous `:bg`, read [READ_DELAY_MS] later on the telemetry thread.
     */
    @JvmStatic
    fun onProcessStart() {
        if (!enabled) return
        try {
            Handler(Looper.getMainLooper()).postDelayed({
                try {
                    TelemetryQueue.executor.execute { readExits() }
                } catch (e: Throwable) {
                    Log.w(TAG, "exit records not read", e)
                }
            }, READ_DELAY_MS)
        } catch (e: Throwable) {
            Log.w(TAG, "exit records not scheduled", e)
        }
    }

    /** `:bg` state changes (ServiceRestore, SimpleHooks): the summary a later reader of this death sees. */
    @JvmStatic
    fun onVpnState(state: String) {
        try {
            if (!enabled || TelemetryQueue.process != "bg") return
            vpnState = state
            // The pid file too: on API 24-29 it is the only record of the state a later reader sees.
            TelemetryQueue.executor.execute {
                updateSummary()
                writeBgFile()
            }
        } catch (e: Throwable) {
            Log.w(TAG, "telemetry summary not updated", e)
        }
    }

    private fun summary() = ProcessSummary(BuildConfig.VERSION_CODE.toLong(), coreRef(), vpnState, startWall, selfExit)

    private fun coreRef() = BuildConfig.THRONE_CORE_REF.take(8)

    private fun updateSummary() {
        if (Build.VERSION.SDK_INT < 30) return
        try {
            SagerNet.application.getSystemService(ActivityManager::class.java)?.setProcessStateSummary(summary().encode())
        } catch (e: Throwable) {
            Log.w(TAG, "setProcessStateSummary", e)
        }
    }

    private fun bgFile() = File(SagerNet.application.noBackupFilesDir, BG_FILE)

    /**
     * Takes the earlier `:bg` processes from the file and writes them back with this one: they leave the file only
     * once read ([readExits]), so a `:bg` that dies before reading them passes them on.
     */
    private fun swapBgFile() {
        try {
            val text = bgFile().takeIf { it.isFile && it.length() < 4096 }?.readText().orEmpty()
            previousBgs = ProcessSummary.decodeBgFile(text).filter { it.first != Process.myPid() }.takeLast(MAX_BG_ENTRIES - 1)
            writeBgFile()
        } catch (e: Throwable) {
            Log.w(TAG, "telemetry :bg file", e)
        }
    }

    /** The unread earlier `:bg` processes and this one, a `pid summary` line each. On the telemetry thread. */
    private fun writeBgFile() {
        try {
            if (TelemetryQueue.process != "bg") return
            val file = bgFile()
            val tmp = File(file.path + ".tmp")
            tmp.writeText(ProcessSummary.encodeBgFile(previousBgs + (Process.myPid() to summary())))
            if (!tmp.renameTo(file)) tmp.delete()
        } catch (e: Throwable) {
            Log.w(TAG, "telemetry :bg file", e)
        }
    }

    // ------------------------------------------------------------------------------------------------ crash files

    /**
     * CrashHandler, in the crashing process: a `java` crash event as a file (no database); returns its id for the
     * crash marker, or null when no file was written. Never throws.
     */
    @JvmStatic
    fun onJavaCrash(thread: Thread, throwable: Throwable): String? = try {
        // Android records it as REASON_CRASH (sometimes twice, around the "keeps stopping" dialog); a fallback kill
        // records SIGNALED: neither is a death by the system.
        onSelfExit()
        val kind = TelemetryQueue.process
        if (!enabled || kind == null) {
            null
        } else {
            val fields = TelemetryExits.javaCrashFields(throwable, thread.name, thread === Looper.getMainLooper()?.thread)
            fields.put("exit_process", kind)
            fields.put("exit_t", System.currentTimeMillis())
            fields.put("vc", BuildConfig.VERSION_CODE)
            fields.put("core", coreRef())
            fields.put("abi", abi())
            fields.put("uptime_s", (SystemClock.elapsedRealtime() - Process.getStartElapsedRealtime()) / 1000)
            if (vpnState.isNotEmpty()) fields.put("vpn_state", vpnState)
            val event = TelemetryQueue.event("crash", fields)
            if (TelemetryQueue.recordFile(event)) event.id else null
        }
    } catch (e: Throwable) {
        null
    }

    @Volatile
    private var dataUnavailableRecorded = false

    /**
     * The database did not open and the process is ending itself: `data_unavailable` as a file, once per process, and
     * the summary marked (the self-kill must not read as a `process_death`). Callers: DataGate.onUncaught (UI, any
     * process that met the error), DataGate.endProcessSoon and refuseStart (`:bg`, which never gets an exception).
     * [failure] is what failed the open or the exception that carries it. Never throws.
     */
    @JvmStatic
    fun onDataUnavailable(failure: Throwable?) {
        try {
            onSelfExit()
            if (!enabled || TelemetryQueue.process == null || dataUnavailableRecorded) return
            dataUnavailableRecorded = true
            TelemetryQueue.recordFile(TelemetryQueue.event("data_unavailable", TelemetryExits.dataUnavailableFields(failure)))
        } catch (e: Throwable) {
        }
    }

    /**
     * Every decision of ServiceRestore: `service_restore`. `:watch` (a refused restart) writes it as a file, since it
     * never opens the queue; UI and `:bg` queue it.
     */
    @JvmStatic
    fun onServiceRestore(trigger: String, outcome: String, restores: Int, unconnected: Long) {
        try {
            if (!enabled) return
            val fields = org.json.JSONObject()
                .put("trigger", trigger).put("outcome", outcome).put("restores", restores).put("unconnected", unconnected)
            val event = TelemetryQueue.event("service_restore", fields)
            when (TelemetryQueue.process) {
                "watch" -> TelemetryQueue.recordFile(event)
                "ui", "bg" -> TelemetryQueue.record(event)
            }
        } catch (e: Throwable) {
            Log.w(TAG, "service_restore not recorded", e)
        }
    }

    // ------------------------------------------------------------------------------------------------ exit records

    /**
     * Reads the exit records newer than the shared mark (API 30+) and queues their events; in `:bg` on API 24-29, the
     * previous `:bg`'s logcat lines instead. On the telemetry thread. Returns the events made (for the debug probe).
     */
    @JvmStatic
    fun readExits(): Int {
        try {
            return if (Build.VERSION.SDK_INT >= 30) readRecords() else readLegacy()
        } catch (e: Throwable) {
            Log.w(TAG, "exit records failed", e)
            return 0
        } finally {
            // Read now: the earlier `:bg` processes leave the pid file.
            if (TelemetryQueue.process == "bg" && previousBgs.isNotEmpty()) {
                previousBgs = emptyList()
                writeBgFile()
            }
        }
    }

    @RequiresApi(30)
    private fun readRecords(): Int {
        val app = SagerNet.application
        val records = app.getSystemService(ActivityManager::class.java)
            ?.getHistoricalProcessExitReasons(app.packageName, 0, 0) ?: return 0
        val now = System.currentTimeMillis()
        val history = records.map(::exitRecord)
        val kinds = records.map { TelemetryExits.processKind(it.processName, app.packageName) }
        // One transaction: when UI and :bg read at once, each record goes to exactly one of them; and each death is
        // handled once (its two records share the id), also when the second record comes up in a later read.
        val chosen = TelemetryQueue.withStore { store ->
            store.transaction {
                val selection = TelemetryExits.select(records.map { it.timestamp }, store.get(KEY_EXITS_READ_TO)?.toLongOrNull(), now)
                store.put(KEY_EXITS_READ_TO, selection.mark.toString())
                val handled = store.get(KEY_EXITS_HANDLED)?.split(',')?.filter { it.isNotEmpty() }.orEmpty()
                val deaths = TelemetryExits.newDeaths(selection.indices, history, kinds, handled)
                if (deaths.isNotEmpty()) {
                    store.put(KEY_EXITS_HANDLED, (handled + deaths.keys).takeLast(MAX_HANDLED).joinToString(","))
                }
                deaths.values.toList()
            }
        } ?: return 0
        if (chosen.isEmpty()) return 0
        val redact = redactor()
        var made = 0
        for (index in chosen) {
            val info = records[index]
            try {
                if (handle(info, history[index], kinds[index]!!, history, redact)) made++
            } catch (e: Throwable) {
                Log.w(TAG, "exit record ${info.pid} not handled", e)
            }
        }
        return made
    }

    @RequiresApi(30)
    private fun exitRecord(info: ApplicationExitInfo) = ExitRecord(
        processName = info.processName,
        pid = info.pid,
        reason = info.reason,
        status = info.status,
        importance = info.importance,
        timestamp = info.timestamp,
        pssKb = info.pss,
        rssKb = info.rss,
        description = info.description,
        summary = ProcessSummary.decode(info.processStateSummary),
        trace = { readTrace(info) },
    )

    @RequiresApi(30)
    private fun handle(
        info: ApplicationExitInfo,
        record: ExitRecord,
        kind: String,
        history: List<ExitRecord>,
        redact: (String) -> String,
    ): Boolean {
        val bgDeath = kind == "bg"
        val lines = if (bgDeath) logcatLines(info.pid) else emptyList()
        val bgFile = previousBgs.lastOrNull { it.first == info.pid }?.second
        val event = TelemetryExits.eventOf(
            record, kind, current(), lines.filter { it.tag == "Go" }.map { it.message }, redact, bgFile, history,
        ) ?: return false
        val queued = TelemetryQueue.recordNow(TelemetryQueue.event(event.type, event.fields, event.id), happenedAt = record.timestamp)
        // The other record of this death was handled already (by either process): nothing more to do.
        if (queued == TelemetryStore.Insert.DUPLICATE) return false
        Log.i(TAG, "exit record: ${info.processName} pid ${info.pid} -> ${event.label}")
        if (bgDeath) logDeath(info.pid, event.label, lines)
        if (event.offerReport) offerReport(info.processName, info.timestamp, event)
        return true
    }

    @RequiresApi(30)
    private fun readTrace(info: ApplicationExitInfo): ByteArray? = try {
        info.traceInputStream?.use { readCapped(it) }
    } catch (e: Throwable) {
        Log.w(TAG, "exit trace not read", e)
        null
    }

    private fun readCapped(input: InputStream): ByteArray? {
        val out = java.io.ByteArrayOutputStream()
        val buffer = ByteArray(64 * 1024)
        while (true) {
            val n = input.read(buffer)
            if (n < 0) return out.toByteArray()
            if (out.size() + n > MAX_TRACE_BYTES) return null
            out.write(buffer, 0, n)
        }
    }

    /** API 24-29, `:bg`: the crashes of the earlier `:bg` processes from their logcat lines (design D8). */
    private fun readLegacy(): Int {
        if (TelemetryQueue.process != "bg") return 0
        val redact = redactor()
        var made = 0
        for ((pid, previous) in previousBgs) {
            if (pid == Process.myPid()) continue
            try {
                if (readLegacy(pid, previous, redact)) made++
            } catch (e: Throwable) {
                Log.w(TAG, "previous :bg $pid not read", e)
            }
        }
        return made
    }

    private fun readLegacy(pid: Int, previous: ProcessSummary, redact: (String) -> String): Boolean {
        val lines = logcatLines(pid)
        if (lines.isEmpty()) return false
        // Lines without a crash in them (a stopped or killed `:bg`) are no death to log.
        val event = TelemetryExits.legacyCrash(pid, previous, lines, System.currentTimeMillis(), current(), redact) ?: return false
        // Read already by a `:bg` that died before it could drop the entry from the file.
        if (TelemetryQueue.recordNow(TelemetryQueue.event(event.type, event.fields, event.id), happenedAt = event.fields.optLong("exit_t")) == TelemetryStore.Insert.DUPLICATE) return false
        logDeath(pid, event.label, lines)
        if (event.offerReport) offerReport(SagerNet.application.packageName + ":bg", event.fields.optLong("exit_t"), event)
        return true
    }

    /** The `Go` and `libc` lines of the dead [pid] still in this uid's logcat (no permission needed for its own). */
    private fun logcatLines(pid: Int): List<LogLine> = try {
        val process = ProcessBuilder(
            "logcat", "-d", "-v", "threadtime", "-b", "main,crash", "--pid=$pid", "-s", "Go:*", "libc:*",
        ).redirectErrorStream(true).start()
        val output = process.inputStream.use { input -> readCapped(input)?.toString(Charsets.UTF_8) ?: "" }
        process.waitFor()
        TelemetryExits.deathLines(output, pid)
    } catch (e: Throwable) {
        Log.w(TAG, "logcat not read", e)
        emptyList()
    }

    /** Lines of the dead `:bg` go to `core.log` (design D8), so a log sent later keeps its panic. */
    private fun logDeath(pid: Int, label: String, lines: List<LogLine>) {
        try {
            CoreLog.write("[Warn] previous :bg (pid $pid) died: $label")
            for (line in lines) CoreLog.write("[Warn] previous :bg (pid $pid) died: ${line.tag}: ${line.message.take(1000)}")
        } catch (e: Throwable) {
            Log.w(TAG, "core.log", e)
        }
    }

    /** A crash of `:bg` while the VPN was on: the report of CrashReport, with the crash event's id. */
    private fun offerReport(processName: String, time: Long, event: ExitEvent) {
        try {
            CrashReport.recordExit(processName, time, event.label, event.id)
            CrashReport.onExitRecorded(SagerNet.application)
        } catch (e: Throwable) {
            Log.w(TAG, "crash report not offered", e)
        }
    }

    private fun current() = TelemetryExits.Current(BuildConfig.VERSION_CODE.toLong(), coreRef(), abi())

    /** The ABI of the libraries this install loads (`lib/<arch>`), not merely the device's first ABI. */
    @JvmStatic
    fun abi(): String = try {
        when (val arch = File(SagerNet.application.applicationInfo.nativeLibraryDir).name) {
            "arm64" -> "arm64-v8a"
            "arm" -> "armeabi-v7a"
            "x86", "x86_64" -> arch
            else -> Build.SUPPORTED_ABIS.firstOrNull() ?: arch
        }
    } catch (e: Throwable) {
        ""
    }

    /**
     * The redaction of the free texts of exit events (`panic`, `abort`, a `process_death` description): the user's
     * servers, secret values and subscription links, as for the log package ([RepairReportExport.redactor]), built
     * once per read and only when a text needs it. A failure gives an empty text, never the raw one.
     */
    private fun redactor(): (String) -> String {
        val redactor by lazy { RepairReportExport.redactor() }
        return { text ->
            try {
                redactor.redact(text)
            } catch (e: Throwable) {
                ""
            }
        }
    }
}
