package io.nekohasekai.sagernet.simple.telemetry

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.sql.SQLException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantReadWriteLock

/**
 * A damaged `telemetry.db` while the app runs (probe of telemetry-c2-2): repaired in the same process, never by deleting
 * a file another process made, the flag set again at once. Two [TelemetryDb] on one file stand for UI and `:bg`; the
 * lock between them is in memory here (an fcntl file lock on the device). What only the device shows: Android's
 * onCorruption no longer closing or deleting, the fcntl lock across processes, a deleted file staying open.
 */
class TelemetryDbTest {

    private lateinit var dir: File
    private lateinit var file: File
    private val now = TelemetryNow(1_800_000_000_000L, 1_000L, 1)

    /** The file at the path is damaged: a fresh open of it fails (set by a test, cleared by a delete). */
    private val disk = AtomicBoolean(false)

    /** One process's view of the shared lock: the lock and generation are shared, as the lock file is. */
    private class SharedLock : TelemetryProcessLock {
        val rw = ReentrantReadWriteLock(true)
        val gen = AtomicLong()
        override fun <T> shared(block: () -> T): T {
            rw.readLock().lock()
            try { return block() } finally { rw.readLock().unlock() }
        }
        override fun <T> exclusive(block: () -> T): T {
            rw.writeLock().lock()
            try { return block() } finally { rw.writeLock().unlock() }
        }
        override fun generation() = gen.get()
        override fun bump() { gen.incrementAndGet() }
    }

    /** [TelemetrySql] on JDBC that a test can make fail the way the device did. */
    private class ArmedSql(val inner: JdbcSql, val corruption: AtomicBoolean) : TelemetrySql {
        /** Next call fails with a corruption error. */
        @Volatile var corruptNext = false

        /**
         * Next transaction fails as on Android before the fix: the statement's corruption is reported (onCorruption),
         * the connection is closed under the transaction, and endTransaction throws an IllegalStateException that hides
         * the SQLite error.
         */
        @Volatile var closedAtEndTransaction = false

        private fun trip() {
            if (corruptNext) {
                corruptNext = false
                corruption.set(true)
                throw SQLException("[SQLITE_CORRUPT] database disk image is malformed")
            }
        }

        override fun execute(sql: String, vararg args: Any?): Int { trip(); return inner.execute(sql, *args) }
        override fun <T> query(sql: String, vararg args: Any?, row: (SqlRow) -> T): List<T> { trip(); return inner.query(sql, *args, row = row) }
        override fun <T> transaction(block: () -> T): T {
            if (closedAtEndTransaction) {
                closedAtEndTransaction = false
                corruption.set(true)
                inner.close()
                throw IllegalStateException("attempt to re-open an already-closed object: SQLiteDatabase")
            }
            return inner.transaction(block)
        }
    }

    private inner class Ops : TelemetryFileOps {
        val deletes = AtomicInteger()
        val closes = AtomicInteger()
        val opens = AtomicInteger()
        var last: ArmedSql? = null
        override fun open(): TelemetryHandle {
            // The file at the path is damaged (shared by both "processes", like the disk): a fresh open fails.
            if (disk.get()) throw SQLException("[SQLITE_NOTADB] file is not a database")
            val jdbc = JdbcSql(file)
            try {
                val corruption = AtomicBoolean(false)
                val sql = ArmedSql(jdbc, corruption)
                val opened = TelemetryStore(sql).apply { create(); check() }
                last = sql
                opens.incrementAndGet()
                return object : TelemetryHandle {
                    override val store = opened
                    override fun takeCorruption() = corruption.getAndSet(false)
                    override fun close() {
                        closes.incrementAndGet()
                        jdbc.close()
                    }
                }
            } catch (e: Throwable) {
                runCatching { jdbc.close() }
                throw e
            }
        }

        override fun delete() {
            deletes.incrementAndGet()
            for (suffix in listOf("", "-wal", "-shm", "-journal")) File(file.path + suffix).delete()
            disk.set(false)
        }

        override fun damaged(e: Throwable): Boolean = generateSequence(e) { it.cause }.any {
            it is SQLException && (it.message.orEmpty().contains("SQLITE_CORRUPT") || it.message.orEmpty().contains("SQLITE_NOTADB"))
        }
    }

