package io.nekohasekai.sagernet.simple.telemetry

import android.util.Log
import io.nekohasekai.sagernet.BuildConfig
import io.nekohasekai.sagernet.Key
import io.nekohasekai.sagernet.SagerNet
import io.nekohasekai.sagernet.database.DataStore
import io.nekohasekai.sagernet.database.SagerDatabase
import io.nekohasekai.sagernet.simple.CrashMarker
import io.nekohasekai.sagernet.simple.CrashRules
import io.nekohasekai.sagernet.simple.repair.RepairReportExport
import io.nekohasekai.sagernet.simple.repair.ReportRedactor
import moe.matsuri.nb4a.utils.CoreLog
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.util.UUID

/**
 * The Пакет журнала on the device (design D9, D5, D6; spec «Пакет журнала и «Отправить в поддержку»»): [build] makes one
 * in the calling process (UI for the buttons, `:bg` for a remote change) and makes it the one pending bundle (a newer
 * one replaces it; at most 7 days); [sendPending] is step 4 of the sender's attempt in `:bg`. The zip lives in
 * `noBackupFilesDir/telemetry-log/` (no backup, like the queue), its metadata in `telemetry.db` ([LogBundles]).
 *
 * Privacy: every text of the bundle goes through [ReportRedactor] with the destinations hidden, built from all servers,
 * secret values and subscription links of the device and the secret settings; the own subscriptions' servers by their
 * name (`<server:Имя>`). A failure anywhere in the cleaning makes no bundle at all: nothing unclean is ever stored.
 * Never throws; blocking (seconds: the log is cleaned line by line), off the main thread.
 */
object TelemetryLogs {

    private const val DIR = "telemetry-log"
    private const val LOGCAT_LINES = 2000

    /** A file in the folder that no pending bundle names is deleted after this long (a build in the other process). */
    private const val ORPHAN_GRACE_MS = 10 * 60 * 1000L

    private val UUID_FORM = Regex("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}")

    /** The backend's `Identity` patterns (openapi.yaml). */
    private val HWID_FORM = Regex("[a-zA-Z0-9=-]{10,64}")
    private val SUB_FORM = Regex("[0-9a-f]{64}")

    /** A pair the backend accepts; any other could not go in the `Crown-Identity` header either (OkHttp: ASCII only). */
    private fun sendable(pair: TelemetryIdentity) = HWID_FORM.matches(pair.hwid) && SUB_FORM.matches(pair.sub)

    /**
     * The pairs can carry a bundle: at least one, each one the backend accepts. Else the places keep the share sheet
     * (spec: without a bundle that can go, everything works as before) instead of a bundle that the backend refuses.
     */
    private fun sendable(identities: List<TelemetryIdentity>) = identities.isNotEmpty() && identities.all { sendable(it) }

    @JvmStatic
    fun dir(): File = File(SagerNet.application.noBackupFilesDir, DIR)

    /**
     * A bundle can be made and sent now: a build with a backend address, UI or `:bg`, and an own subscription with a
     * pair. Otherwise every button works as before (share sheet). Blocking (database).
     */
    @JvmStatic
    fun available(): Boolean = try {
        Telemetry.configured && TelemetryQueue.process.let { it == "ui" || it == "bg" } && sendable(Telemetry.identities())
    } catch (e: Throwable) {
        false
    }

    /** A bundle that was stored: [id] is its `Crown-Log-Id`. */
    class Built(@JvmField val id: String, @JvmField val size: Long, @JvmField val file: File)

