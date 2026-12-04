package io.nekohasekai.sagernet.simple.telemetry

import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * Event files of a process without its database and their move into the queue (spec «Запись падения без базы
 * данных», tasks 8.2, 8.4).
 */
class TelemetryEventFilesTest {

    private lateinit var dir: File
    private lateinit var files: TelemetryEventFiles
    private lateinit var sql: JdbcSql
    private lateinit var store: TelemetryStore

    private val now = TelemetryNow(t = 1_800_000_000_000L, mono = 1_000_000L, boot = 3)

    @Before
    fun setUp() {
        dir = Files.createTempDirectory("telemetry-files").toFile()
        files = TelemetryEventFiles(File(dir, "telemetry-events"))
        sql = JdbcSql(File(dir, "telemetry.db"))
        store = TelemetryStore(sql).apply { create() }
    }

    @After
    fun tearDown() {
        sql.close()
        dir.deleteRecursively()
    }

    private fun crash(id: String = TelemetryEvent.newId(), process: String = "watch") =
        TelemetryEvent(id, "crash", process, now.t, now.mono, now.boot, vc = 7, fields = JSONObject().put("kind", "java"))

    /** What [TelemetryQueue.moveFiles] does with the store. */
    private fun move(): Int = files.drain(now.t) { text ->
        val queued = TelemetryEvent.fromFile(text) ?: return@drain true
        store.insert(queued, now)
        true
    }

    @Test
    fun atMostTenFiles() {
        repeat(10) { assertTrue(files.write(TelemetryEvent.newId(), crash().fileText())) }
        assertFalse(files.write(TelemetryEvent.newId(), crash().fileText()))
        assertEquals(10, files.count())
    }

    @Test
    fun aNameThatIsNotAnIdIsRefused() {
        assertFalse(files.write("../escape", "{}"))
        assertFalse(files.write("", "{}"))
        assertEquals(0, files.count())
    }

    @Test
    fun filesMoveIntoTheQueueOnceAndAreDeleted() {
        assertEquals(TelemetryTransition.ON, store.reconcile(true, "[]"))
        val event = crash()
        assertTrue(files.write(event.id, event.fileText()))
        assertEquals(1, move())
        assertEquals(0, files.count())
        val row = store.oldest(10).single()
        assertEquals(event.id, row.id)
        assertEquals(7L, row.vc)
        assertEquals(now.mono, row.mono)
        assertEquals("watch", JSONObject(row.body).getString("process"))
        // The other process moved the same file too: the unique id keeps one row.
        assertTrue(files.write(event.id, event.fileText()))
        move()
        assertEquals(1L, store.size().first)
    }

    @Test
    fun filesAreDroppedWhenTelemetryIsOff() {
        assertTrue(files.write("a1", crash("a1").fileText()))
        assertEquals(1, move())
        assertEquals(0, files.count())
        assertEquals(0L, store.size().first)
    }

    @Test
    fun filesStayWhenTheQueueCannotBeUsed() {
        files.write("a1", crash("a1").fileText())
        files.write("a2", crash("a2").fileText())
        assertEquals(0, files.drain(now.t) { false })
        assertEquals(2, files.count())
    }

    @Test
    fun brokenFilesAreDropped() {
        File(dir, "telemetry-events").mkdirs()
        File(dir, "telemetry-events/junk.event").writeText("not json")
        File(dir, "telemetry-events/big.event").writeText("x".repeat(TelemetryEventFiles.MAX_FILE_BYTES + 1))
        val seen = ArrayList<String?>()
        assertEquals(2, files.drain(now.t) { seen.add(it); true })
        assertEquals(listOf(null), seen.filter { it == null }.distinct())
        assertTrue(seen.all { TelemetryEvent.fromFile(it) == null })
        assertEquals(0, files.count())
    }

    @Test
    fun onlyStaleHalfWrittenFilesGo() {
        val folder = File(dir, "telemetry-events").apply { mkdirs() }
        val stale = File(folder, "old.tmp").apply { writeText("{") }
        stale.setLastModified(now.t - TelemetryEventFiles.STALE_TMP_MS - 1000)
        val fresh = File(folder, "new.tmp").apply { writeText("{") }
        fresh.setLastModified(now.t)
        files.drain(now.t) { true }
        assertFalse(stale.exists())
        assertTrue(fresh.exists())
    }

    @Test
    fun theEventEnvelopeWinsOverItsFields() {
        val event = TelemetryEvent(
            "abc", "crash", "bg", 1L, 2L, 3, 4L, JSONObject().put("id", "forged").put("type", "x").put("kind", "java"),
        )
        val body = JSONObject(event.body())
        assertEquals("abc", body.getString("id"))
        assertEquals("crash", body.getString("type"))
        assertEquals("bg", body.getString("process"))
        assertEquals("java", body.getString("kind"))
        assertFalse(body.has("seq"))
        val back = TelemetryEvent.fromFile(event.fileText())
        assertNotNull(back)
        assertEquals("abc", back!!.id)
        assertEquals(4L, back.vc)
        assertEquals(1L, back.t)
        assertEquals(2L, back.mono)
        assertEquals(3, back.boot)
        assertEquals(event.body(), back.body)
    }

    @Test
    fun aFileWithoutIdOrTypeIsNotAnEvent() {
        assertNull(TelemetryEvent.fromFile("""{"vc":1,"event":{"type":"crash","t":1,"mono":1,"boot":1}}"""))
        assertNull(TelemetryEvent.fromFile("""{"vc":1,"event":{"id":"a","t":1,"mono":1,"boot":1}}"""))
        assertNull(TelemetryEvent.fromFile("""{"event":{"id":"a","type":"crash","t":1,"mono":1,"boot":1}}"""))
        assertNull(TelemetryEvent.fromFile(null))
    }

    @Test
    fun idsAre128RandomBits() {
        val ids = (1..100).map { TelemetryEvent.newId() }.toSet()
        assertEquals(100, ids.size)
        assertTrue(ids.all { it.matches(Regex("[0-9a-f]{32}")) })
    }
}
