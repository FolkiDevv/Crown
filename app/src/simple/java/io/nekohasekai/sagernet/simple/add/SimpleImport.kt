package io.nekohasekai.sagernet.simple.add

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import androidx.work.WorkInfo
import androidx.work.WorkQuery
import androidx.work.WorkManager
import com.google.common.util.concurrent.ListenableFuture
import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.database.DataStore
import io.nekohasekai.sagernet.database.SettingsRegistry
import io.nekohasekai.sagernet.database.GroupRepo
import io.nekohasekai.sagernet.database.ProxyEntity
import io.nekohasekai.sagernet.database.ProxyGroup
import io.nekohasekai.sagernet.database.SagerDatabase
import io.nekohasekai.sagernet.database.SubUserInfo
import io.nekohasekai.sagernet.database.backup.ThrBackup
import io.nekohasekai.sagernet.group.SubscriptionClient
import io.nekohasekai.sagernet.group.SubscriptionScheduler
import io.nekohasekai.sagernet.ktx.Logs
import io.nekohasekai.sagernet.ktx.app
import io.nekohasekai.sagernet.simple.SimpleUi
import io.nekohasekai.sagernet.simple.modes.TrafficModes
import io.nekohasekai.sagernet.outbound.Outbound
import io.nekohasekai.sagernet.ui.SubscribeFlows
import io.nekohasekai.sagernet.ui.profile.ProfileTextImport
import io.nekohasekai.sagernet.validation.vplural
import io.nekohasekai.sagernet.validation.vtr
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.sync.Mutex
import java.io.ByteArrayOutputStream
import java.nio.charset.Charset
import java.util.concurrent.ExecutionException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * The universal add of the simple UI (simple-ui "Универсальное добавление серверов", design.md D4) over the import
 * machinery of the classic interface — SubscriptionClient's queue in `:bg` and ProfileTextImport's parser — without
 * its choice dialogs: one http(s) URL is a subscription, anything the parser understands is servers for «Мои серверы»,
 * the rest is not recognised. Blocking calls; run them off the main thread.
 */
object SimpleImport {

    /** Imports that must finish whatever happens to the screen that started them. */
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /**
     * Serialises the ready settings of the first subscription (its check, the setup and the flag) across every add
     * flow of the process; all imports run in the UI process.
     */
    val firstSetup = Mutex()

    /** What a text turned out to be, before anything is added. */
    sealed interface Plan {
        data object Empty : Plan
        data object NotRecognized : Plan

        /** A subscription at [url], with the group name its link suggests (may be empty). */
        data class Subscription(val url: String, val name: String) : Plan

        /** Servers to add: [links] are their share links (for the "already added" check), [count] how many. */
        data class Servers(val text: String, val count: Int, val links: List<String>) : Plan

        /** A routing profile link, which the classic interface imports. */
        data class Route(val text: String) : Plan
    }

    /**
     * Every add flow of [AddViewModel] reads its text here, the clipboard check when the app opens too. A stack overflow
     * would take the process down from a coroutine; the parsers limit nesting, and this catch is their safety net.
     */
    fun plan(text: String): Plan = try {
        planOf(CrownLinks.toThrone(text))
    } catch (e: Exception) {
        Logs.w("simple add: reading the text failed", e)
        Plan.NotRecognized
    } catch (e: StackOverflowError) {
        Logs.w("simple add: the text is nested too deeply", e)
        Plan.NotRecognized
    }

    private fun planOf(text: String): Plan = when (ImportText.kind(text)) {
        ImportText.Kind.EMPTY -> Plan.Empty
        ImportText.Kind.SUBSCRIPTION_URL -> Plan.Subscription(text.trim(), "")
        ImportText.Kind.SUBSCRIBE_LINK -> SubscribeFlows.subscribeLink(text)
            ?.takeIf { ImportText.isHttpUrl(it.url) }
            ?.let { Plan.Subscription(it.url, it.name) }
            ?: Plan.NotRecognized

        ImportText.Kind.ROUTE_LINK -> Plan.Route(text.trim())
        ImportText.Kind.CONTENT -> {
            val outbounds = try {
                ProfileTextImport.parse(text)
            } catch (e: Exception) {
                Logs.w(e)
                emptyList()
            }
            if (outbounds.isEmpty()) {
                Plan.NotRecognized
            } else {
                val links = outbounds.mapNotNull(::identityLink)
                Plan.Servers(text, outbounds.size, links)
            }
        }
    }