    /**
     * Builds a bundle now for [reason] and makes it the pending one. [crash]: the crash being reported (reason `crash`);
     * [remoteChangeId]: the remote change that asked for it; [repair]: `report.json` and `config.json` of «Починка»,
     * cleaned by the redactor it is given. Null when it cannot be made (no telemetry or pair, the cleaning or the
     * storage failed): then nothing is stored.
     */
    @JvmStatic
    @JvmOverloads
    fun build(
        reason: LogReason,
        crash: CrashMarker? = null,
        remoteChangeId: String? = null,
        repair: ((ReportRedactor) -> List<Pair<String, String>>)? = null,
    ): Built? {
        var file: File? = null
        try {
            if (!available()) return null
            val identities = Telemetry.identities()
            if (!sendable(identities)) return null
            val redactor = redactor()
            val log = redactor.redactText(String(rawLog(), Charsets.UTF_8))
            val extra = repair?.invoke(redactor).orEmpty()
            val now = System.currentTimeMillis()
            val id = UUID.randomUUID().toString()
            val meta = LogMeta(
                id = id,
                identities = identities,
                reason = reason,
                vc = BuildConfig.VERSION_CODE.toLong(),
                vn = BuildConfig.VERSION_NAME,
                core = TelemetrySender.coreRef(),
                process = crash?.let { processOf(it.process) } ?: (TelemetryQueue.process ?: "ui"),
                remoteChangeId = remoteChangeId?.takeIf { UUID_FORM.matches(it) },
                crashId = crash?.id?.takeIf { it.length <= 64 && it.none(Char::isISOControl) }, // the backend refuses others (400)
                exception = crash?.exception?.take(256)?.filterNot(Char::isISOControl),
                markedT = crash?.time,
            )
            val zip = LogBundle.assemble(meta, log, extra) ?: run {
                Log.w(TelemetryQueue.TAG, "log bundle not made: over ${LogBundle.MAX_BYTES} bytes without the log")
                return null
            }
            val dir = dir().apply { mkdirs() }
            val temp = File(dir, "$id.zip.tmp")
            temp.writeBytes(zip)
            val target = File(dir, "$id.zip")
            file = target
            if (!temp.renameTo(target)) {
                temp.delete()
                return null
            }
            val pending = LogBundles.Pending(id, target.name, now, zip.size.toLong(), reason.wire, identities)
            // Stored = the pending one in the same transaction that hands back the one it replaces.
            val replaced = TelemetryQueue.withStore { store -> Replaced(LogBundles.put(store, pending)) }
            if (replaced == null) {
                target.delete()
                return null
            }
            file = null // stored: from here on it is the pending bundle, never deleted by the catch below
            replaced.old?.let { old -> File(dir, old.file).takeIf { it.name != target.name }?.delete() }
            cleanFiles(ORPHAN_GRACE_MS)
            Log.i(TelemetryQueue.TAG, "log bundle ${reason.wire} pending: ${zip.size} bytes" + if (replaced.old != null) " (replaced an older one)" else "")
            return Built(id, zip.size.toLong(), target)
        } catch (e: Throwable) {
            // A LinkageError of a pattern the platform rejects included: no cleaning, no bundle.
            Log.w(TelemetryQueue.TAG, "log bundle not made", e)
            file?.delete()
            return null
        }
    }

    private class Replaced(val old: LogBundles.Pending?)

    /**
     * The remote action «прислать журнал» (C7, remote-changes spec): in the process that applies the change (`:bg`,
     * inside the attempt's `/v1/sync` step), a bundle with the reason `remote` and [changeId] becomes the pending one and
     * goes at step 4 of the same attempt (of a later one when this attempt stops before step 4: a `Retry-After`, events
     * kept, no answer). Returns its id (`Crown-Log-Id`, for `remote_change_result.log_id`), or null when
     * none can be made (the action's result is then `unavailable`). Never throws; blocking (seconds).
     */
    @JvmStatic
    fun queueRemote(changeId: String): String? = build(LogReason.REMOTE, remoteChangeId = changeId)?.id

    /** What [sendPending] did. [route]: the route the attempt now holds (a farewell may have opened it here). */
    class Step(@JvmField val route: TelemetryHttp.Route?, @JvmField val waiting: Boolean, @JvmField val note: String)

