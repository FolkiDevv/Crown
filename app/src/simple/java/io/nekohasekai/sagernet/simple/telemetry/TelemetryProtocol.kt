package io.nekohasekai.sagernet.simple.telemetry

import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.zip.GZIPOutputStream

/**
 * The client side of the backend contract (design D10, openapi.yaml of this change, a copy of `crown-telemetry`'s
 * `contract/openapi.yaml`): how a packet is built and what each answer means. Pure: the JVM tests run it on the
 * reference JSON of the contract.
 */
object TelemetryProtocol {

    /** `schema` of the envelope and the events this client writes. */
    const val SCHEMA = 1

    /**
     * A packet: at most 500 events (spec «Конверт пакета и события»), and kept well under the backend's body ceilings
     * of 1 MiB uncompressed and 256 KiB gzipped (contract `/v1/events`): at most 960 KiB of JSON (a margin of one whole
     * event) and 64 KiB gzipped. The gzip cap also keeps a packet within the backend's time limit on the body (503 when
     * it has not come in 10 s): 64 KiB in 10 s needs about 6.4 KiB/s (≈ 52 kbit/s), so a slow mobile link still moves
     * the queue. A packet whose gzip is over [MAX_GZIP_BYTES] is halved until it fits; a single event always goes
     * (≤ 64 KiB as JSON, far under every ceiling).
     */
    const val MAX_EVENTS = 500
    const val MAX_BYTES = 960 * 1024
    const val MAX_GZIP_BYTES = 64 * 1024

    /**
     * JSON values in a packet ([values]). The protection on the proxy before the backend refused a body of more than
     * 1000 of them (403, issue #183: about 60 events), so a packet stays under that; a single event always goes.
     */
    const val MAX_VALUES = 900

    /** Identity pairs per request (contract `BatchHeader.identities`, `SyncRequest.identities`: `maxItems: 16`). */
    const val MAX_IDENTITIES = 16

    private val SUB = Regex("^[0-9a-f]{64}$")
    private val HWID = Regex("^[a-zA-Z0-9=-]{10,64}$")

    /** An error answer is read up to this much (its body is a tiny JSON); a 200 of `/v1/sync` up to [MAX_SYNC_BYTES]. */
    const val MAX_ERROR_BYTES = 4 * 1024
    const val MAX_SYNC_BYTES = 256 * 1024

    /** The "code" of a request that got no HTTP answer. */
    const val NO_ANSWER = 0

    /** `Retry-After` is cut to a day (contract `RetryAfter`). */
    const val MAX_RETRY_AFTER_S = 24L * 60 * 60

    /**
     * The packet header (contract `BatchHeader`), the same for every packet of one attempt but `vc`/`vn`/`core`.
     * [route]: the route of the request that carries it ([TelemetryPath.wire]); the sender always sets it, null only
     * leaves the optional field out.
     */
    class Header(
        @JvmField val identities: List<TelemetryIdentity>,
        @JvmField val vc: Long,
        @JvmField val vn: String,
        @JvmField val core: String,
        @JvmField val sdk: Int,
        @JvmField val manufacturer: String,
        @JvmField val model: String,
        @JvmField val abi: String,
        @JvmField val sentT: Long,
        @JvmField val sentMono: Long,
        @JvmField val boot: Int,
        @JvmField val route: TelemetryPath? = null,
    ) {
        /** The same header for a request on [path]. */
        fun on(path: TelemetryPath): Header =
            Header(identities, vc, vn, core, sdk, manufacturer, model, abi, sentT, sentMono, boot, path)

        fun json(): JSONObject = JSONObject()
            .put("schema", SCHEMA)
            .put("identities", identitiesJson(identities))
            .put("vc", vc)
            .put("vn", vn.take(64))
            .put("core", core.take(64))
            .put("sdk", sdk)
            .put("manufacturer", manufacturer.take(64))
            .put("model", model.take(64))
            .put("abi", abi.take(32))
            .put("sent_t", sentT)
            .put("sent_mono", sentMono)
            .put("boot", boot)
            .apply { if (route != null) put("route", route.wire) }
    }

    /**
     * The pairs a request may carry (contract `Identity`): `sub` 64 lowercase hex, `hwid` `[a-zA-Z0-9=-]{10,64}`, no
     * repeats, at most [MAX_IDENTITIES]. A pair outside the contract (a HWID the user typed, such as `my phone`) would
     * make the backend refuse the whole packet (400), which deletes the events: it is left out instead.
     */
    @JvmStatic
    fun sendable(identities: List<TelemetryIdentity>): List<TelemetryIdentity> =
        identities.filter { SUB.matches(it.sub) && HWID.matches(it.hwid) }.distinct().take(MAX_IDENTITIES)