    private inner class Process(lock: SharedLock) {
        val ops = Ops()
        val reconciled = AtomicInteger()
        lateinit var db: TelemetryDb

        init {
            db = TelemetryDb(ops, lock, onNewFile = {
                reconciled.incrementAndGet()
                // What TelemetrySwitch.reconcileNow does with an own subscription stored.
                db.withStore { it.reconcile(true, "[]") }
            }, log = { _, _ -> }, clock = { 0L })
        }

        fun insert(id: String) = db.withStore { it.insert(QueuedEvent(id, 1, now.t, now.mono, now.boot, "{}"), now) }
    }

    @Before
    fun setUp() {
        dir = Files.createTempDirectory("telemetry-db").toFile()
        file = File(dir, "telemetry.db")
    }

    @After
    fun tearDown() {
        dir.deleteRecursively()
    }


    /** The rows of the file now at the path, read by a fresh connection. */
    private fun rowsAtPath(): List<String> = JdbcSql(file).use { sql -> TelemetryStore(sql).oldest(100).map { it.id } }

    private fun enabledAtPath(): Boolean = JdbcSql(file).use { sql -> TelemetryStore(sql).enabled() }

    @Test
    fun damageHiddenByAClosedConnectionIsRepairedInTheSameProcess() {
        val ui = Process(SharedLock())
        // The first file is new too: its flag is reconciled on open, before the first use.
        assertEquals(TelemetryTransition.NONE, ui.db.withStore { it.reconcile(true, "[]") })
        assertEquals(1, ui.reconciled.get())
        assertEquals(TelemetryStore.Insert.QUEUED, ui.insert("before"))
        disk.set(true)
        ui.ops.last!!.closedAtEndTransaction = true
        // The failing write is repaired and retried: QUEUED, in a new file, with the flag set again at once.
        assertEquals(TelemetryStore.Insert.QUEUED, ui.insert("after"))
        assertEquals(1, ui.ops.deletes.get())
        assertEquals(2, ui.reconciled.get())
        assertEquals(listOf("after"), rowsAtPath())
        assertTrue(enabledAtPath())
        assertEquals(TelemetryStore.Insert.QUEUED, ui.insert("next"))
    }

    @Test
    fun theOtherProcessUsesTheNewFileAndDeletesNothing() {
        val lock = SharedLock()
        val ui = Process(lock)
        val bg = Process(lock)
        ui.db.withStore { it.reconcile(true, "[]") }
        assertEquals(TelemetryStore.Insert.QUEUED, ui.insert("ui-1"))
        assertEquals(TelemetryStore.Insert.QUEUED, bg.insert("bg-1"))
        disk.set(true)
        ui.ops.last!!.corruptNext = true
        assertEquals(TelemetryStore.Insert.QUEUED, ui.insert("ui-2"))
        // :bg still holds the old, deleted file: it must reopen the path, not judge or delete by its old handle.
        bg.ops.last!!.corruptNext = true
        assertEquals(TelemetryStore.Insert.QUEUED, bg.insert("bg-2"))
        assertEquals(1, ui.ops.deletes.get())
        assertEquals(0, bg.ops.deletes.get())
        assertEquals(listOf("ui-2", "bg-2"), rowsAtPath())
        assertTrue(enabledAtPath())
        // :bg's handle of the replaced file is never closed (old SQLite would delete the new file's WAL by path on that
        // close); the UI closed its own damaged handle before the replacement, while the path still named that file.
        assertEquals(0, bg.ops.closes.get())
        assertEquals(1, ui.ops.closes.get())
    }

    @Test
    fun aFileThatKeepsFailingButIsJudgedHealthyLeaksNoHandles() {
        val ui = Process(SharedLock())
        ui.db.withStore { it.reconcile(true, "[]") }
        // Every use fails as damage, but the fresh open at the path judges the file healthy: nothing is deleted, and
        // each handle dropped with the generation unchanged is closed, not kept.
        repeat(50) {
            assertNull(ui.db.withStore { throw SQLException("[SQLITE_CORRUPT] database disk image is malformed") })
        }
        assertEquals(0, ui.ops.deletes.get())
        assertEquals(ui.ops.opens.get(), ui.ops.closes.get())
        assertEquals(TelemetryStore.Insert.QUEUED, ui.insert("after"))
        assertEquals(ui.ops.opens.get() - 1, ui.ops.closes.get())
    }

    @Test
    fun aRepairCutShortBeforeTheDeleteIsFinishedByTheOtherProcess() {
        val lock = SharedLock()
        val ui = Process(lock)
        val bg = Process(lock)
        ui.db.withStore { it.reconcile(true, "[]") }
        assertEquals(TelemetryStore.Insert.QUEUED, bg.insert("bg-0"))
        // The UI found the file damaged, bumped the generation and died before the delete.
        disk.set(true)
        lock.bump()
        // :bg must not write on through its old handle: it reopens the path, finds it damaged and repairs it itself.
        assertEquals(TelemetryStore.Insert.QUEUED, bg.insert("bg-1"))
        assertEquals(1, bg.ops.deletes.get())
        assertEquals(listOf("bg-1"), rowsAtPath())
        assertTrue(enabledAtPath())
    }

