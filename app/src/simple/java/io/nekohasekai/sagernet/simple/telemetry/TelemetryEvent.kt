package io.nekohasekai.sagernet.simple.telemetry

import org.json.JSONObject
import java.security.SecureRandom

/**
 * One telemetry event before it is queued (spec «Конверт пакета и события»): the envelope fields every event has and
 * the type's own [fields]. The queue assigns `seq`; the sender adds it. [net] is the network context of the envelope
 * ([TelemetryQueue.event] reads it; null only until the telemetry thread stamps an event built on the main thread).
 */
class TelemetryEvent(
    /** Random 128 bits in hex ([newId]), or a hash for events read from the system's exit records (C3). */
    @JvmField val id: String,
    @JvmField val type: String,
    /** `ui`, `bg` or `watch` (only in event files written by `:watch`). */
    @JvmField val process: String,
    @JvmField val t: Long,
    @JvmField val mono: Long,
    @JvmField val boot: Int,
    /** versionCode of the app that recorded it. */
    @JvmField val vc: Long,
    @JvmField val fields: JSONObject = JSONObject(),
    @JvmField val net: NetContext? = null,
) {

    /** This event with the network context [context]. */
    fun withNet(context: NetContext): TelemetryEvent = TelemetryEvent(id, type, process, t, mono, boot, vc, fields, context)

    /** The event JSON as it goes into a packet, without `seq`. Envelope keys win over the same keys in [fields]. */
    fun body(): String {
        val json = JSONObject(fields.toString())
        json.put("id", id)
        json.put("type", type)
        json.put("t", t)
        json.put("mono", mono)
        json.put("boot", boot)
        json.put("process", process)
        net?.let { json.put("net", it.json()) }
        return json.toString()
    }

    fun queued(): QueuedEvent = QueuedEvent(id, vc, t, mono, boot, body())

    /** The text of this event's file in [TelemetryEventFiles]. */
    fun fileText(): String = JSONObject().put("vc", vc).put("event", JSONObject(body())).toString()

    companion object {

        private val random by lazy { SecureRandom() }

        /** A random 128-bit id, 32 lowercase hex digits. */
        @JvmStatic
        fun newId(): String {
            val bytes = ByteArray(16)
            random.nextBytes(bytes)
            return bytes.joinToString("") { "%02x".format(it.toInt() and 0xff) }
        }

        /**
         * The queued form of an event file's [text]; null when it is not one (then the file is dropped). The file
         * comes from this app's own folder, but a damaged or foreign file must not reach the queue.
         */
        @JvmStatic
        fun fromFile(text: String?): QueuedEvent? {
            if (text == null) return null
            return try {
                val root = JSONObject(text)
                val event = root.getJSONObject("event")
                val id = event.getString("id")
                if (id.isEmpty() || id.length > 64 || event.optString("type").isEmpty()) return null
                QueuedEvent(
                    id = id,
                    vc = root.getLong("vc"),
                    t = event.getLong("t"),
                    mono = event.getLong("mono"),
                    boot = event.getInt("boot"),
                    body = event.toString(),
                )
            } catch (e: Exception) {
                null
            }
        }
    }
}