    @JvmStatic
    fun identitiesJson(identities: List<TelemetryIdentity>): JSONArray {
        val array = JSONArray()
        for (identity in sendable(identities)) array.put(JSONObject().put("sub", identity.sub).put("hwid", identity.hwid))
        return array
    }

    /** The stored pairs ([TelemetryStore.pairs]) back as identities; malformed entries are skipped. */
    @JvmStatic
    fun parsePairs(json: String?): List<TelemetryIdentity> {
        if (json.isNullOrEmpty()) return emptyList()
        return try {
            val array = JSONArray(json)
            (0 until array.length()).mapNotNull { i ->
                val item = array.optJSONObject(i) ?: return@mapNotNull null
                val sub = item.optString("sub")
                val hwid = item.optString("hwid")
                if (sub.isEmpty() || hwid.isEmpty()) null else TelemetryIdentity(sub, hwid)
            }.let(::sendable)
        } catch (e: Exception) {
            emptyList()
        }
    }

    /**
     * One packet ready to go: its JSON [bytes], the same [gzip]ped (what is sent) and the `seq` of the events in it,
     * built for the route of its [header].
     */
    class Packet internal constructor(
        @JvmField val bytes: ByteArray,
        @JvmField val gzip: ByteArray,
        @JvmField val seqs: List<Long>,
        @JvmField val header: Header,
        private val events: List<JSONObject>,
    ) {
        /**
         * The same events for a request on [path]: this packet when it was built for [path], else rebuilt with that
         * `route` (a farewell's first packet is built before a path answered). The size limits are not applied again:
         * the routes differ by a few bytes, and [MAX_BYTES] and [MAX_GZIP_BYTES] keep margins of tens of KiB.
         */
        fun on(path: TelemetryPath): Packet {
            if (header.route == path) return this
            val routed = header.on(path)
            val bytes = routed.json().put("events", JSONArray(events)).toString().toByteArray(Charsets.UTF_8)
            return Packet(bytes, gzip(bytes), seqs, routed, events)
        }
    }

    /**
     * The packet of the oldest events of one app version from [rows] (oldest first, all of the same `vc` as the
     * header): as many as fit [maxEvents] ([PacketSplit]), [MAX_VALUES], [MAX_BYTES] of JSON and [MAX_GZIP_BYTES]
     * gzipped. An event whose body does not parse is left out and its `seq` returned in [broken] (the caller drops it as
     * rejected). Null when nothing fits (no rows, or a single event over [MAX_BYTES] with the header).
     */
    @JvmStatic
    fun packet(header: Header, rows: List<QueueRow>, broken: MutableList<Long> = mutableListOf(), maxEvents: Int = MAX_EVENTS): Packet? {
        val base = header.json()
        // Size accounting without re-serializing for each event: `{"…header…","events":[` + events joined by `,` + `]}`.
        val headerBytes = base.toString().toByteArray(Charsets.UTF_8).size + ",\"events\":[]".length
        var total = headerBytes
        var valueCount = values(base) + 1 // the `events` array itself
        val events = ArrayList<JSONObject>()
        val seqs = ArrayList<Long>()
        for (row in rows) {
            if (seqs.size >= maxEvents) break
            val event = try {
                JSONObject(row.body).put("seq", row.seq)
            } catch (e: Exception) {
                broken += row.seq
                continue
            }
            val size = event.toString().toByteArray(Charsets.UTF_8).size + if (seqs.isEmpty()) 0 else 1
            if (total + size > MAX_BYTES) break
            val count = values(event)
            if (seqs.isNotEmpty() && valueCount + count > MAX_VALUES) break
            total += size
            valueCount += count
            events += event
            seqs += row.seq
        }
        var count = seqs.size
        while (count > 0) {
            val bytes = header.json().put("events", JSONArray(events.subList(0, count))).toString().toByteArray(Charsets.UTF_8)
            val gzip = gzip(bytes)
            if (gzip.size <= MAX_GZIP_BYTES || count == 1) return Packet(bytes, gzip, seqs.subList(0, count).toList(), header, events.subList(0, count).toList())
            count /= 2
        }
        return null
    }

    /** The JSON values in [json], objects and arrays counted too (so never fewer than the proxy counts). */
    @JvmStatic
    fun values(json: Any?): Int = 1 + when (json) {
        is JSONObject -> json.keys().asSequence().sumOf { values(json.opt(it)) }
        is JSONArray -> (0 until json.length()).sumOf { values(json.opt(it)) }
        else -> 0
    }

    @JvmStatic
    fun gzip(bytes: ByteArray): ByteArray {
        val out = ByteArrayOutputStream(bytes.size / 4 + 64)
        GZIPOutputStream(out).use { it.write(bytes) }
        return out.toByteArray()
    }