    @Test
    fun aFileLeftWithoutTheFlagIsReconciledOnOpen() {
        val lock = SharedLock()
        val ui = Process(lock)
        val bg = Process(lock)
        ui.db.withStore { it.reconcile(true, "[]") }
        assertEquals(TelemetryStore.Insert.QUEUED, bg.insert("bg-0"))
        val before = bg.reconciled.get()
        // The UI bumped, deleted (and perhaps created) the file and died before it set the flag.
        lock.bump()
        ui.ops.delete()
        // :bg reopens the path, gets a file without the flag, reconciles it: the event is QUEUED, not OFF.
        assertEquals(TelemetryStore.Insert.QUEUED, bg.insert("bg-1"))
        assertEquals(before + 1, bg.reconciled.get())
        assertEquals(0, bg.ops.deletes.get())
        assertEquals(listOf("bg-1"), rowsAtPath())
        assertTrue(enabledAtPath())
    }

    @Test
    fun aProcessThatNoticedTheDamageLateKeepsTheReplacement() {
        val lock = SharedLock()
        val ui = Process(lock)
        val bg = Process(lock)
        ui.db.withStore { it.reconcile(true, "[]") }
        bg.insert("bg-0")
        disk.set(true)
        ui.ops.last!!.corruptNext = true
        assertEquals(TelemetryStore.Insert.QUEUED, ui.insert("ui-1"))
        // :bg found the damage too, on its old handle, at the same moment: it judges the path and finds it healthy.
        assertTrue(bg.db.repair())
        assertEquals(0, bg.ops.deletes.get())
        assertEquals(0, bg.reconciled.get())
        assertEquals(TelemetryStore.Insert.QUEUED, bg.insert("bg-1"))
        assertEquals(listOf("ui-1", "bg-1"), rowsAtPath())
    }

    @Test
    fun twoProcessesNoticingAtOnceEndWithOneFile() {
        repeat(10) { round ->
            dir.listFiles()?.forEach { it.delete() }
            val lock = SharedLock()
            val ui = Process(lock)
            val bg = Process(lock)
            ui.db.withStore { it.reconcile(true, "[]") }
            ui.insert("ui-0")
            bg.insert("bg-0")
            disk.set(true)
            ui.ops.last!!.corruptNext = true
            bg.ops.last!!.corruptNext = true
            val pool = Executors.newFixedThreadPool(2)
            val start = CountDownLatch(1)
            val a = pool.submit<TelemetryStore.Insert?> { start.await(); ui.insert("ui-1") }
            val b = pool.submit<TelemetryStore.Insert?> { start.await(); bg.insert("bg-1") }
            start.countDown()
            val results = listOf(a.get(30, TimeUnit.SECONDS), b.get(30, TimeUnit.SECONDS))
            pool.shutdown()
            assertEquals("round $round", listOf(TelemetryStore.Insert.QUEUED, TelemetryStore.Insert.QUEUED), results)
            assertEquals("round $round", 1, ui.ops.deletes.get() + bg.ops.deletes.get())
            assertEquals("round $round", setOf("ui-1", "bg-1"), rowsAtPath().toSet())
            assertTrue(enabledAtPath())
        }
    }

    @Test
    fun aFailureThatIsNotDamageDeletesNothing() {
        val ui = Process(SharedLock())
        ui.db.withStore { it.reconcile(true, "[]") }
        ui.insert("a")
        val before = ui.reconciled.get()
        assertNull(ui.db.withStore { throw SQLException("[SQLITE_BUSY] database is locked") })
        assertEquals(0, ui.ops.deletes.get())
        assertEquals(listOf("a"), rowsAtPath())
        assertEquals(before, ui.reconciled.get())
    }

    @Test
    fun aFileDamagedBeforeTheStartIsReplacedOnOpen() {
        file.writeBytes(ByteArray(16384) { 0x33 })
        val ui = Process(SharedLock())
        assertEquals(TelemetryStore.Insert.QUEUED, ui.insert("first"))
        assertEquals(1, ui.ops.deletes.get())
        assertEquals(1, ui.reconciled.get())
        assertEquals(listOf("first"), rowsAtPath())
    }
}
