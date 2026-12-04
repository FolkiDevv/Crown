package io.nekohasekai.sagernet.simple.telemetry

import org.json.JSONArray
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files
import javax.xml.parsers.DocumentBuilderFactory
import org.w3c.dom.Element

/**
 * The "telemetry on" flag after each path that changes the stored groups (spec «Включение и Прощальная отправка»,
 * tasks 8.3, 8.4): what [TelemetrySwitch.reconcileNow] computes from the groups and stores, and that every such path
 * reaches it.
 */
class TelemetrySwitchTest {

    private class Group(var url: String, var hwid: String = "")

    private val domains = listOf("example.org", "10.0.2.2").map(OwnSubscriptions::domainHash)
    private val own1 = "https://example.org/AbCd1234"
    private val own2 = "http://10.0.2.2:24150/EfGh5678"
    private val foreign = "https://other.net/Zz99"

    private lateinit var dir: File
    private lateinit var sql: JdbcSql
    private lateinit var store: TelemetryStore

    @Before
    fun setUp() {
        dir = Files.createTempDirectory("telemetry-switch").toFile()
        sql = JdbcSql(File(dir, "telemetry.db"))
        store = TelemetryStore(sql).apply { create() }
    }

    @After
    fun tearDown() {
        sql.close()
        dir.deleteRecursively()
    }

    /** What reconcileNow does once the groups are read. */
    private fun reconcile(groups: List<Group>): TelemetryTransition {
        val state = TelemetrySwitch.OwnState.of(groups, domains, { it.url }, { it.hwid.ifEmpty { "device" } })
        return store.reconcile(state.own, state.pairs)
    }

    private fun pairs(): Int = JSONArray(store.pairs() ?: "[]").length()

    @Test
    fun importOfAnOwnSubscriptionTurnsItOn() {
        val groups = mutableListOf(Group(""))
        assertEquals(TelemetryTransition.NONE, reconcile(groups))
        groups += Group(foreign)
        assertEquals(TelemetryTransition.NONE, reconcile(groups))
        assertFalse(store.enabled())
        groups += Group(own1)
        assertEquals(TelemetryTransition.ON, reconcile(groups))
        assertEquals(1, pairs())
    }

    @Test
    fun aUrlEditMovesTheFlagBothWays() {
        val group = Group(own1)
        assertEquals(TelemetryTransition.ON, reconcile(listOf(group)))
        group.url = foreign
        assertEquals(TelemetryTransition.OFF, reconcile(listOf(group)))
        group.url = own2
        assertEquals(TelemetryTransition.ON, reconcile(listOf(group)))
    }

    @Test
    fun deletingOneOfTwoIsNoFarewellTheLastIs() {
        val groups = mutableListOf(Group(own1), Group(own2, hwid = "custom"), Group(foreign))
        assertEquals(TelemetryTransition.ON, reconcile(groups))
        assertEquals(2, pairs())
        groups.removeAt(0)
        assertEquals(TelemetryTransition.NONE, reconcile(groups))
        assertTrue(store.enabled())
        assertEquals(1, pairs())
        groups.removeAt(0)
        assertEquals(TelemetryTransition.OFF, reconcile(groups))
        // The farewell sends with the pairs of the subscription just deleted.
        assertEquals(1, pairs())
    }

    @Test
    fun aRestoredBackupDecidesTheFlag() {
        assertEquals(TelemetryTransition.ON, reconcile(listOf(Group(own1))))
        // The restore replaces all groups: one without an own subscription starts the farewell.
        assertEquals(TelemetryTransition.OFF, reconcile(listOf(Group(foreign), Group(""))))
        assertEquals(TelemetryTransition.ON, reconcile(listOf(Group(own2))))
    }

    @Test
    fun anOwnSubscriptionWithoutShortUuidStillCounts() {
        assertEquals(TelemetryTransition.ON, reconcile(listOf(Group("https://example.org/"))))
        assertEquals(0, pairs())
    }

    // ------------------------------------------------------------------------------------------------ the paths

    private fun source(path: String) = File(path).readText()