    /** The `/v1/sync` request (contract `SyncRequest`) on [route] (the sender always sets it; null leaves it out). */
    @JvmStatic
    fun syncRequest(identities: List<TelemetryIdentity>, vc: Long, lastN: Long, route: TelemetryPath? = null): ByteArray = JSONObject()
        .put("schema", SCHEMA)
        .put("identities", identitiesJson(identities))
        .put("vc", vc)
        .put("last_n", lastN.coerceAtLeast(0))
        .apply { if (route != null) put("route", route.wire) }
        .toString().toByteArray(Charsets.UTF_8)

    /**
     * The `/v1/sync` body as sent: [syncRequest] gzipped (`Content-Encoding: gzip` is required, like `/v1/events`;
     * a plain body gets 400). At most 16 pairs keep it far under the 16 KiB limit.
     */
    @JvmStatic
    fun syncBody(identities: List<TelemetryIdentity>, vc: Long, lastN: Long, route: TelemetryPath? = null): ByteArray =
        gzip(syncRequest(identities, vc, lastN, route))

    // ------------------------------------------------------------------------------------------------ answers

    /** A whole HTTP answer: the code, the body (capped) and `Retry-After` as given. */
    class Answer(@JvmField val code: Int, @JvmField val body: String?, @JvmField val retryAfter: String?)

    /** The 200 body of `/v1/events` (contract `IngestResult`). */
    data class IngestResult(val accepted: Long, val duplicates: Long, val dropped: Long)

    /**
     * [body] as `{accepted, duplicates, dropped}`: a JSON object whose three counts are non-negative integers; null for
     * anything else (an HTML page of a proxy on the way, an empty body). Only a parsed body deletes events (D10, D14).
     */
    @JvmStatic
    fun parseIngest(body: String?): IngestResult? {
        if (body.isNullOrBlank()) return null
        return try {
            val json = JSONObject(body)
            fun count(key: String): Long? {
                val value = json.opt(key)
                if (value !is Number) return null
                val long = value.toLong()
                if (long < 0 || value.toDouble() != long.toDouble()) return null
                return long
            }
            IngestResult(count("accepted") ?: return null, count("duplicates") ?: return null, count("dropped") ?: return null)
        } catch (e: Exception) {
            null
        }
    }

    /** One change of `/v1/sync` exactly as sent (contract `SignedChange`); C7 verifies and applies it. */
    data class SignedChange(val kid: String, val payload: String, val sig: String)

    /** [body] as `{changes: [...]}` (contract `SyncResponse`); null when it is not one. Entries that are not three strings are skipped. */
    @JvmStatic
    fun parseSync(body: String?): List<SignedChange>? {
        if (body.isNullOrBlank()) return null
        return try {
            val changes = JSONObject(body).optJSONArray("changes") ?: return null
            (0 until minOf(changes.length(), 50)).mapNotNull { i ->
                val item = changes.optJSONObject(i) ?: return@mapNotNull null
                val kid = item.opt("kid") as? String ?: return@mapNotNull null
                val payload = item.opt("payload") as? String ?: return@mapNotNull null
                val sig = item.opt("sig") as? String ?: return@mapNotNull null
                SignedChange(kid, payload, sig)
            }
        } catch (e: Exception) {
            null
        }
    }

    /** The `error` code of an error body (`{"error":"…"}`), cut to 64 safe characters; null when there is none. */
    @JvmStatic
    fun errorCode(body: String?): String? {
        if (body.isNullOrBlank()) return null
        return try {
            (JSONObject(body).opt("error") as? String)?.filter { it.isLetterOrDigit() || it == '_' }?.take(64)?.ifEmpty { null }
        } catch (e: Exception) {
            null
        }
    }

    /** `Retry-After` in seconds, cut to a day; null when absent or not a positive integer (then the normal pause). */
    @JvmStatic
    fun retryAfterSeconds(value: String?): Long? {
        val seconds = value?.trim()?.toLongOrNull() ?: return null
        if (seconds <= 0) return null
        return minOf(seconds, MAX_RETRY_AFTER_S)
    }

    /** What the client does with a packet of events after an answer (D10, spec «Порядок попытки и ответы backend»). */
    sealed class EventsReaction {
        /** 200 with a parsed body: delete exactly the sent events. */
        data class Delivered(val result: IngestResult) : EventsReaction()

        /** 400, 413, 422: delete the events, count them in `queue_dropped.rejected`, log the code. */
        data class Rejected(val code: Int, val error: String?) : EventsReaction()

        /** 429, 503: keep the events and send nothing before [seconds] (null: the normal pause). */
        data class Wait(val code: Int, val error: String?, val seconds: Long?) : EventsReaction()

