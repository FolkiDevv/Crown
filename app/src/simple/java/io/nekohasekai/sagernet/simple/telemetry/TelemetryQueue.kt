package io.nekohasekai.sagernet.simple.telemetry

import android.database.sqlite.SQLiteAccessPermException
import android.database.sqlite.SQLiteCantOpenDatabaseException
import android.database.sqlite.SQLiteDatabaseLockedException
import android.database.sqlite.SQLiteException
import android.database.sqlite.SQLiteFullException
import android.database.sqlite.SQLiteOutOfMemoryException
import android.database.sqlite.SQLiteReadOnlyDatabaseException
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import io.nekohasekai.sagernet.BuildConfig
import io.nekohasekai.sagernet.SagerNet
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The telemetry queue on the device (design D3, D5, ADR 0004; spec «Очередь телеметрии»): `telemetry.db` in WAL mode,
 * opened by the UI and `:bg` (never by `:watch`), outside every backup, and the folder of event files.
 *
 * The write API for the event sources of C3-C5:
 * - [event] stamps a new event with the envelope of this process and moment;
 * - [record] queues it: one insert, no buffer in memory, nothing thrown; from the main thread the insert runs at once on
 *   the telemetry thread, so the UI never waits on the file;
 * - [recordFile] is for a process going down or without its database: a file, no database at all.
 * Everything here works before `sager_net.db` opens and when it failed to open: it reads neither that database nor
 * the settings (and logs with android.util.Log, since Logs reads the settings). Without a backend address in the build
 * nothing happens at all and no file is created.
 */
object TelemetryQueue {

    const val TAG = "CrownTelemetry"
    const val DB_NAME = "telemetry.db"
    private const val FILES_DIR = "telemetry-events"

    /** A failed open (not a corruption: a lock, a full disk) is tried again after this long, not on every event. */
    private const val REOPEN_AFTER_MS = 10_000L

    /** The telemetry thread: main-thread writes, the start-up work and the flag reconciliation run here in order. */
    @JvmStatic
    val executor: ExecutorService by lazy {
        Executors.newSingleThreadExecutor { runnable -> Thread(runnable, "crown-telemetry").apply { isDaemon = true } }
    }


    /** `ui`, `bg`, `watch`, or null for another process (none writes). */
    @JvmStatic
    val process: String? by lazy {
        val name = SagerNet.application.process
        when {
            name == BuildConfig.APPLICATION_ID -> "ui"
            name.endsWith(":bg") -> "bg"
            name.endsWith(":watch") -> "watch"
            else -> null
        }
    }

    /** This process may write to the queue: a build with telemetry, UI or `:bg` (spec: `:watch` never does). */
    private val writer: Boolean get() = Telemetry.configured && (process == "ui" || process == "bg")

    // ------------------------------------------------------------------------------------------------ write API

    @JvmStatic
    fun now(): TelemetryNow = TelemetryNow(System.currentTimeMillis(), SystemClock.elapsedRealtime(), bootCount())

    /** `Settings.Global.BOOT_COUNT` (API 24+), -1 when it cannot be read. */
    @JvmStatic
    fun bootCount(): Int = try {
        Settings.Global.getInt(SagerNet.application.contentResolver, Settings.Global.BOOT_COUNT, -1)
    } catch (e: Exception) {
        -1
    }

    /**
     * A new event of [type] recorded now by this process, with a random id unless [id] is given, and the network context
     * of this moment ([TelemetryNet]). On the main thread the context is left for the telemetry thread to stamp right
     * before the insert ([recordNow]) or the file ([recordFile]); a build without telemetry reads no network.
     */
    @JvmStatic
    @JvmOverloads
    fun event(type: String, fields: org.json.JSONObject = org.json.JSONObject(), id: String = TelemetryEvent.newId()): TelemetryEvent {
        val now = now()
        val net = if (Telemetry.configured && process != null) TelemetryNet.now() else null
        return TelemetryEvent(id, type, process ?: "ui", now.t, now.mono, now.boot, BuildConfig.VERSION_CODE.toLong(), fields, net)
    }

    /**
     * Queues [event] when telemetry is on (an own subscription is stored). Never throws. Off the main thread the insert is
     * done when this returns; on the main thread it is handed to the telemetry thread at once.
     */
    @JvmStatic
    fun record(event: TelemetryEvent) {
        if (!writer) return
        if (Looper.myLooper() == Looper.getMainLooper()) {
            try {
                executor.execute { recordNow(event) }
            } catch (e: Throwable) {
                Log.w(TAG, "telemetry write not started", e)
            }
        } else {
            recordNow(event)
        }
    }