    /**
     * Step 4 of an attempt (and of a farewell): the pending bundle over [route], or over the first path of [plan] that
     * answers when the attempt has none yet. 200 → the number is stored for the screens and the bundle goes; 400, 403,
     * 413, 429 → it goes, a line in the log; 507, another code, no answer → it waits for the next attempt (≤ 7 days).
     * The headers come from the stored pairs, the ones its `meta.json` was written with. Never throws.
     */
    @JvmStatic
    fun sendPending(route: TelemetryHttp.Route?, plan: List<TelemetryPath>): Step {
        // Outside the try: a route this step opened goes back to the attempt (which closes it) even on an error.
        var used = route
        try {
            val now = System.currentTimeMillis()
            val pending = TelemetryQueue.withStore { LogBundles.pending(it) } ?: return Step(route, false, "")
            val file = File(dir(), pending.file)
            val drop = when {
                LogBundles.expired(pending, now) -> "over 7 days"
                !file.isFile -> "file gone"
                file.length() > LogBundle.MAX_BYTES -> "too large"
                pending.identities.isEmpty() -> "no pairs"
                // The backend's Identity pattern; anything else could not even go in the header (OkHttp: ASCII only).
                pending.identities.any { !sendable(it) } -> "a pair the backend refuses"
                else -> null
            }
            if (drop != null) {
                TelemetryQueue.withStore { LogBundles.done(it, pending.id, now, null, null) }
                file.delete()
                Log.i(TelemetryQueue.TAG, "log bundle dropped: $drop")
                return Step(route, false, "log dropped")
            }
            if (used != null && used.path == TelemetryPath.DIRECT && TelemetryPath.DIRECT !in TelemetryHttp.plan()) {
                // Another app's VPN took over (or Crown's went down) during the attempt, as in the packet loop: the
                // bundle waits for the next attempt, which plans afresh. (A route opened below is checked by open().)
                TelemetryQueue.withStore { LogBundles.tried(it, pending.id, now) }
                Log.i(TelemetryQueue.TAG, "direct route no longer allowed: log bundle waits")
                return Step(used, true, "log: direct no longer allowed")
            }
            val body = file.readBytes()
            val headers = LogBundle.headers(pending.id, pending.identities)
            var answer: TelemetryProtocol.Answer? = null
            if (used != null) {
                answer = post(used, body, headers)
            } else {
                for (path in plan) {
                    val opened = TelemetryHttp.open(path) ?: continue
                    answer = try {
                        post(opened, body, headers)
                    } catch (e: Throwable) {
                        opened.close()
                        throw e
                    }
                    if (answer != null) {
                        used = opened
                        break
                    }
                    opened.close()
                }
            }
            val done = System.currentTimeMillis()
            if (answer == null) {
                TelemetryQueue.withStore { LogBundles.tried(it, pending.id, done) }
                return Step(used, true, "log: no answer")
            }
            return when (val reaction = TelemetryProtocol.logReaction(answer)) {
                is TelemetryProtocol.LogReaction.Accepted -> {
                    // The number is shown to the user: printable characters only, whatever the server sent.
                    val number = reaction.logId.filter { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it in "-_." }.take(64).ifEmpty { "?" }
                    // Not stored (store unreadable): the file stays, the next attempt sends it again (same id).
                    TelemetryQueue.withStore { LogBundles.done(it, pending.id, done, number, null) }
                        ?: return Step(used, true, "log sent, not stored")
                    file.delete()
                    Log.i(TelemetryQueue.TAG, "log bundle sent: number $number")
                    Step(used, false, "log sent")
                }
                is TelemetryProtocol.LogReaction.Dropped -> {
                    TelemetryQueue.withStore { LogBundles.done(it, pending.id, done, null, reaction.code) }
                        ?: return Step(used, true, "log refused, not stored")
                    file.delete()
                    Log.w(TelemetryQueue.TAG, "log bundle refused: ${reaction.code} ${reaction.error ?: ""}")
                    Step(used, false, "log refused ${reaction.code}")
                }
                is TelemetryProtocol.LogReaction.Keep -> {
                    TelemetryQueue.withStore { LogBundles.tried(it, pending.id, done) }
                    Log.i(TelemetryQueue.TAG, "log bundle kept: ${reaction.code} ${reaction.error ?: ""}")
                    Step(used, true, "log kept ${reaction.code}")
                }
            }
        } catch (e: Throwable) {
            Log.w(TelemetryQueue.TAG, "log bundle step failed", e)
            return Step(used, true, "log step failed")
        }
    }

    private fun post(route: TelemetryHttp.Route, body: ByteArray, headers: Map<String, String>): TelemetryProtocol.Answer? = try {
        TelemetryHttp.post(
            route, "/v1/logs", body, gzip = false, maxBody = TelemetryProtocol.MAX_ERROR_BYTES,
            callMs = TelemetryHttp.LOG_CALL_MS, contentType = "application/zip", headers = headers,
        )
    } catch (e: IOException) {
        Log.i(TelemetryQueue.TAG, "log via ${route.path.key} failed: ${TelemetryHttp.describe(e)}")
        null
    }

    /**
     * Deletes the files of the folder that the pending bundle does not name and that are older than [graceMs] (left by a
     * process that died between writing and storing, or by a farewell that ended). Never throws.
     */
    @JvmStatic
    fun cleanFiles(graceMs: Long = ORPHAN_GRACE_MS) {
        try {
            val files = dir().listFiles() ?: return
            if (files.isEmpty()) return
            // The store unreadable: not "nothing pending" — the pending bundle's file must stay.
            val keep = TelemetryQueue.withStore { LogBundles.pending(it)?.file.orEmpty() } ?: return
            val now = System.currentTimeMillis()
            for (f in files) {
                if (f.name == keep) continue
                if (now - f.lastModified() >= graceMs || f.lastModified() > now) f.delete()
            }
        } catch (e: Throwable) {
            Log.w(TelemetryQueue.TAG, "log bundle files not cleaned", e)
        }
    }

