package io.nekohasekai.sagernet.update

import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import kotlin.coroutines.coroutineContext

/** One channel per lock per process. Closing a competing channel can drop a process's POSIX locks. */
internal class UpdateLock(private val file: File) {
    private val mutex = Mutex()

    suspend fun <T> hold(block: suspend () -> T): T = mutex.withLock {
        RandomAccessFile(file, "rw").use { handle ->
            val channel = handle.channel
            var lock = channel.tryLock()
            while (lock == null) {
                delay(150)
                lock = channel.tryLock()
            }
            try {
                coroutineContext.ensureActive()
                block()
            } finally {
                lock.release()
            }
        }
    }
}

/** Only a verified rename publishes readiness. The lock covers verification and copying into PackageInstaller too. */
internal class UpdateFiles(private val directory: File) {
    private val transfer = UpdateLock(File(directory, "transfer.lock"))

    fun apk(key: String) = File(directory, "$key.apk")

    suspend fun <T> exclusive(block: suspend () -> T): T {
        directory.mkdirs()
        return transfer.hold { block() }
    }

    /** Caller holds the transfer lock. Clean interrupted writes and files left by the old updater. */
    fun prune(key: String?) {
        directory.listFiles()?.forEach {
            if (it.name != "transfer.lock" && (key == null || it.name !in setOf("$key.apk", "$key.part.apk"))) it.delete()
        }
    }

    suspend fun prepare(
        key: String,
        size: Long,
        fetch: (suspend (File, Long) -> Unit)?,
        beforePublish: () -> Unit = {},
        verify: (File) -> Unit,
    ): File {
        prune(key)
        val target = apk(key)
        val part = File(directory, "$key.part.apk")
        if (target.isFile) {
            part.delete()
            validate(target, verify)
            return target
        }
        if (fetch == null) throw IOException("Missing verified APK")
        if (part.length() > size) part.delete()
        if (part.length() < size) {
            if (!enoughSpace(directory.usableSpace, size, part.length())) throw IOException("Insufficient space for APK")
            fetch(part, part.length())
        }
        coroutineContext.ensureActive()
        validate(part, verify)
        coroutineContext.ensureActive()
        beforePublish()
        if (!part.renameTo(target)) throw IOException("Cannot publish verified APK")
        return target
    }

    private fun validate(file: File, verify: (File) -> Unit) {
        try {
            verify(file)
        } catch (e: Exception) {
            file.delete()
            throw e
        }
    }

    companion object {
        fun enoughSpace(free: Long, size: Long, offset: Long) =
            size in 1..512L * 1024 * 1024 && offset in 0..size && free - size + offset >= 8L * 1024 * 1024

        // A server can ignore Range. A fallback route starts at the original request offset too.
        fun resumeAt(status: Int, range: String?, offset: Long, size: Long): Long = when {
            status == 200 -> 0
            status == 206 && offset > 0 && range == "bytes $offset-${size - 1}/$size" -> offset
            else -> throw IOException("Unexpected APK response")
        }
    }
}
