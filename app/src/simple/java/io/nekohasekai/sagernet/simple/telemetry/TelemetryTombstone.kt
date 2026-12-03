package io.nekohasekai.sagernet.simple.telemetry

/**
 * A narrow reader of the protobuf tombstone Android 12+ keeps for a native crash (`ApplicationExitInfo
 * .getTraceInputStream()` of `REASON_CRASH_NATIVE`; design D8): only the fields a `crash` event carries, no protobuf
 * library. Field numbers from AOSP `system/core/debuggerd/proto/tombstone.proto`. Pure: JVM unit tests feed it reference
 * tombstones. Never throws: a damaged or foreign stream gives null or what was read before the damage.
 */
class Tombstone(
    val tid: Int,
    /** Seconds, 0 when absent. */
    val uptimeS: Long,
    val signalNumber: Int,
    val signalName: String,
    val codeName: String,
    /** The fault address, when the signal has one. */
    val faultAddress: Long?,
    val abortMessage: String,
    /** The crashing thread's frames, at most [MAX_FRAMES]. */
    val frames: List<Frame>,
    /** `begin - offset` of the lowest mapping of `libthrone.so`, or null. */
    val throneBase: Long?,
    val throneBuildId: String?,
) {

    class Frame(val relPc: Long, val function: String, val functionOffset: Long, val file: String, val buildId: String) {
        val module: String get() = file.substringAfterLast('/')
    }

    /**
     * A Go panic: the Go runtime aborts itself (SIGABRT, no abort message) and the unwinder stops at its one frame,
     * `runtime.raise` in the core (research #76). The shipped core has no `.symtab`, so on a device the frame has no
     * function name: the rule is SIGABRT + exactly one frame + in `libthrone.so` + a name that is empty or
     * `runtime.raise`. An external `kill -SEGV` gives the same single frame with SIGSEGV (Go re-raises it): not a panic.
     */
    val isGoPanic: Boolean
        get() = signalNumber == 6 && abortMessage.isEmpty() && frames.size == 1 &&
            frames[0].module == THRONE && (frames[0].function.isEmpty() || frames[0].function == "runtime.raise")

    companion object {
        const val THRONE = "libthrone.so"
        const val MAX_FRAMES = 30

        /** Reads [bytes]; null when they are not a tombstone at all. */
        @JvmStatic
        fun parse(bytes: ByteArray): Tombstone? = try {
            parseOrThrow(bytes)
        } catch (e: Exception) {
            null
        }

        private fun parseOrThrow(bytes: ByteArray): Tombstone? {
            val top = Proto(bytes, 0, bytes.size)
            var tid = -1
            var uptime = 0L
            var signal: IntArray? = null
            var signalNumber = 0
            var signalName = ""
            var codeName = ""
            var fault: Long? = null
            var abort = ""
            val threads = HashMap<Int, IntArray>() // thread id -> [start, end) of its Thread message
            var base: Long? = null
            var buildId: String? = null
            var any = false
            while (top.hasMore()) {
                val (field, wire) = top.tag()
                any = true
                when {
                    field == 6 && wire == 0 -> tid = top.varint().toInt()
                    field == 20 && wire == 0 -> uptime = top.varint()
                    field == 14 && wire == 2 -> abort = top.string()
                    field == 10 && wire == 2 -> signal = top.range()
                    field == 16 && wire == 2 -> {
                        val (s, e) = top.range().let { it[0] to it[1] }
                        val entry = Proto(bytes, s, e)
                        var key = -1
                        var value: IntArray? = null
                        while (entry.hasMore()) {
                            val (f, w) = entry.tag()
                            when {
                                f == 1 && w == 0 -> key = entry.varint().toInt()
                                f == 2 && w == 2 -> value = entry.range()
                                else -> entry.skip(w)
                            }
                        }
                        if (value != null) threads[key] = value
                    }

                    field == 17 && wire == 2 -> {
                        val r = top.range()
                        val m = Proto(bytes, r[0], r[1])
                        var begin = 0L
                        var offset = 0L
                        var name = ""
                        var id = ""
                        while (m.hasMore()) {
                            val (f, w) = m.tag()
                            when {
                                f == 1 && w == 0 -> begin = m.varint()
                                f == 3 && w == 0 -> offset = m.varint()
                                f == 7 && w == 2 -> name = m.string()
                                f == 8 && w == 2 -> id = m.string()
                                else -> m.skip(w)
                            }
                        }
                        if (name.endsWith("/$THRONE") || name == THRONE) {
                            val start = begin - offset
                            if (base == null || java.lang.Long.compareUnsigned(start, base!!) < 0) base = start
                            if (buildId == null) buildId = id.takeIf { it.isNotEmpty() }
                        }
                    }

                    else -> top.skip(wire)
                }
            }
            if (!any) return null
            signal?.let { r ->
                val s = Proto(bytes, r[0], r[1])
                var hasFault = false
                var address = 0L
                while (s.hasMore()) {
                    val (f, w) = s.tag()
                    when {
                        f == 1 && w == 0 -> signalNumber = s.varint().toInt()
                        f == 2 && w == 2 -> signalName = s.string()
                        f == 4 && w == 2 -> codeName = s.string()
                        f == 8 && w == 0 -> hasFault = s.varint() != 0L
                        f == 9 && w == 0 -> address = s.varint()
                        else -> s.skip(w)
                    }
                }
                if (hasFault) fault = address
            }
            val frames = ArrayList<Frame>()
            threads[tid]?.let { r ->
                val t = Proto(bytes, r[0], r[1])
                while (t.hasMore() && frames.size < MAX_FRAMES) {
                    val (f, w) = t.tag()
                    if (f == 4 && w == 2) {
                        val fr = t.range()
                        frames += frame(Proto(bytes, fr[0], fr[1]))
                    } else {
                        t.skip(w)
                    }
                }
            }
            return Tombstone(tid, uptime, signalNumber, signalName, codeName, fault, abort, frames, base, buildId)
        }

        private fun frame(p: Proto): Frame {
            var relPc = 0L
            var function = ""
            var offset = 0L
            var file = ""
            var id = ""
            while (p.hasMore()) {
                val (f, w) = p.tag()
                when {
                    f == 1 && w == 0 -> relPc = p.varint()
                    f == 4 && w == 2 -> function = p.string()
                    f == 5 && w == 0 -> offset = p.varint()
                    f == 6 && w == 2 -> file = p.string()
                    f == 8 && w == 2 -> id = p.string()
                    else -> p.skip(w)
                }
            }
            return Frame(relPc, function, offset, file, id)
        }
    }

    /** A protobuf reader over [bytes] from [pos] to [end]; throws on damage (the caller catches). */
    private class Proto(private val bytes: ByteArray, private var pos: Int, private val end: Int) {

        init {
            require(pos in 0..end && end <= bytes.size)
        }

        fun hasMore() = pos < end

        fun tag(): Pair<Int, Int> {
            val key = varint()
            return (key ushr 3).toInt() to (key and 7).toInt()
        }

        fun varint(): Long {
            var result = 0L
            var shift = 0
            while (true) {
                require(pos < end && shift < 64)
                val b = bytes[pos++].toInt()
                result = result or ((b and 0x7f).toLong() shl shift)
                if (b and 0x80 == 0) return result
                shift += 7
            }
        }

        /** The [start, end) of a length-delimited field, skipped over. */
        fun range(): IntArray {
            val length = varint()
            require(length >= 0 && length <= end - pos)
            val start = pos
            pos += length.toInt()
            return intArrayOf(start, pos)
        }

        fun string(): String {
            val r = range()
            return String(bytes, r[0], minOf(r[1] - r[0], 4096), Charsets.UTF_8)
        }

        fun skip(wire: Int) {
            when (wire) {
                0 -> varint()
                1 -> advance(8)
                2 -> range()
                5 -> advance(4)
                else -> throw IllegalArgumentException("wire type $wire")
            }
        }

        private fun advance(n: Int) {
            require(n <= end - pos)
            pos += n
        }
    }
}