    /** Whether everything [plan] would add is in the app already (simple-ui "Ссылка уже добавлена"). */
    fun isAdded(plan: Plan): Boolean = when (plan) {
        is Plan.Subscription -> ImportText.alreadyAdded(listOf(plan.url), GroupRepo.all().filter { it.isSubscription }.map { it.url })
        // Both sides go through the same exporter with the name blanked, so the same server has the same link
        // whatever it is called (VMess keeps its name inside the encoded document, not in a #fragment).
        is Plan.Servers -> plan.links.size == plan.count &&
            ImportText.alreadyAdded(plan.links, SagerDatabase.proxyDao.getAll().mapNotNull { p ->
                runCatching { identityLink(ProxyEntity.parseOutbound(p.type, p.outboundJson)) }.getOrNull()
            })

        else -> false
    }


    /**
     * The share link of [outbound] without its display name: an identity of the server for the "already added" check.
     * [outbound] must be a fresh object (it is changed); null for the types without a share link.
     */
    private fun identityLink(outbound: Outbound): String? = runCatching {
        outbound.name = ""
        outbound.exportToLink()
    }.getOrNull()?.takeIf { "://" in it }

    // ------------------------------------------------------------------------------------------------ servers

    /** Adds the servers of [plan] to «Мои серверы»; returns how many were stored. */
    suspend fun addServers(context: Context, plan: Plan.Servers): Int {
        val gid = myServersGroup(context)
        return SubscriptionClient.importText(plan.text, gid).count
    }

    /**
     * The group of servers added by hand: the first group that is no subscription (a subscription update would remove
     * what it did not bring), else a new one.
     */
    private suspend fun myServersGroup(context: Context): Long {
        GroupRepo.all().firstOrNull { !it.isSubscription && !it.archive }?.let { return it.id }
        return GroupRepo.add(ProxyGroup(name = context.getString(R.string.simple_group_my_servers))).id
    }

    // ------------------------------------------------------------------------------------------------ subscriptions

    sealed interface SubscribeResult {
        data class Done(val gid: Long) : SubscribeResult

        /** [detail]: what the queue reported, if anything. */
        data class Failed(val detail: String?) : SubscribeResult
    }

    /** How long the first download of a subscription may take before the add gives up waiting. */
    private const val SUBSCRIBE_TIMEOUT_MS = 120_000L

    /**
     * Adds the subscription and waits for its first download (the queue in `:bg` refreshes a new group at once). A
     * download that fails leaves nothing behind: the new group is removed again, so adding it once more just works.
     */
    suspend fun subscribe(plan: Plan.Subscription): SubscribeResult = coroutineScope {
        // Recorded before the group exists: a process killed at any point after this leaves the entry, and the next
        // start of the interface turns automatic updates on for the group (healInterrupted). Without it on disk no
        // group is created: one that skips automatic updates might never get them back.
        val pending = PendingImports.Entry(System.currentTimeMillis(), 0L, plan.url.trim(), PendingImports.SESSION)
        if (!recordPending(pending)) return@coroutineScope SubscribeResult.Failed(null)
        val reports = Channel<SubscriptionClient.Report>(Channel.UNLIMITED)
        // Collecting keeps the callback registered; it lands before the download ends (that needs the network).
        val listener = launch { SubscriptionClient.reports.collect { reports.trySend(it) } }
        var gid = -1L
        try {
            delay(200)
            // Without automatic updates for now: subscribeUrl would schedule a poll while the new group has no
            // `sub_last_update` yet, and with another subscription already updating itself that poll takes the new
            // group as due and downloads it a second time right after its first download. They are turned on below,
            // when this import ends, however it ends.
            gid = SubscriptionClient.subscribeUrl(plan.url, plan.name, autoUpdate = false)
            if (gid > 0L) recordPending(pending, gid)
            if (gid <= 0L) {
                return@coroutineScope SubscribeResult.Failed(drainError(reports, -1L))
            }
            val result = withTimeoutOrNull(SUBSCRIBE_TIMEOUT_MS) { awaitFirstUpdate(gid, reports) }
                ?: SubscribeResult.Failed(null)
            if (result is SubscribeResult.Failed) {
                Logs.w("simple add: the first download of subscription $gid failed: ${result.detail}")
                withContext(NonCancellable) { if (GroupRepo.delete(gid)) SubscriptionScheduler.schedule() }
            }
            result
        } finally {
            listener.cancel()
            // Done, failed (the group is gone then), cancelled or thrown: a group that is still there updates itself.
            // The entry is forgotten only once that worked; otherwise the next start of the interface tries again.
            withContext(NonCancellable) {
                val entry = pending.copy(gid = gid.coerceAtLeast(0L))
                var restored = false
                try {
                    restored = PendingImports.settle(records, pendingLock, listOf(entry), ::restore).isNotEmpty()
                } finally {
                    // Not restored (failed, or cancelled from within, e.g. a cancelled WorkManager future): this import
                    // has ended, so its entry drops this process's session and the next heal (here too) retries it.
                    if (!restored) {
                        recordPending(entry.copy(session = ""), entry.gid)
                        Logs.w("simple add: automatic updates of subscription $gid not turned on yet, kept for the next start")
                    }
                }
            }
        }
    }

