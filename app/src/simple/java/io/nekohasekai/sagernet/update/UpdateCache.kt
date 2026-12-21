package io.nekohasekai.sagernet.update

import android.content.Intent
import android.os.Build
import io.nekohasekai.sagernet.BuildConfig
import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.database.DataStore
import io.nekohasekai.sagernet.ktx.USER_AGENT
import io.nekohasekai.sagernet.ktx.app
import io.nekohasekai.sagernet.ktx.readableMessage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ensureActive
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import kotlin.coroutines.coroutineContext

/** Only the selected manifest entry is durable. Never use a remote filename or a persisted browser URL. */
internal object UpdateCache {
    const val CHANGED = "io.nekohasekai.sagernet.update.CHANGED"
    private val root get() = app.noBackupFilesDir
    private val record get() = File(root, "update-offer.json")
    private val checks by lazy { UpdateLock(File(root, "update-check.lock")) }
    private val catalog by lazy { UpdateLock(File(root, "update-offer.lock")) }
    private val files by lazy { UpdateFiles(File(root, "update")) }

    private fun signal() = app.sendBroadcast(Intent(CHANGED).setPackage(app.packageName))

    private fun save(offer: UpdateChecker.Offer?) {
        if (offer == null) {
            if (record.exists() && !record.delete()) throw IOException("Cannot clear update offer")
            return
        }
        val tmp = File(root, "update-offer.tmp")
        tmp.writeText(encode(offer))
        if (!tmp.renameTo(record)) throw IOException("Cannot save update offer")
    }

    fun encode(offer: UpdateChecker.Offer): String = JSONObject()
        .put("tag", offer.release.tag).put("beta", offer.release.prerelease)
        .put("version", offer.versionName).put("code", offer.versionCode).put("abi", offer.abi)
        .put("name", offer.apk!!.name).put("url", offer.apk.url).put("size", offer.apk.size)
        .put("sha256", offer.expected!!.sha256).toString()

    fun decode(text: String): UpdateChecker.Offer = with(JSONObject(text)) {
        val tag = getString("tag")
        val apk = UpdateChecker.Asset(getString("name"), getLong("size"), getString("url"))
        val hash = getString("sha256")
        require(hash.matches(Regex("[0-9a-f]{64}")) && apk.size > 0)
        UpdateChecker.Offer(
            UpdateChecker.Release(tag, UpdateChecker.releasePage(tag), "", getBoolean("beta"), listOf(apk)),
            getString("version"), getLong("code"), getString("abi"), apk,
            UpdateChecker.ManifestAsset(apk.name, apk.size, hash), null, ""
        )
    }

    fun current(): UpdateChecker.Offer? = runCatching {
        if (!BuildConfig.IN_APP_UPDATER || !record.isFile) return null
        decode(record.readText()).takeIf {
            it.versionCode > BuildConfig.VERSION_CODE &&
                (Semver.compare(it.release.tag, BuildConfig.VERSION_NAME) ?: 0) > 0 &&
                it.abi != null && it.abi in Build.SUPPORTED_ABIS && (UpdateChecker.installedAbi(app) ?: it.abi) == it.abi &&
                (!it.release.prerelease || DataStore.allowBetaUpdate)
        }
    }.getOrNull()

    suspend fun settingsChanged() = catalog.hold {
        val offer = runCatching { decode(record.readText()) }.getOrNull() ?: return@hold
        if (!DataStore.updateCheckAuto || UpdateManager.unwanted(offer)) UpdateNotifications.cancelAvailable(app)
        if (UpdatePolicy.allows(offer) && current()?.key == offer.key) UpdateScheduler.enqueue(offer)
        else UpdateScheduler.cancelPrefetch(offer.key)
        signal()
    }

    // Serialize discovery separately: a new manifest must be able to supersede an in-flight transfer.
    enum class Check(val prefetch: Boolean, val notifyAvailable: Boolean) {
        MANUAL(false, false), ENTRY(true, false), SCHEDULED(true, true)
    }

