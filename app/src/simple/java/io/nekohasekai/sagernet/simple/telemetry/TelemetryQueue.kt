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
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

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

    private val lock = Any()
    private var helper: SupportSQLiteOpenHelper? = null
    private var store: TelemetryStore? = null
    private var failedAt = 0L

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

    /** A new event of [type] recorded now by this process, with a random id unless [id] is given. */
    @JvmStatic
    @JvmOverloads
    fun event(type: String, fields: org.json.JSONObject = org.json.JSONObject(), id: String = TelemetryEvent.newId()): TelemetryEvent {
        val now = now()
        return TelemetryEvent(id, type, process ?: "ui", now.t, now.mono, now.boot, BuildConfig.VERSION_CODE.toLong(), fields)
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

    /** [record] on the calling thread, with what became of the event; null when the queue cannot be used. */
    @JvmStatic
    fun recordNow(event: TelemetryEvent): TelemetryStore.Insert? {
        if (!writer) return null
        val queued = try {
            event.queued()
        } catch (e: Throwable) {
            Log.w(TAG, "telemetry event not serialized", e)
            return null
        }
        return withStore { it.insert(queued, now()) }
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
            files().write(event.id, event.fileText())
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
            executor.execute {
                if (!writer) return@execute
                TelemetrySwitch.reconcileNow("start")
                moveFiles()
                withStore { it.trimAge(now()) }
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
            // Telemetry off: insert() writes nothing and the file goes. The queue unavailable: the file stays.
            withStore { it.insert(queued, now()) } != null
        }
    }

    @JvmStatic
    fun files(): TelemetryEventFiles = TelemetryEventFiles(File(SagerNet.application.noBackupFilesDir, FILES_DIR))

    // ------------------------------------------------------------------------------------------------ database

    /**
     * Runs [block] on the store; null when the queue cannot be used now. A corruption found on the way re-creates the
     * file silently and runs [block] once more. Never throws.
     */
    @JvmStatic
    fun <T> withStore(block: (TelemetryStore) -> T): T? {
        if (!writer) return null
        for (attempt in 0..1) {
            val current = open() ?: return null
            try {
                return block(current)
            } catch (e: Throwable) {
                if (attempt == 0 && damaged(e)) {
                    Log.w(TAG, "telemetry.db damaged", e)
                    recreate()
                } else {
                    Log.w(TAG, "telemetry write failed", e)
                    return null
                }
            }
        }
        return null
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

    private fun open(): TelemetryStore? = synchronized(lock) {
        store?.let { return it }
        if (failedAt != 0L && SystemClock.elapsedRealtime() - failedAt < REOPEN_AFTER_MS) return null
        for (attempt in 0..1) {
            val opened = newHelper()
            try {
                val db = opened.writableDatabase
                // A file of our version but not our tables (another schema under the name) fails here, not later.
                TelemetryStore(SupportSql(db)).check()
                helper = opened
                failedAt = 0L
                return TelemetryStore(SupportSql(db)).also { store = it }
            } catch (e: Throwable) {
                runCatching { opened.close() }
                // Android re-creates a file damaged at its header itself (assumptions.md 3); this is the rest.
                if (attempt == 0 && damaged(e)) {
                    Log.w(TAG, "telemetry.db damaged on open", e)
                    deleteFiles()
                } else {
                    Log.w(TAG, "telemetry.db not opened", e)
                    break
                }
            }
        }
        failedAt = SystemClock.elapsedRealtime()
        null
    }

    /** Closes and deletes a corrupt `telemetry.db` (with its WAL); the next use creates it again. */
    private fun recreate() = synchronized(lock) {
        runCatching { helper?.close() }
        helper = null
        store = null
        deleteFiles()
    }

    private fun deleteFiles() {
        val deleted = SagerNet.application.deleteDatabase(DB_NAME)
        Log.w(TAG, "telemetry.db re-created (deleted: $deleted)")
    }

    private fun newHelper(): SupportSQLiteOpenHelper {
        val callback = object : SupportSQLiteOpenHelper.Callback(TelemetryStore.VERSION) {
            override fun onCreate(db: SupportSQLiteDatabase) {
                TelemetryStore(SupportSql(db)).create()
            }

            override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) {
                // Migrations of later versions go here; the queue must survive an app update (packets per version).
            }

            override fun onDowngrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) {
                // An older app over a newer file: it cannot know the newer schema, and losing unsent events is allowed.
                db.execSQL("DROP TABLE IF EXISTS `queue`")
                db.execSQL("DROP TABLE IF EXISTS `state`")
                onCreate(db)
            }

            override fun onCorruption(db: SupportSQLiteDatabase) {
                Log.w(TAG, "telemetry.db corrupt: deleted by SQLite's handler, created again")
                super.onCorruption(db)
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
}