    private fun body(source: String, signature: String): String {
        val start = source.indexOf(signature)
        assertTrue("missing $signature", start >= 0)
        val next = source.indexOf("\n    suspend fun ", start + signature.length).let { if (it < 0) source.length else it }
        val nextFun = source.indexOf("\n    fun ", start + signature.length).let { if (it < 0) source.length else it }
        return source.substring(start, minOf(next, nextFun))
    }

    @Test
    fun everyGroupWriteReconciles() {
        val repo = source("src/main/java/io/nekohasekai/sagernet/database/GroupRepo.kt")
        for (write in listOf("suspend fun add(", "suspend fun save(", "suspend fun delete(")) {
            assertTrue(write, "TelemetrySwitch.groupsChanged(" in body(repo, write))
        }
        val restore = source("src/main/java/io/nekohasekai/sagernet/database/backup/BackupRestore.kt")
        // Synchronously: the restart after a restore may end the process before queued work runs.
        assertTrue("TelemetrySwitch.reconcileNow(" in body(restore, "fun restore(backup: Loaded"))
        assertTrue("TelemetryQueue.onProcessStart()" in source("src/main/java/io/nekohasekai/sagernet/SagerNet.kt"))
    }

    @Test
    fun theDecidingReadIsInsideTheQueueTransaction() {
        // Reconciliations of UI and :bg are serialized by the queue's write transaction, and the groups read that
        // decides happens inside it: a read taken before another process's group write cannot overwrite its flag.
        val reconcile = body(source("src/simple/java/io/nekohasekai/sagernet/simple/telemetry/TelemetrySwitch.kt"), "fun reconcileNow(")
        val transaction = reconcile.indexOf("store.transaction {")
        assertTrue(transaction >= 0)
        val decide = reconcile.indexOf("ownState()?.let { store.reconcile(", transaction)
        assertTrue(decide > transaction)
    }

    @Test
    fun groupsAreWrittenOnlyThroughGroupRepoOrARestore() {
        // Imports (both interfaces, the addsub link), URL edits and deletes all end in GroupRepo.add/save/delete.
        val dollar = '$'
        val write = Regex("""groupDao\.(insert|update|deleteById|reset)\(|DELETE FROM `\${dollar}GROUPS`|DELETE FROM `groups`""")
        val allowed = setOf("GroupRepo.kt", "BackupRestore.kt", "ProxyGroup.kt")
        val offenders = listOf(File("src/main/java"), File("src/simple/java")).flatMap { root ->
            root.walkTopDown().filter { it.isFile && it.extension == "kt" && it.name !in allowed }
                .filter { write.containsMatchIn(it.readText()) }.map { it.path }.toList()
        }
        assertEquals(emptyList<String>(), offenders)
    }

    @Test
    fun theQueueIsInNoBackup() {
        // Android backups: only sager_net.db and its WAL are included (ADR 0004); telemetry.db stays on the device.
        for (rules in listOf("src/main/res/xml/backup_rules.xml", "src/main/res/xml/backup_descriptor.xml")) {
            val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(File(rules))
            val includes = doc.getElementsByTagName("include")
            assertTrue(rules, includes.length > 0)
            for (i in 0 until includes.length) {
                val path = (includes.item(i) as Element).getAttribute("path")
                assertTrue("$rules: $path", path == "sager_net.db" || path == "sager_net.db-wal")
            }
        }
        // The in-app backup copies the settings database only.
        val export = source("src/main/java/io/nekohasekai/sagernet/database/backup/BackupExport.kt")
        assertFalse("telemetry" in export.lowercase())
    }

    @Test
    fun theProbeIsInDebugBuildsOnly() {
        val probe = "TelemetryProbe"
        val inMain = listOf(File("src/main"), File("src/simple/java"), File("src/simple/res"))
            .flatMap { root -> root.walkTopDown().filter { it.isFile && probe in it.readText() }.map { it.path }.toList() }
        assertEquals(emptyList<String>(), inMain)
        val gradle = source("build.gradle.kts")
        val debug = gradle.substring(gradle.indexOf("sourceSets.named(\"debug\")"))
        assertTrue("src/simple/debug/java" in debug.substringBefore("}"))
        assertTrue("src/simple/debug/AndroidManifest.xml" in debug.substringBefore("}"))
        assertFalse("src/simple/debug" in gradle.substring(gradle.indexOf("sourceSets.named(\"main\")")).substringBefore("}"))
    }
}