    suspend fun check(source: Check): UpdateChecker.Result = try {
        checks.hold {
            val result = UpdateChecker.check(app, withNotes = source != Check.SCHEDULED)
            coroutineContext.ensureActive()
            if (result !is UpdateChecker.Result.Failed) {
                val offer = (result as? UpdateChecker.Result.Available)?.offer
                val selected = offer?.takeIf { it.installable }
                val changed = catalog.hold {
                    val previous = current()
                    save(selected)
                    val changed = previous?.key != selected?.key || selected == null
                    if (changed) {
                        UpdateNotifications.cancelAvailable(app)
                        if (previous != null) UpdateScheduler.cancelPrefetch(previous.key)
                    }
                    changed
                }
                if (changed) {
                    signal()
                    files.exclusive { files.prune(current()?.key) }
                }
                if (source.prefetch && offer != null && DataStore.updateCheckAuto && !UpdateManager.unwanted(offer)) {
                    val ready = selected != null && restore()?.key == selected.key
                    catalog.hold {
                        if (DataStore.updateCheckAuto && !UpdateManager.unwanted(offer)) {
                            if (source.notifyAvailable) UpdateNotifications.available(app, offer, ready)
                            if (selected != null && !ready) UpdateScheduler.enqueue(selected)
                        }
                    }
                }
            }
            result
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        UpdateChecker.Result.Failed(e.readableMessage)
    }

    suspend fun restore(cleanup: Boolean = false): UpdateChecker.Offer? {
        val offer = current()
        if (!cleanup && (offer == null || !files.apk(offer.key).isFile)) return null
        return files.exclusive {
            val latest = current()
            files.prune(latest?.key)
            if (latest == null || !files.apk(latest.key).isFile) return@exclusive null
            try {
                files.prepare(latest.key, latest.expected!!.size, null) { UpdateVerifier.verify(app, it, latest) }
                latest.takeIf { current()?.key == it.key }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                UpdateNotifications.cancelAvailable(app)
                null
            }
        }
    }

    /** A null progress callback means cache only. The caller supplies the action after revalidation. */
    suspend fun prepare(
        offer: UpdateChecker.Offer,
        progress: ((Long) -> Unit)?,
        verifying: () -> Unit = {},
        guard: () -> Unit = {},
        use: (File) -> Unit,
    ) = files.exclusive(waiting = files.observeProgress(offer.key, offer.expected!!.size, progress)) {
        fun checkCurrent() {
            if (current()?.key != offer.key) throw IOException(app.getString(R.string.update_error_version))
            guard()
        }
        checkCurrent()
        val existed = files.apk(offer.key).exists()
        try {
            val file = files.prepare(
                offer.key, offer.expected!!.size,
                progress?.let { { part, offset -> fetch(offer, part, offset, it, ::checkCurrent) } },
                beforePublish = ::checkCurrent,
            ) {
                verifying()
                UpdateVerifier.verify(app, it, offer)
            }
            catalog.hold {
                checkCurrent()
                coroutineContext.ensureActive()
                use(file)
            }
        } finally {
            if (existed != files.apk(offer.key).exists()) signal()
        }
    }

    private suspend fun fetch(
        offer: UpdateChecker.Offer, part: File, offset: Long, progress: (Long) -> Unit, guard: () -> Unit,
    ) {
        val expected = offer.expected!!
        val request = Request.Builder().url(offer.apk!!.url).header("User-Agent", USER_AGENT)
            .header("Accept-Encoding", "identity")
            .apply { if (offset > 0) header("Range", "bytes=$offset-") }.build()
        val context = coroutineContext
        UpdateRoutes.transport(timeoutSeconds = 60).get(request, guard) { response, input ->
            var done = UpdateFiles.resumeAt(response.code, response.header("Content-Range"), offset, expected.size)
            RandomAccessFile(part, "rw").use { out ->
                out.setLength(done)
                out.seek(done)
                val buffer = ByteArray(64 * 1024)
                var reported = 0L
                while (true) {
                    context.ensureActive()
                    val n = input.read(buffer)
                    if (n < 0) break
                    done += n
                    if (done > expected.size) throw IOException(app.getString(R.string.update_error_size))
                    out.write(buffer, 0, n)
                    val now = System.currentTimeMillis()
                    if (now - reported >= 500 || done == expected.size) {
                        reported = now
                        guard()
                        progress(done)
                    }
                }
                if (done != expected.size) throw IOException(app.getString(R.string.update_error_size))
            }
        }
    }
}