    // ------------------------------------------------------------------------------------------- pending imports

    private val pendingLock = Any()

    // Written synchronously (commit): the entry is on disk before the group is created, so a process killed right after
    // still leaves it for the next heal.
    private val records = object : PendingImports.Records {
        private val prefs get() = app.getSharedPreferences(SimpleUi.PREFS, Context.MODE_PRIVATE)
        override fun load() = PendingImports.parse(prefs.getString(KEY_PENDING_IMPORTS, null))
        override fun save(entries: List<PendingImports.Entry>): Boolean =
            prefs.edit().putString(KEY_PENDING_IMPORTS, PendingImports.format(entries)).commit().also {
                if (!it) Logs.w("simple add: the pending imports were not written")
            }
    }

    private fun recordPending(entry: PendingImports.Entry, gid: Long = 0L) =
        PendingImports.record(records, pendingLock, entry.copy(gid = gid))

    /** Turns automatic updates back on for the group of an import (PendingImports.restore over the app's parts). */
    private suspend fun restore(entry: PendingImports.Entry): Boolean = PendingImports.restore(entry, autoUpdates)

    private val autoUpdates = object : PendingImports.AutoUpdates {
        // By its id, else (the id never reached this process) by its URL.
        override suspend fun groupsOf(entry: PendingImports.Entry) =
            (if (entry.gid > 0L) listOfNotNull(GroupRepo.get(entry.gid)) else GroupRepo.all().filter { it.url.trim() == entry.url })
                .map { PendingImports.GroupFlag(it.id, it.skipAutoUpdate) }

        override suspend fun clearFlag(id: Long) {
            SagerDatabase.instance.openHelper.writableDatabase
                .execSQL("UPDATE `groups` SET `skip_auto_update` = 0 WHERE `id` = ?", arrayOf<Any>(id))
        }

        override suspend fun changed(id: Long) = GroupRepo.postUpdate(id)

        override suspend fun globalOnIfNeverSet() = autoUpdateOnIfNeverSet()

        /**
         * SubscriptionScheduler.schedule registers the poll asynchronously and only logs a failure, so the result is
         * read back from WorkManager: while a group updates itself, the scheduler's work must have been registered
         * again after this call (PendingImports.registeredAfter: a new id or a higher generation than before the
         * call), that is planned from the groups with the restored one in them; the work that was there before (an
         * older plan) does not count. Nothing to confirm while no group updates automatically: the global switch is
         * off (the user's choice, never changed here) and the scheduler cancels the work on purpose. Read in this
         * process directly: the UI process is WorkManager's default process (SagerNet's configuration), so the work's
         * generation comes from its own database rather than through the multiprocess copy.
         */
        override suspend fun schedule(): Boolean {
            val workManager = WorkManager.getInstance(app)
            val query = WorkQuery.fromUniqueWorkNames(listOf(SCHEDULER_WORK))
            val before = workManager.getWorkInfos(query).await().map(::mark)
            SubscriptionScheduler.schedule()
            if (GroupRepo.all().none { SubscriptionScheduler.interval(it) > 0 }) return true
            return withTimeoutOrNull(SCHEDULE_CONFIRM_MS) {
                while (true) {
                    val after = workManager.getWorkInfos(query).await().map(::mark)
                    if (PendingImports.registeredAfter(before, after)) return@withTimeoutOrNull true
                    delay(250)
                }
                @Suppress("UNREACHABLE_CODE")
                false
            } ?: false
        }

        private fun mark(work: WorkInfo) = PendingImports.WorkMark(work.id.toString(), work.generation, work.state.isFinished)
    }

    /** SubscriptionScheduler's unique work (its WORK_NAME, private there). */
    private const val SCHEDULER_WORK = "SubscriptionScheduler"