    // ------------------------------------------------------------------------------------------------ the texts

    /**
     * The cleaning of the bundle: [RepairReportExport.redactor] with the own subscriptions' servers named, the other
     * profiles' names as their server's label, and the values of the secret settings (the keys the settings snapshot
     * masks as `secret`, and the device name) masked too.
     */
    private fun redactor(): ReportRedactor {
        val own = SagerDatabase.groupDao.allGroups().filter(Telemetry::isOwnSubscription).map { it.id }.toSet()
        return RepairReportExport.redactor(own, secretSettings(), hidePorts = true, hideNames = true)
    }

    /** The values of the secret settings, wherever they would show up in a log line. */
    private fun secretSettings(): List<String> {
        val store = DataStore.configurationStore
        val keys = (SnapshotLabels.REGISTRY + SnapshotLabels.KEYS + SnapshotLabels.CROWN)
            .filterValues { it.label == SnapshotLabel.MASK && it.mask == SnapshotMask.SECRET }.keys +
            listOf(Key.DEVICE_NAME, Key.WEBDAV_SERVER, Key.HWID_FALLBACK)
        val values = keys.mapNotNull { key -> runCatching { store.getString(key) }.getOrNull() }.toMutableList()
        // Every HWID the device sends: each group's own field and the effective one (custom params, fallback).
        runCatching {
            for (group in SagerDatabase.groupDao.allGroups()) {
                values += group.subOptions.hwid
                values += Telemetry.effectiveHwid(group)
            }
        }
        return values.mapNotNull { it.trim().takeIf { v -> v.length >= MIN_SETTING_SECRET } }.distinct()
    }

    /** Shorter setting values are not masked: "0", "on", a port would mask every such word of the log. */
    private const val MIN_SETTING_SECRET = 3

    /**
     * The log before cleaning, oldest first: the previous service session, `core.log`, the app's logcat — the newest
     * [LogBundle.RAW_LOG_MAX] bytes of it (the start is cut: the newest lines matter).
     */
    private fun rawLog(): ByteArray {
        val logcat = ("\n===== logcat (this app, last $LOGCAT_LINES lines) =====\n" + logcat()).toByteArray()
        var budget = LogBundle.RAW_LOG_MAX - logcat.size
        val core = if (budget > 0) CoreLog.read(budget.toLong()) else ByteArray(0)
        budget -= core.size
        val previous = if (budget > 0) tailOf(CoreLog.previousFile, budget) else ByteArray(0)
        val out = java.io.ByteArrayOutputStream(previous.size + core.size + logcat.size + 256)
        if (previous.isNotEmpty()) {
            out.write("===== core.log.prev (previous service session) =====\n".toByteArray())
            out.write(previous)
        }
        out.write("\n===== core.log =====\n".toByteArray())
        out.write(core)
        out.write(logcat)
        return LogBundle.tail(out.toByteArray(), LogBundle.RAW_LOG_MAX)
    }

    private fun tailOf(file: File, max: Int): ByteArray = try {
        if (!file.isFile) ByteArray(0) else RandomAccessFile(file, "r").use { raf ->
            val length = raf.length()
            val take = minOf(length, max.toLong()).toInt()
            val bytes = ByteArray(take)
            raf.seek(length - take)
            raf.readFully(bytes)
            if (take < length) LogBundle.tail(bytes, take - 1) else bytes
        }
    } catch (e: Exception) {
        ByteArray(0)
    }

    private fun logcat(): String = try {
        val process = ProcessBuilder("logcat", "-d", "-v", "threadtime", "-t", LOGCAT_LINES.toString())
            .redirectErrorStream(true)
            .start()
        process.inputStream.bufferedReader().use { it.readText() }.also { process.destroy() }
    } catch (e: Exception) {
        "logcat failed: ${e.javaClass.simpleName}"
    }

    /** `ui | bg | watch` of a crash marker's process name (`<package>[:name]`). */
    private fun processOf(name: String): String = when {
        CrashRules.isApp(name) -> "ui"
        name.endsWith(":bg") -> "bg"
        name.endsWith(":watch") -> "watch"
        else -> name.substringAfterLast(':').take(32)
    }
}
