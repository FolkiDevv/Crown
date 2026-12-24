package io.nekohasekai.sagernet.simple.autoselector

import android.os.SystemClock
import android.util.AtomicFile
import io.nekohasekai.sagernet.database.DataStore
import io.nekohasekai.sagernet.ktx.Logs
import io.nekohasekai.sagernet.ktx.app
import io.nekohasekai.sagernet.outbound.config.AutoSelectorBuild
import io.nekohasekai.sagernet.simple.modes.Managed
import io.nekohasekai.sagernet.simple.modes.TrafficModes
import io.throneproj.mobile.Mobile
import io.throneproj.mobile.StartOptions
import java.io.File
import java.io.FileNotFoundException

/**
 * «Авто» learns from experience (ADR 0014 of FolkiDevv/CrownDesktop, on Android touch point 40): the core remembers which
 * server worked in each network and which ones froze. The switch is on by default and acts from the next connection on;
 * off, «Авто» runs as before (ADR 0013).
 *
 * The core keeps what it learned as long as the `:bg` process lives; this keeps it over the process in a file of this
 * device only: other devices have other networks, so it is in no backup, and no telemetry sends it (only the switch).
 * The core hashes the names of networks, selectors and servers, so the file has none.
 */
object AutoMemory {

    const val KEY_LEARNING = "simple_auto_learning"

    /** On unless switched off; off when the settings cannot be read. */
    fun isOn(): Boolean = try {
        DataStore.configurationStore.getBoolean(KEY_LEARNING) != false
    } catch (e: Exception) {
        Logs.w(e)
        false
    }

    fun setOn(on: Boolean) = DataStore.configurationStore.putBoolean(KEY_LEARNING, on)

    private const val FILE = "auto-memory.json"

    private val keeper = AutoMemoryKeeper(
        query = { known -> Mobile.queryAutoMemory(known).let { it.revision to (it.memory ?: ByteArray(0)) } },
        file = object : AutoMemoryKeeper.Store {
            private fun file() = AtomicFile(File(app.noBackupFilesDir, FILE))

            override fun read(maxBytes: Int): ByteArray? = try {
                file().openRead().use { stream -> if (stream.channel.size() > maxBytes) null else stream.readBytes() }
            } catch (_: FileNotFoundException) {
                null
            }

            override fun write(memory: ByteArray) {
                val file = file()
                val stream = file.startWrite()
                try {
                    stream.write(memory)
                    file.finishWrite(stream)
                } catch (e: Exception) {
                    file.failWrite(stream)
                    throw e
                }
            }
        },
    )

    /** Before the core of [build] is made: a selector Crown builds learns, starting from what the file has. */
    fun prepare(options: StartOptions, build: AutoSelectorBuild?) {
        if (build == null || !build.crown || !isOn()) return
        val name = nameOf(build.selectorId, TrafficModes.managedIds()) ?: return
        options.autoMemory = keeper.read()
        options.learnAutoSelector(build.groupTag, name)
        build.learning = true
    }

    /** What tells the selectors apart in the memory, the same names as on the desktop; null for any other selector. */
    internal fun nameOf(selectorId: Long, managed: Managed): String? = when {
        selectorId <= 0L -> null
        selectorId == managed.auto -> "auto"
        selectorId == managed.autoWhitelist -> "auto for whitelists"
        selectorId == managed.country -> "country"
        else -> null
    }

    /** Writes what the core of [build] learned since the last time ([AutoMemoryKeeper.keep]); at once when it is [closed]. */
    fun keep(build: AutoSelectorBuild?, closed: Boolean = false) {
        if (build?.learning != true) return
        runCatching { keeper.keep(SystemClock.elapsedRealtime(), closed) }.onFailure { Logs.w(it) }
    }
}