    private const val SCHEDULE_CONFIRM_MS = 10_000L

    private suspend fun <T> ListenableFuture<T>.await(): T = suspendCancellableCoroutine { cont ->
        addListener({
            try {
                cont.resume(get())
            } catch (e: Throwable) {
                cont.resumeWithException((e as? ExecutionException)?.cause ?: e)
            }
        }, Runnable::run)
        cont.invokeOnCancellation { cancel(false) }
    }

    /**
     * Imports that never reached their end (the process died during the first download, or before it heard the new
     * group's id): their groups would otherwise never update automatically. Called on every start of the interface;
     * an import still running in this process is left alone. An entry is forgotten only after its group's flag is
     * cleared (PendingImports.settle), so a failure or another interruption is retried on the next start.
     */
    suspend fun healInterrupted(): Boolean = PendingImports.heal(records, pendingLock, ::restore).also { tried ->
        if (tried) Logs.i("simple add: interrupted imports settled")
    }

    /**
     * The global automatic updates go on while they were never set (an «off» the user chose stays off), read and
     * written in one database transaction, so a change made meanwhile in Settings (either process) is never
     * overwritten.
     */
    private fun autoUpdateOnIfNeverSet() {
        SagerDatabase.instance.runInTransaction {
            if (DataStore.configurationStore.getInt(SettingsRegistry.SUB_AUTO_UPDATE.key) == null) {
                DataStore.subAutoUpdate = DAILY_MINUTES
            }
        }
    }

    private const val KEY_PENDING_IMPORTS = "pending_subscription_imports"

    /**
     * The first update stamps `sub_last_update` before it reports; a failed one reports (a popup of the first
     * download) without the stamp, or the queue goes idle without it.
     */
    private suspend fun awaitFirstUpdate(gid: Long, reports: Channel<SubscriptionClient.Report>): SubscribeResult {
        var seenQueued = false
        var detail: String? = null
        while (true) {
            val group = GroupRepo.get(gid) ?: return SubscribeResult.Failed(detail)
            if (group.subLastUpdate > 0L) return SubscribeResult.Done(gid)
            var reported = false
            while (true) {
                val report = reports.tryReceive().getOrNull() ?: break
                if (report.gid != gid || report.reload) continue
                failureDetail(report.text, group.name)?.let { detail = it }
                reported = true
            }
            val queued = SubscriptionClient.states.value.containsKey(gid)
            if (queued) seenQueued = true
            if (reported || seenQueued && !queued) {
                // The stamp of a successful update precedes its reports; read it once more to be sure.
                delay(300)
                if ((GroupRepo.get(gid)?.subLastUpdate ?: 0L) > 0L) return SubscribeResult.Done(gid)
                return SubscribeResult.Failed(detail)
            }
            delay(400)
        }
    }

    /**
     * What a failed first download reported, without the classic report's frame: the "Imported 0 profiles" count and
     * the advice to update the group or change its TLS / HTTP / User Agent settings (the simple UI removes the group).
     * What stays is the reason itself (the transport error, an empty or web-page answer, the provider's announcement).
     */
    private fun failureDetail(text: String, groupName: String): String? {
        val frame = setOf(
            vplural(R.plurals.validation_import_imported, 0).trim(),
            vtr(R.string.validation_import_first_download_failed, groupName).trim(),
        )
        // "Could not download the subscription: <reason>" — the dialog says the first half already.
        val fetchFailed = vtr(R.string.validation_import_fetch_failed, MARK).substringBefore(MARK)
        return text.lines().map { it.trim() }.filter { it.isNotEmpty() && it !in frame }
            .map { if (fetchFailed.isNotBlank() && it.startsWith(fetchFailed)) it.removePrefix(fetchFailed).trim() else it }
            .filter { it.isNotEmpty() }
            .joinToString("\n").takeIf { it.isNotEmpty() }
    }

    private const val MARK = "\u0000"

    private fun drainError(reports: Channel<SubscriptionClient.Report>, gid: Long): String? {
        var detail: String? = null
        while (true) {
            val report = reports.tryReceive().getOrNull() ?: break
            if (report.gid == gid && report.error && report.text.isNotBlank()) detail = report.text.trim()
        }
        return detail
    }

    /** The fallback interval of automatic updates when the provider sends none (simple-ui "Готовые настройки"). */
    const val DAILY_MINUTES = 24 * 60