    /**
     * [record] on the calling thread, with what became of the event; null when the queue cannot be used. [happenedAt]:
     * wall ms of what an event made later tells of (an exit record), see [TelemetryStore.insert].
     */
    @JvmStatic
    fun recordNow(event: TelemetryEvent, happenedAt: Long? = null): TelemetryStore.Insert? {
        if (!writer) return null
        val queued = try {
            // An event built on the main thread gets its network context here, off it.
            (if (event.net == null) event.withNet(TelemetryNet.read()) else event).queued()
        } catch (e: Throwable) {
            Log.w(TAG, "telemetry event not serialized", e)
            return null
        }
        var trigger = false
        val result = withStore { store ->
            store.insert(queued, now(), happenedAt).also {
                // C6: 500 events waiting start an attempt (decided inside the lock, scheduled after it).
                if (it == TelemetryStore.Insert.QUEUED) trigger = TelemetryWork.queueTrigger(store)
            }
        }
        if (trigger) TelemetryWork.sendNow("${TelemetryWork.QUEUE_TRIGGER} events queued", SendTrigger.QUEUE)
        return result
    }

    /**
     * For a process that is going down or has no database: writes [event] as a file (at most 10) that the next start of
     * UI or `:bg` queues. No database is touched; never throws. False without telemetry or when the folder is full.
     */
    @JvmStatic
    fun recordFile(event: TelemetryEvent): Boolean {
        // UI, :bg and :watch only (not :phoenix, which only restarts the app).
        if (!Telemetry.configured || process == null) return false
        return try {
            // A crash on the main thread reads the network here: the process is going down anyway, and read() never throws.
            val stamped = if (event.net == null) event.withNet(TelemetryNet.read()) else event
            files().write(stamped.id, stamped.fileText())
        } catch (e: Throwable) {
            false
        }
    }

    // ------------------------------------------------------------------------------------------------ start-up

    /**
     * Application start of UI and `:bg`, once `sager_net.db` is open: on the telemetry thread, the flag is reconciled
     * with the stored subscriptions, then the event files move into the queue (dropped when telemetry is off) and old
     * events go.
     */
    @JvmStatic
    fun onProcessStart() {
        // The only check on the main thread: a build without telemetry starts no thread at all. Parsing the build values
        // and everything else runs on the telemetry thread (cold start).
        if (BuildConfig.TELEMETRY_URL.isEmpty()) return
        try {
            // C6: the foreground trigger needs the first screen's start, so it is registered here, on the main thread.
            if (SagerNet.application.process == BuildConfig.APPLICATION_ID) {
                TelemetryWork.installForegroundTrigger(SagerNet.application)
            }
            executor.execute {
                if (!writer) return@execute
                TelemetrySwitch.reconcileNow("start")
                moveFiles()
                withStore { it.trimAge(now()) }
                // C6: the hourly job exists while telemetry or a farewell runs; a farewell past 7 days is cleared.
                TelemetryWork.onProcessStart()
            }
        } catch (e: Throwable) {
            Log.w(TAG, "telemetry start-up not run", e)
        }
    }

    /** Moves the event files into the queue; files stay when the queue cannot be opened. Returns the files handled. */
    @JvmStatic
    fun moveFiles(): Int {
        if (!writer) return 0
        return files().drain(System.currentTimeMillis()) { text ->
            val queued = TelemetryEvent.fromFile(text) ?: return@drain true
            // Telemetry off, or the file written before telemetry went on: insert() writes nothing and the file goes. The
            // queue unavailable: the file stays.
            withStore { it.insert(queued, now(), happenedAt = queued.t) } != null
        }
    }

    @JvmStatic
    fun files(): TelemetryEventFiles = TelemetryEventFiles(File(SagerNet.application.noBackupFilesDir, FILES_DIR))

    // ------------------------------------------------------------------------------------------------ database

    /** The file lock and generation shared with the other process (TelemetryDb): next to the event files, no backup. */
    private const val LOCK_FILE = "telemetry.db.lock"

    private val db: TelemetryDb by lazy {
        TelemetryDb(
            ops = AndroidFileOps,
            lock = FileProcessLock(File(SagerNet.application.noBackupFilesDir, LOCK_FILE)),
            // A new file has no flag ("off"): it is set at once, before this process writes into it.
            onNewFile = { TelemetrySwitch.reconcileNow("new file") },
            log = { message, error -> if (error == null) Log.w(TAG, message) else Log.w(TAG, message, error) },
            clock = SystemClock::elapsedRealtime,
            reopenAfterMs = REOPEN_AFTER_MS,
        )
    }

    /**
     * Runs [block] on the store; null when the queue cannot be used now. A damaged file is re-created silently (see
     * [TelemetryDb] for how the two processes agree on it) and [block] runs once more. Never throws. Off the main thread.
     */
    @JvmStatic
    fun <T> withStore(block: (TelemetryStore) -> T): T? {
        if (!writer) return null
        return try {
            db.withStore(block)
        } catch (e: Throwable) {
            Log.w(TAG, "telemetry queue failed", e)
            null
        }
    }

