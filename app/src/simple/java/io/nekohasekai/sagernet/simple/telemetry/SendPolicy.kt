package io.nekohasekai.sagernet.simple.telemetry

import androidx.work.WorkInfo

/** What a trigger of the one-time "send now" work may do to the one already there (design D6). */
enum class SendTrigger {
    /** 500 events queued: a volume trigger. It never cuts a pause short (a failing server is not woken every minute). */
    QUEUE,

    /**
     * An attempt is due now (an own subscription appeared, a screen came to the foreground over a minute after the last
     * attempt, the debug probe): it replaces a run waiting in its backoff (up to 32 minutes), keeps one that is running
     * or about to run.
     */
    DUE,

    /**
     * The farewell starts: it replaces any run, a running one too. A run that began before the flag went off read the
     * old gate (live pairs, no farewell); a run appended behind it would wait for its whole backoff. The replaced run
     * finishes its request in its thread; the new one waits for it (one attempt at a time) and then reads the new gate.
     */
    RESTART,
}

/** The one-time work as WorkManager reports it. */
enum class SendWork {
    /** None, or only finished ones. */
    NONE,

    /** Enqueued and never run (waiting for a network), or blocked behind another. */
    PENDING,

    /** Enqueued after a failed run: waiting for its backoff. */
    BACKOFF,

    RUNNING,
}

/** The choice between WorkManager's KEEP and REPLACE for a trigger. Pure: the JVM tests decide it. */
object SendPolicy {

    enum class Choice { KEEP, REPLACE }

    @JvmStatic
    fun choose(trigger: SendTrigger, work: SendWork): Choice = when (trigger) {
        SendTrigger.RESTART -> Choice.REPLACE
        SendTrigger.DUE -> if (work == SendWork.BACKOFF) Choice.REPLACE else Choice.KEEP
        SendTrigger.QUEUE -> Choice.KEEP
    }

    /**
     * Whether the start of [process] registers the hourly job (KEEP: a second registration changes nothing, so the UI
     * and `:bg` may both do it at once). `:bg` too: after an update only `:bg` starts (PackageReplacedReceiver), and
     * someone who drives the VPN from the tile or autostart may not open the UI for days.
     */
    @JvmStatic
    fun periodicOnStart(process: String?, enabled: Boolean, farewell: Boolean): Boolean =
        (process == "ui" || process == "bg") && (enabled || farewell)

    /** The unique work's state from its [infos] (state and run attempt count of each). */
    @JvmStatic
    fun view(infos: List<Pair<WorkInfo.State, Int>>): SendWork = when {
        infos.any { it.first == WorkInfo.State.RUNNING } -> SendWork.RUNNING
        infos.any { it.first == WorkInfo.State.ENQUEUED && it.second > 0 } -> SendWork.BACKOFF
        infos.any { it.first == WorkInfo.State.ENQUEUED || it.first == WorkInfo.State.BLOCKED } -> SendWork.PENDING
        else -> SendWork.NONE
    }

    /**
     * Counts the started activities of the UI process: [started] says whether this start brings the app to the
     * foreground (0 → 1). A start that only follows a stop for a configuration change (a rotation, a theme or
     * language change) is not one.
     */
    class Foreground {
        private var started = 0
        private var changing = false

        @Synchronized
        fun started(): Boolean {
            val first = started++ == 0
            val rotated = changing
            changing = false
            return first && !rotated
        }

        @Synchronized
        fun stopped(changingConfigurations: Boolean) {
            if (started > 0) started--
            changing = changingConfigurations
        }
    }
}