    /**
     * The subscription [gid] updates itself: as often as its provider asks (`profile-update-interval`, when «respect
     * the server's interval» is on — SimpleDefaults turns it on, the group follows the global switch), otherwise once a
     * day (its own interval). Only `sub_options_json` and the name are written, so the row's other columns, which
     * `:bg` writes, stay as they are. The global switch must be on too, or nothing is automatic; there is no per-group
     * switch for that, so turning it on (only while never set, see below) also lets the user's other subscriptions
     * that do not skip automatic updates update (with the interval they follow). Returns the interval in effect, in
     * hours, 0 when none (also when the user switched automatic updates off).
     */
    suspend fun updateAutomatically(gid: Long, plan: Plan.Subscription): Int {
        val group = GroupRepo.get(gid) ?: return 0
        val options = group.subOptions.copy(updateInterval = DAILY_MINUTES)
        val db = SagerDatabase.instance.openHelper.writableDatabase
        // `subscribe` already turned automatic updates on when it ended (after the first download stamped
        // `sub_last_update`); clearing the flag here again keeps the interval and the flag in one write.
        db.execSQL(
            "UPDATE `groups` SET `sub_options_json` = ?, `skip_auto_update` = 0 WHERE `id` = ?",
            arrayOf<Any>(options.toJsonString(), gid),
        )
        // A link without a name of its own: the provider's Profile-Title names the group, as the summary does,
        // rather than the host of the URL.
        val title = group.subMetadata.title.trim()
        if (plan.name.isBlank() && title.isNotEmpty() && title != group.name) {
            db.execSQL("UPDATE `groups` SET `name` = ? WHERE `id` = ?", arrayOf<Any>(title, gid))
        }
        // The global switch is the user's (Settings › «Автообновление подписок», classic Settings › Subscriptions): it is
        // turned on here only while it was never set. An «off» the user chose stays off, and the interval below is then
        // 0, so the summary does not promise updates.
        autoUpdateOnIfNeverSet()
        GroupRepo.postUpdate(gid)
        SubscriptionScheduler.schedule()
        val seconds = GroupRepo.get(gid)?.let { SubscriptionScheduler.interval(it) } ?: 0L
        Logs.i("simple add: subscription $gid updates every ${seconds / 60} min")
        return ((seconds + 1800) / 3600).toInt()
    }

    /**
     * What the summary of an added subscription shows at once (simple-ui "Сводка импорта"), with its servers: the
     * countries, slow to tell on a large subscription, are counted from them afterwards ([ImportCounts.countries]) and
     * are 0 here. The servers are read without their outbound data and the managed auto-selectors once, not per server.
     */
    fun summary(gid: Long, enabled: List<Enabled>, updateHours: Int): Pair<ImportSummary, List<ImportCounts.Row>>? {
        val group = GroupRepo.get(gid) ?: return null
        val servers = ImportCounts.servers(profileRows(gid), TrafficModes.managedSelectors())
        val info: SubUserInfo = group.subMetadata
        return ImportSummary(
            name = info.title.takeIf { it.isNotBlank() } ?: group.displayName(),
            servers = servers.size,
            countries = 0,
            remaining = if (info.valid && info.hasQuota && info.total > 0) info.remaining else null,
            unlimited = info.valid && info.hasQuota && info.total <= 0L,
            expire = info.expire.takeIf { info.valid && it > 0L },
            enabled = enabled,
            updateHours = updateHours,
        ) to servers
    }

    /**
     * The profiles of group [gid] in one light query: the stored name and exit country, the outbound data only of a
     * profile without a stored name (written before names were stored), whose name it then holds.
     */
    private fun profileRows(gid: Long): List<ImportCounts.Row> = SagerDatabase.instance.query(
        "SELECT `id`, `type`, `name`, `test_country`, CASE WHEN `name` IS NULL OR `name` = '' THEN `outbound_json` END " +
            "FROM `${ProxyEntity.TABLE}` WHERE `gid` = ?",
        arrayOf<Any>(gid),
    ).use { c ->
        val rows = ArrayList<ImportCounts.Row>()
        while (c.moveToNext()) {
            val name = c.getString(2)?.takeIf { it.isNotEmpty() } ?: c.getString(4)?.let { json ->
                runCatching { ProxyEntity.parseOutbound(c.getString(1).orEmpty(), json).name }.getOrNull()
            }
            rows.add(ImportCounts.Row(c.getLong(0), name.orEmpty(), c.getString(3)))
        }
        rows
    }

    // ------------------------------------------------------------------------------------------------ files