        /**
         * 403 without an error code of the contract: not the backend but the protection on the proxy before it, which may
         * refuse a packet for its size. Keep the events and send fewer at once ([PacketSplit]).
         */
        data class Refused(val code: Int) : EventsReaction()

        /** Any other code, or a 200 without a parsed body: keep the events, try again with the normal pause. */
        data class Keep(val code: Int, val error: String?) : EventsReaction()
    }

    /**
     * [answer] null: no whole HTTP answer came (a connection error, a reset, a timeout, during or after the body was
     * sent). The backend may or may not have stored the packet (an answer lost to a reset), so this is a 503 without
     * `Retry-After`: the events stay and the attempt ends with the normal pause; never delivered, never dropped (the
     * backend drops repeats by event `id`).
     */
    @JvmStatic
    fun eventsReaction(answer: Answer?): EventsReaction = if (answer == null) EventsReaction.Wait(NO_ANSWER, null, null) else when (answer.code) {
        200 -> parseIngest(answer.body)?.let { EventsReaction.Delivered(it) } ?: EventsReaction.Keep(200, null)
        400, 413, 422 -> EventsReaction.Rejected(answer.code, errorCode(answer.body))
        429, 503 -> EventsReaction.Wait(answer.code, errorCode(answer.body), retryAfterSeconds(answer.retryAfter))
        403 -> errorCode(answer.body)?.let { EventsReaction.Keep(403, it) } ?: EventsReaction.Refused(403)
        else -> EventsReaction.Keep(answer.code, errorCode(answer.body))
    }

    /**
     * How one attempt gets past [EventsReaction.Refused]: a refused packet goes again with half its events; an event
     * refused alone is set [aside] until the next attempt, so it does not hold up the ones after it. Two events refused
     * alone in a row, nothing delivered between them: everything is refused, the attempt ends.
     */
    class PacketSplit {
        var maxEvents = MAX_EVENTS
            private set
        val aside = LinkedHashSet<Long>()
        private var refusedAlone = false

        fun delivered() {
            refusedAlone = false
            maxEvents = minOf(MAX_EVENTS, maxEvents * 2)
        }

        /** The packet of [seqs] was refused; whether the attempt goes on. */
        fun refused(seqs: List<Long>): Boolean {
            if (seqs.size > 1) {
                maxEvents = seqs.size / 2
                return true
            }
            aside += seqs
            val goOn = !refusedAlone
            refusedAlone = true
            return goOn
        }
    }

    /** What the attempt does after the answer of `/v1/sync` (D10). */
    sealed class SyncReaction {
        /** 200 with a parsed body: hand the changes to the apply step (C7), go on. */
        data class Changes(val changes: List<SignedChange>) : SyncReaction()

        /** 429, 503: the attempt ends here and nothing is sent before [seconds] (null: the normal pause). */
        data class Stop(val code: Int, val error: String?, val seconds: Long?) : SyncReaction()

        /** Any other code (a 200 without a parsed body too): the route works, the step is skipped, the attempt goes on. */
        data class Skip(val code: Int, val error: String?) : SyncReaction()
    }

    @JvmStatic
    fun syncReaction(answer: Answer): SyncReaction = when (answer.code) {
        200 -> parseSync(answer.body)?.let { SyncReaction.Changes(it) } ?: SyncReaction.Skip(200, null)
        429, 503 -> SyncReaction.Stop(answer.code, errorCode(answer.body), retryAfterSeconds(answer.retryAfter))
        else -> SyncReaction.Skip(answer.code, errorCode(answer.body))
    }

    /** What the client does with the pending log package after an answer of `/v1/logs` (D10; the package itself is C8). */
    sealed class LogReaction {
        data class Accepted(val logId: String) : LogReaction()

        /** 400, 403, 413, 429: delete the package, a line in the log. */
        data class Dropped(val code: Int, val error: String?) : LogReaction()

        /** 507 and anything else (a 200 without a parsed body too): the package waits for the next attempt (≤ 7 days). */
        data class Keep(val code: Int, val error: String?) : LogReaction()
    }

    @JvmStatic
    fun logReaction(answer: Answer): LogReaction = when (answer.code) {
        200 -> try {
            (JSONObject(answer.body ?: "").opt("log_id") as? String)?.takeIf { it.isNotEmpty() && it.length <= 64 }
                ?.let { LogReaction.Accepted(it) } ?: LogReaction.Keep(200, null)
        } catch (e: Exception) {
            LogReaction.Keep(200, null)
        }
        400, 403, 413, 429 -> LogReaction.Dropped(answer.code, errorCode(answer.body))
        else -> LogReaction.Keep(answer.code, errorCode(answer.body))
    }
}
