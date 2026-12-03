package io.nekohasekai.sagernet.simple.telemetry

import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.zip.Deflater
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** Why a Пакет журнала was made (design D9; `LogMeta.reason` of the contract). */
enum class LogReason(@JvmField val wire: String) {
    BUTTON("button"),
    CRASH("crash"),
    REPAIR("repair"),
    REMOTE("remote"),
    ;

    companion object {
        @JvmStatic
        fun of(wire: String?): LogReason? = entries.firstOrNull { it.wire == wire }
    }
}

/**
 * `meta.json` of a Пакет журнала (contract `LogMeta`): [id] is also `Crown-Log-Id`, [identities] also `Crown-Identity`
 * ([LogBundle.headers]): the backend refuses the bundle (400) when they differ. [process]: the process the log speaks of
 * (`ui | bg | watch`; for a crash the crashed one), [exception]: the crash's class, [markedT]: the crash marker's time.
 */
class LogMeta(
    @JvmField val id: String,
    @JvmField val identities: List<TelemetryIdentity>,
    @JvmField val reason: LogReason,
    @JvmField val vc: Long,
    @JvmField val vn: String,
    @JvmField val core: String,
    @JvmField val process: String,
    @JvmField val remoteChangeId: String? = null,
    @JvmField val crashId: String? = null,
    @JvmField val exception: String? = null,
    @JvmField val markedT: Long? = null,
) {
    fun json(): String = JSONObject()
        .put("id", id)
        .put("identities", TelemetryProtocol.identitiesJson(identities))
        .put("reason", reason.wire)
        .put("vc", vc)
        .put("vn", vn)
        .put("core", core)
        .put("process", process)
        .apply {
            remoteChangeId?.let { put("remote_change_id", it) }
            crashId?.let { put("crash_id", it) }
            exception?.let { put("exception", it) }
            markedT?.let { put("marked_t", it) }
        }
        .toString()
}

/**
 * The zip of a Пакет журнала (design D9, spec «Пакет журнала и «Отправить в поддержку»», contract `/v1/logs`): `meta.json`,
 * `log.txt`, for «Починка» `report.json` and `config.json`. At most [MAX_BYTES] compressed: the START of the log is cut
 * (the newest lines stay), never a file of the zip and never the zip structure — the zip is written whole each time.
 * The texts come in already cleaned ([io.nekohasekai.sagernet.simple.repair.ReportRedactor]); nothing here reads the
 * device. Pure: JVM tests cover it.
 */
object LogBundle {

    /** Compressed size of a bundle at most (the backend refuses over 4 MiB). */
    const val MAX_BYTES = 2 * 1024 * 1024

    /** The log taken before cleaning: its newest part (cleaning costs per line; text compresses 5-10x into 2 MiB). */
    const val RAW_LOG_MAX = 3 * 1024 * 1024

    const val META = "meta.json"
    const val LOG = "log.txt"
    const val REPORT = "report.json"
    const val CONFIG = "config.json"

    /** The only names the backend gets (its rule: plain names, no directories, at most 16 files). */
    @JvmField
    val NAMES = listOf(META, LOG, REPORT, CONFIG)

    const val HEADER_IDENTITY = "Crown-Identity"
    const val HEADER_LOG_ID = "Crown-Log-Id"

    /** Rounds of cutting before the log is dropped whole. */
    private const val FIT_ROUNDS = 12

    /** The request headers of [meta]'s bundle: the same pairs and id as its `meta.json`. */
    @JvmStatic
    fun headers(meta: LogMeta): Map<String, String> = linkedMapOf(
        HEADER_IDENTITY to TelemetryProtocol.identitiesJson(meta.identities).toString(),
        HEADER_LOG_ID to meta.id,
    )

    /** The headers for a stored bundle: from its stored pairs (those its `meta.json` was written with). */
    @JvmStatic
    fun headers(id: String, identities: List<TelemetryIdentity>): Map<String, String> = linkedMapOf(
        HEADER_IDENTITY to TelemetryProtocol.identitiesJson(identities).toString(),
        HEADER_LOG_ID to id,
    )