    /** Whether [uri] is a Throne backup: the "THRN" magic BackupEntry checks (it may read a cloud file). */
    fun isBackup(context: Context, uri: Uri): Boolean = try {
        context.contentResolver.openInputStream(uri)?.use { ThrBackup.hasMagic(it) } == true
    } catch (e: Exception) {
        Logs.w("simple add: reading $uri", e)
        false
    }

    /** A zip (a local file header, or an empty archive's end record): the classic import unpacks it. */
    fun isZip(context: Context, uri: Uri): Boolean = try {
        context.contentResolver.openInputStream(uri)?.use { input ->
            val head = ByteArray(4)
            var n = 0
            while (n < 4) {
                val r = input.read(head, n, 4 - n)
                if (r < 0) break
                n += r
            }
            n == 4 && head[0] == 'P'.code.toByte() && head[1] == 'K'.code.toByte() &&
                (head[2].toInt() == 3 && head[3].toInt() == 4 || head[2].toInt() == 5 && head[3].toInt() == 6)
        } == true
    } catch (e: Exception) {
        Logs.w("simple add: reading $uri", e)
        false
    }

    private const val MAX_FILE_SIZE = 50L * 1024 * 1024

    class FileError(val name: String, val tooLarge: Boolean) : Exception()

    /**
     * The text of a file that is no backup, read the way the classic import reads it (SubscribeFlows.importUris: at
     * most 50 MB, a BOM names the encoding, binary data is no text); null when it is not text.
     */
    fun readFile(context: Context, uri: Uri): String? {
        val name = displayName(context, uri)
        val bytes = try {
            context.contentResolver.openInputStream(uri)!!.use { input ->
                val out = ByteArrayOutputStream()
                val buffer = ByteArray(64 * 1024)
                var total = 0L
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    total += read
                    if (total > MAX_FILE_SIZE) throw FileError(name, tooLarge = true)
                    out.write(buffer, 0, read)
                }
                out.toByteArray()
            }
        } catch (e: FileError) {
            throw e
        } catch (e: Exception) {
            Logs.w(e)
            throw FileError(name, tooLarge = false)
        }
        return decodeText(bytes)
    }

    fun displayName(context: Context, uri: Uri): String {
        val name = runCatching {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) cursor.getString(0) else null
            }
        }.getOrNull()
        return name ?: uri.lastPathSegment ?: uri.toString()
    }

    private fun decodeText(bytes: ByteArray): String? {
        fun startsWith(vararg prefix: Int) =
            bytes.size >= prefix.size && prefix.indices.all { (bytes[it].toInt() and 0xFF) == prefix[it] }
        val bom = when {
            startsWith(0xEF, 0xBB, 0xBF) -> Charsets.UTF_8 to 3
            startsWith(0xFF, 0xFE, 0x00, 0x00) -> Charset.forName("UTF-32LE") to 4
            startsWith(0x00, 0x00, 0xFE, 0xFF) -> Charset.forName("UTF-32BE") to 4
            startsWith(0xFF, 0xFE) -> Charsets.UTF_16LE to 2
            startsWith(0xFE, 0xFF) -> Charsets.UTF_16BE to 2
            else -> null
        }
        if (bom != null) return String(bytes, bom.second, bytes.size - bom.second, bom.first)
        val sample = minOf(bytes.size, 8192)
        var control = 0
        for (i in 0 until sample) {
            val c = bytes[i].toInt() and 0xFF
            if (c == 0) return null
            if (c < 0x20 && c != '\t'.code && c != '\n'.code && c != '\r'.code && c != 0x0B && c != 0x0C && c != 0x1B) control++
        }
        if (control * 20 > sample) return null
        return String(bytes, Charsets.UTF_8)
    }
}

/** A ready setting the first subscription turned on, listed in its summary. */
enum class Enabled { AUTO_SERVER, AUTO_UPDATE, AUTO_MODE }

/** The summary of an added subscription. */
data class ImportSummary(
    val name: String,
    val servers: Int,
    /** Distinct countries recognised by the flags in the server names; 0 until counted (AddViewModel), or none. */
    val countries: Int,
    /** Traffic left in bytes, null when the provider sends no limit. */
    val remaining: Long?,
    val unlimited: Boolean,
    /** Epoch seconds, null when the provider sends none. */
    val expire: Long?,
    val enabled: List<Enabled>,
    /** The interval of automatic updates in hours ([Enabled.AUTO_UPDATE]), 0 when none. */
    val updateHours: Int,
)
