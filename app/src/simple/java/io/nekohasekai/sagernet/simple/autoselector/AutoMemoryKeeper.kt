package io.nekohasekai.sagernet.simple.autoselector

import io.nekohasekai.sagernet.ktx.Logs

/**
 * Keeps the core's memory of «Авто» in [file] ([AutoMemory]). [query] is the core's answer to the revision the file has:
 * the revision now and the memory, empty when there is nothing new.
 */
internal class AutoMemoryKeeper(
    private val query: (known: Long) -> Pair<Long, ByteArray>,
    private val file: Store,
) {
    /** The file; both may throw. */
    interface Store {
        /** null when there is none. */
        fun read(maxBytes: Int): ByteArray?

        /** All of [memory] or, when it fails, what was there before. */
        fun write(memory: ByteArray)
    }

    /** The core's revision the file has. Revisions start over with the process, as this does. */
    private var kept = 0L
    private var askedAtMs: Long? = null

    /** What was kept, empty for nothing. The core checks it and learns anew when it cannot read it. */
    @Synchronized
    fun read(): ByteArray = try {
        file.read(MAX_BYTES)
    } catch (e: Exception) {
        Logs.w(e)
        null
    } ?: ByteArray(0)

    /**
     * Writes what is new. Not more often than every [EVERY_MS] unless [atOnce]. One call at a time: a slower one never
     * writes an older memory over a newer one.
     */
    @Synchronized
    fun keep(nowMs: Long, atOnce: Boolean) {
        val asked = askedAtMs
        if (!atOnce && asked != null && nowMs - asked < EVERY_MS) return
        askedAtMs = nowMs
        val (revision, memory) = query(kept)
        if (memory.isEmpty()) return
        // The core would not read it back.
        if (memory.size > MAX_BYTES) return Logs.w("[Auto selector] what was learned is too big to keep: ${memory.size} bytes")
        file.write(memory)
        kept = revision
    }

    companion object {
        /** About how much is lost when the process is killed; the core notes good work every few minutes only. */
        const val EVERY_MS = 15_000L

        /** The most the core reads (experience.MaxStored). */
        const val MAX_BYTES = 4 shl 20
    }
}