    /**
     * The newest part of [bytes] of at most [max] bytes, starting at a whole line, with a first line saying how much went.
     * UTF-8 safe: `\n` is never inside a multibyte character.
     */
    @JvmStatic
    fun tail(bytes: ByteArray, max: Int): ByteArray {
        if (bytes.size <= max) return bytes
        var start = bytes.size - max.coerceAtLeast(0)
        if (start > 0 && bytes[start - 1] != '\n'.code.toByte()) {
            while (start < bytes.size && bytes[start] != '\n'.code.toByte()) start++
            if (start < bytes.size) start++
        }
        val marker = "[$start bytes of older log lines cut]\n".toByteArray()
        return marker + bytes.copyOfRange(start, bytes.size)
    }

    /** One zip of [entries] in this order, deflated, plain names. */
    @JvmStatic
    fun zip(entries: List<Pair<String, ByteArray>>): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zip ->
            zip.setLevel(Deflater.BEST_COMPRESSION)
            for ((name, bytes) in entries) {
                require(name in NAMES) { "not a bundle file: $name" }
                zip.putNextEntry(ZipEntry(name))
                zip.write(bytes)
                zip.closeEntry()
            }
        }
        return out.toByteArray()
    }

    /**
     * The bundle of [meta], the cleaned [log] and the cleaned [extra] files (`report.json`, `config.json`), at most
     * [maxBytes]: the log loses lines from its start until the zip fits. Null when it does not fit even without the log
     * (then there is no bundle).
     */
    @JvmStatic
    @JvmOverloads
    fun assemble(meta: LogMeta, log: String, extra: List<Pair<String, String>> = emptyList(), maxBytes: Int = MAX_BYTES): ByteArray? {
        val head = listOf(META to meta.json().toByteArray(Charsets.UTF_8))
        val tailFiles = extra.map { (name, text) -> name to text.toByteArray(Charsets.UTF_8) }
        val full = log.toByteArray(Charsets.UTF_8)
        var keep = full.size
        repeat(FIT_ROUNDS) {
            val zip = zip(head + (LOG to tail(full, keep)) + tailFiles)
            if (zip.size <= maxBytes) return zip
            if (keep == 0) return null
            // In proportion with a margin, and at least an eighth less each round, so the rounds end.
            val scaled = (keep.toDouble() * maxBytes / zip.size * 0.9).toInt()
            keep = minOf(scaled, keep - keep / 8 - 1).coerceAtLeast(0)
        }
        val zip = zip(head + (LOG to tail(full, 0)) + tailFiles)
        return zip.takeIf { it.size <= maxBytes }
    }
}

/**
 * The pending Пакет журнала in `telemetry.db` (design D5: "метаданные ожидающего Пакета журнала"; one, at most 7 days)
 * and the answer to the last one sent. The zip itself is a file next to the queue ([TelemetryLogs]); this is the state
 * only. Pure over [TelemetryStore]: every function is one transaction, JVM tests run it on a real SQLite.
 */
object LogBundles {

    /** The pending bundle (JSON of [Pending]); absent: none waits. */
    const val KEY_PENDING = "log_pending"

    /** The answer to the last bundle that left the queue (JSON of [Last]). */
    const val KEY_LAST = "log_last"

    /** A bundle waits at most this long (spec: "не дольше 7 дней"). */
    const val MAX_AGE_MS = TelemetryStore.MAX_AGE_MS

    /** [file]: its name in the bundle folder; [triedT]: when an attempt last tried to send it (wall ms). */
    data class Pending(
        val id: String,
        val file: String,
        val t: Long,
        val size: Long,
        val reason: String,
        val identities: List<TelemetryIdentity>,
        val triedT: Long? = null,
    ) {
        fun json(): String = JSONObject()
            .put("id", id).put("file", file).put("t", t).put("size", size).put("reason", reason)
            .put("identities", TelemetryProtocol.identitiesJson(identities))
            .apply { triedT?.let { put("tried_t", it) } }
            .toString()

        companion object {
            @JvmStatic
            fun parse(text: String?): Pending? = try {
                text?.let { JSONObject(it) }?.let { o ->
                    Pending(
                        id = o.getString("id"),
                        file = o.getString("file"),
                        t = o.getLong("t"),
                        size = o.optLong("size"),
                        reason = o.optString("reason"),
                        identities = TelemetryProtocol.parsePairs(o.optJSONArray("identities")?.toString()),
                        triedT = if (o.has("tried_t")) o.optLong("tried_t") else null,
                    )
                }
            } catch (e: Exception) {
                null
            }
        }
    }

