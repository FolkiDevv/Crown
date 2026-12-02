package io.nekohasekai.sagernet.probe

import android.app.ActivityManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log
import io.throneproj.mobile.Mobile
import java.io.File

/**
 * Throwaway research probe for FolkiDevv/Crown#76 (debug builds of the research/go-panic-probe branch only).
 * Runs in :bg, where SagerNet.onCreate has already set the core up.
 *
 *   am broadcast -n dev.folki.crown.debug/io.nekohasekai.sagernet.probe.GoPanicProbeReceiver --es op panic --es mode crashfile,depth=20
 *   am broadcast ... --es op symbols      -> files/probe/symbols.txt
 *   am broadcast ... --es op exitinfo     -> files/probe/exitinfo.txt (getHistoricalProcessExitReasons, API 30+)
 *   am broadcast ... --es op logcat       -> files/probe/logcat.txt (the app's own logcat, tags Go and libc)
 */
class GoPanicProbeReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val dir = File(context.filesDir, "probe").apply { mkdirs() }
        when (intent.getStringExtra("op")) {
            "panic" -> {
                val mode = intent.getStringExtra("mode") ?: ""
                Log.i(TAG, "panic mode=$mode")
                Mobile.probePanic(mode, File(dir, "crash.txt").absolutePath)
            }
            "symbols" -> File(dir, "symbols.txt").writeText(Mobile.probeSymbols())
            // what a restarted :bg can read of the Go runtime's own lines (tag Go) from its uid's logcat
            "logcat" -> {
                val process = ProcessBuilder("logcat", "-d", "-b", "main,crash", "-v", "threadtime", "-s", "Go:*", "libc:*")
                    .redirectErrorStream(true).start()
                File(dir, "logcat.txt").writeBytes(process.inputStream.use { it.readBytes() })
                process.waitFor()
            }
            "exitinfo" -> if (Build.VERSION.SDK_INT >= 30) {
                val am = context.getSystemService(ActivityManager::class.java)
                val text = am.getHistoricalProcessExitReasons(context.packageName, 0, 16).joinToString("\n") {
                    // the tombstone (API 31+, protobuf) or ANR trace, saved whole for the host to decode
                    val trace = runCatching {
                        it.traceInputStream?.use { s -> s.readBytes() }?.also { b -> File(dir, "trace-${it.pid}.bin").writeBytes(b) }?.size
                    }
                    "pid=${it.pid} process=${it.processName} reason=${it.reason} status=${it.status} " +
                        "importance=${it.importance} time=${it.timestamp} desc=${it.description} trace=$trace"
                }
                File(dir, "exitinfo.txt").writeText(text + "\n")
            }
        }
        Log.i(TAG, "done op=${intent.getStringExtra("op")}")
    }

    private companion object {
        const val TAG = "CrownProbe"
    }
}