    /**
     * The file itself is bad (spec: re-created silently): corrupt pages, a short or unreadable file, a schema that is
     * not ours. Not a busy lock, a full disk, a read-only or unreachable file, or memory: deleting would not help, and a
     * lock is the other process at work.
     */
    private fun damaged(error: Throwable): Boolean {
        // The open helper may wrap what a callback threw.
        val e = generateSequence(error) { it.cause }.take(5).firstOrNull { it is SQLiteException } ?: return false
        return e !is SQLiteDatabaseLockedException && e !is SQLiteFullException &&
            e !is SQLiteCantOpenDatabaseException && e !is SQLiteReadOnlyDatabaseException &&
            e !is SQLiteAccessPermException && e !is SQLiteOutOfMemoryException
    }

    private object AndroidFileOps : TelemetryFileOps {
        override fun open(): TelemetryHandle {
            val corruption = AtomicBoolean(false)
            val helper = newHelper(corruption)
            try {
                val opened = TelemetryStore(SupportSql(helper.writableDatabase))
                // A file of our version but not our tables (another schema under the name) fails here, not later.
                opened.check()
                return object : TelemetryHandle {
                    override val store = opened
                    override fun takeCorruption() = corruption.getAndSet(false)
                    override fun close() = helper.close()
                }
            } catch (e: Throwable) {
                runCatching { helper.close() }
                throw e
            }
        }

        override fun delete() {
            val deleted = SagerNet.application.deleteDatabase(DB_NAME)
            Log.w(TAG, "telemetry.db deleted for re-creation ($deleted)")
        }

        override fun damaged(e: Throwable): Boolean = TelemetryQueue.damaged(e)
    }

    private fun newHelper(corruption: AtomicBoolean): SupportSQLiteOpenHelper {
        val callback = object : SupportSQLiteOpenHelper.Callback(TelemetryStore.VERSION) {
            override fun onCreate(db: SupportSQLiteDatabase) {
                TelemetryStore(SupportSql(db)).create()
            }

            override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) {
                // The queue must survive an app update (packets per version): each version only adds (C4: `latency`).
                TelemetryStore(SupportSql(db)).upgrade(oldVersion)
            }

            override fun onDowngrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) {
                // An older app over a newer file: it cannot know the newer schema, and losing unsent events is allowed.
                db.execSQL("DROP TABLE IF EXISTS `queue`")
                db.execSQL("DROP TABLE IF EXISTS `state`")
                db.execSQL(LatencyStore.DROP)
                onCreate(db)
            }

            /**
             * Not the default, which closes the database inside the running transaction and deletes the file BY PATH
             * (possibly a healthy file another process just made). Only noted here: the error still reaches the caller,
             * the transaction ends normally, and TelemetryDb decides at the path under the process lock.
             */
            override fun onCorruption(db: SupportSQLiteDatabase) {
                corruption.set(true)
                Log.w(TAG, "telemetry.db corruption reported by SQLite")
            }
        }
        val configuration = SupportSQLiteOpenHelper.Configuration.builder(SagerNet.application)
            .name(DB_NAME)
            .callback(callback)
            .build()
        return FrameworkSQLiteOpenHelperFactory().create(configuration).apply {
            // Both processes use the file: readers in either one run while the other writes.
            setWriteAheadLoggingEnabled(true)
        }
    }

    /**
     * [TelemetryProcessLock] as an fcntl lock on [file] (FileChannel.lock, which blocks across processes) with the
     * generation in its first 8 bytes. One channel for the life of the process: closing any descriptor of a file drops
     * all of the process's fcntl locks on it, so the generation is read through the same channel.
     */
    private class FileProcessLock(private val file: File) : TelemetryProcessLock {
        private var open: FileChannel? = null

        /**
         * The channel, opened again when an interrupt closed it (a FileChannel closes itself when a thread blocked in it
         * is interrupted), or the queue would stay unusable until the process restarts. Calls are serialized by
         * TelemetryDb; a closed channel holds no lock any more, so nothing is lost by reopening.
         */
        private val channel: FileChannel
            get() = open?.takeIf { it.isOpen } ?: run {
                file.parentFile?.mkdirs()
                RandomAccessFile(file, "rw").channel.also { open = it }
            }

        override fun <T> shared(block: () -> T): T {
            val held = channel.lock(0L, Long.MAX_VALUE, true)
            try {
                return block()
            } finally {
                runCatching { held.release() }
            }
        }

        override fun <T> exclusive(block: () -> T): T {
            val held = channel.lock(0L, Long.MAX_VALUE, false)
            try {
                return block()
            } finally {
                runCatching { held.release() }
            }
        }

        override fun generation(): Long {
            val buffer = ByteBuffer.allocate(8)
            var read = 0
            while (buffer.hasRemaining()) {
                val n = channel.read(buffer, read.toLong())
                if (n <= 0) break
                read += n
            }
            return if (read == 8) buffer.getLong(0) else 0L
        }

        override fun bump() {
            val buffer = ByteBuffer.allocate(8).putLong(0, generation() + 1)
            var written = 0
            while (buffer.hasRemaining()) written += channel.write(buffer, written.toLong())
            channel.force(false)
        }
    }
}