    /** The backend's answer to bundle [id]: its short number [logId] (200), or the [code] it was refused with. */
    data class Last(val id: String, val t: Long, val logId: String?, val code: Int?) {
        fun json(): String = JSONObject().put("id", id).put("t", t)
            .apply {
                logId?.let { put("log_id", it) }
                code?.let { put("code", it) }
            }.toString()

        companion object {
            @JvmStatic
            fun parse(text: String?): Last? = try {
                text?.let { JSONObject(it) }?.let { o ->
                    Last(
                        o.getString("id"), o.getLong("t"),
                        o.optString("log_id").takeIf { it.isNotEmpty() },
                        if (o.has("code")) o.getInt("code") else null,
                    )
                }
            } catch (e: Exception) {
                null
            }
        }
    }

    @JvmStatic
    fun pending(store: TelemetryStore): Pending? = Pending.parse(store.get(KEY_PENDING))

    @JvmStatic
    fun last(store: TelemetryStore): Last? = Last.parse(store.get(KEY_LAST))

    /** [pending] becomes the one waiting bundle; returns the one it replaces (its file is the caller's to delete). */
    @JvmStatic
    fun put(store: TelemetryStore, pending: Pending): Pending? = store.transaction {
        val old = pending(store)
        store.put(KEY_PENDING, pending.json())
        old?.takeIf { it.id != pending.id || it.file != pending.file }
    }

    /** Older than [MAX_AGE_MS] at [now], or a clock that went back past its making by as much. */
    @JvmStatic
    fun expired(pending: Pending, now: Long): Boolean = now - pending.t > MAX_AGE_MS || now < pending.t - MAX_AGE_MS

    /** An attempt tried bundle [id] at [now] and it stays (507, another code, no answer). */
    @JvmStatic
    fun tried(store: TelemetryStore, id: String, now: Long) = store.transaction {
        val current = pending(store) ?: return@transaction
        if (current.id == id) store.put(KEY_PENDING, current.copy(triedT = now).json())
    }

    /**
     * An attempt that began at [startedAt] ended at [now]: the pending bundle stored before it began and still pending
     * was tried, whether the attempt reached step 4 or stopped earlier (no network, 429/503, Retry-After, telemetry
     * off). Its button then says «Отправим, когда появится связь» instead of waiting out its time. A bundle stored
     * during the attempt is left alone: the next attempt is its own.
     */
    @JvmStatic
    fun attemptEnded(store: TelemetryStore, startedAt: Long, now: Long) = store.transaction {
        val current = pending(store) ?: return@transaction
        if (current.t <= startedAt) store.put(KEY_PENDING, current.copy(triedT = now).json())
    }

    /**
     * Bundle [id] leaves the queue: [logId] on a 200, [code] when refused (400, 403, 413, 429), neither when it expired
     * or its file is gone. It leaves only if it is still the pending one (a newer bundle may have replaced it meanwhile:
     * the newer one stays); the answer is kept either way, for a button still waiting for [id]. Returns whether it left.
     */
    @JvmStatic
    fun done(store: TelemetryStore, id: String, now: Long, logId: String?, code: Int?): Boolean = store.transaction {
        if (logId != null || code != null) store.put(KEY_LAST, Last(id, now, logId, code).json())
        if (pending(store)?.id != id) return@transaction false
        store.put(KEY_PENDING, null)
        true
    }

    /** Clears the pending bundle (the farewell ended); returns it, for its file. */
    @JvmStatic
    fun clear(store: TelemetryStore): Pending? = store.transaction {
        pending(store).also { store.put(KEY_PENDING, null) }
    }

    /** What the button waiting for bundle [id] (made at [since]) sees now. */
    sealed class Outcome {
        object Waiting : Outcome()

        data class Sent(val logId: String) : Outcome()

        data class Refused(val code: Int) : Outcome()

        /** Tried by an attempt and still waiting (507, no answer), or no longer the pending one: "when online". */
        object Later : Outcome()
    }

    @JvmStatic
    fun outcome(store: TelemetryStore, id: String, since: Long): Outcome = store.transaction {
        val last = last(store)
        if (last != null && last.id == id) {
            return@transaction when {
                last.logId != null -> Outcome.Sent(last.logId)
                last.code != null -> Outcome.Refused(last.code)
                else -> Outcome.Later
            }
        }
        val pending = pending(store)
        when {
            pending == null || pending.id != id -> Outcome.Later
            pending.triedT != null && pending.triedT >= since -> Outcome.Later
            else -> Outcome.Waiting
        }
    }
}
