package io.nekohasekai.sagernet.simple.telemetry

import java.io.File

/**
 * The folder of event files (spec «Запись падения без базы данных», design D3, D5): a process that is going down
 * (a crash) or has no database writes its ready event here, never into a database; the next start of UI or `:bg`
 * moves the files into the queue. At most [MAX_FILES] files: a full folder takes no new one (the first events of a
 * crash loop say more than its repeats). Plain java.io, no Android: the crash path must not wait on anything.
 */
class TelemetryEventFiles(private val dir: File) {

    companion object {
        const val MAX_FILES = 10

        /** A file bigger than this is not an event this app wrote (an event is at most 64 KiB, plus its header). */
        const val MAX_FILE_BYTES = TelemetryStore.MAX_EVENT_BYTES + 4 * 1024

        const val SUFFIX = ".event"
        private const val TMP = ".tmp"

        /** A half-written file older than this belongs to a process that died while writing it. */
        const val STALE_TMP_MS = 60_000L

        private val NAME = Regex("[A-Za-z0-9_-]{1,64}")
    }

    private fun events(): Array<File> = dir.listFiles { file -> file.name.endsWith(SUFFIX) && file.isFile } ?: emptyArray()

    fun count(): Int = events().size

    /**
     * Writes [text] as the file of event [name] (its id): written aside, then renamed, so a reader never sees half a
     * file. False when the folder is full, the name is not an id, or the write failed. Never throws.
     */
    fun write(name: String, text: String): Boolean = try {
        if (!NAME.matches(name)) {
            false
        } else {
            dir.mkdirs()
            if (count() >= MAX_FILES) {
                false
            } else {
                val tmp = File(dir, name + TMP)
                tmp.writeText(text, Charsets.UTF_8)
                if (tmp.renameTo(File(dir, name + SUFFIX))) true else {
                    tmp.delete()
                    false
                }
            }
        }
    } catch (e: Throwable) {
        false
    }

    /**
     * Hands each event file's text, oldest first, to [take], and deletes the file once [take] returns true. A file
     * [take] cannot use (unreadable, too big, not an event) must make it return true as well; false keeps the file for
     * the next start (the queue is not available now). Half-written files older than [STALE_TMP_MS] go. Returns the
     * files handled. Never throws.
     */
    fun drain(nowWall: Long, take: (String?) -> Boolean): Int {
        var handled = 0
        try {
            dir.listFiles { file -> file.name.endsWith(TMP) }?.forEach { tmp ->
                if (nowWall - tmp.lastModified() > STALE_TMP_MS) tmp.delete()
            }
            for (file in events().sortedBy { it.lastModified() }) {
                val text = try {
                    if (file.length() > MAX_FILE_BYTES) null else file.readText(Charsets.UTF_8)
                } catch (e: Exception) {
                    null
                }
                if (!take(text)) break
                // The other process may have moved and deleted it at the same time: the queue's unique id keeps one.
                file.delete()
                handled++
            }
        } catch (e: Throwable) {
            // Nothing here may reach the caller; what is left waits for the next start.
        }
        return handled
    }
}
