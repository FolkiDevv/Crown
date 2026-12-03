package io.nekohasekai.sagernet.simple.repair

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

/** Runs one check on the device (DeviceRepairChecks); [done] holds the results of the checks before it. */
fun interface RepairChecks {
    suspend fun run(step: RepairStep, done: Map<RepairStep, StepResult>): StepResult

    /**
     * The automatic fixes worth trying, in order, for [result] of [step] (a failure or a warning); each is tried until
     * one makes the check pass. Only the reversible fixes of the spec; none by default.
     */
    suspend fun fixesFor(step: RepairStep, result: StepResult, done: Map<RepairStep, StepResult>): List<RepairFix> =
        emptyList()

    /**
     * After values were put back ([RepairFix.restore], [RepairJournal.Entry.restore]): lets a running VPN take them up.
     * [wait]: until it is connected again (the run goes on and checks through it), else only asks for it (the stop).
     */
    suspend fun settle(wait: Boolean) = Unit
}

/** Where a check is while «Починка» runs. */
sealed interface StepState {
    data object Pending : StepState
    data object Running : StepState
    data class Done(val result: StepResult) : StepState
}

/**
 * The progress «Починка» shows: every check in [RepairPlan.ORDER] with its state; [undoing] while the changes of a
 * stopped run are being put back.
 */
data class RepairProgress(val steps: Map<RepairStep, StepState>, val undoing: Boolean = false) {

    val results: Map<RepairStep, StepResult>
        get() = steps.mapNotNull { (step, state) -> (state as? StepState.Done)?.let { step to it.result } }.toMap()

    val current: RepairStep? get() = steps.entries.firstOrNull { it.value == StepState.Running }?.key

    val finished: Boolean get() = steps.values.all { it is StepState.Done }

    companion object {
        fun initial() = RepairProgress(RepairPlan.ORDER.associateWith { StepState.Pending })
    }
}

/**
 * «Починка» (design.md D8): the checks one after another in [RepairPlan.ORDER]. A check whose prerequisite did not
 * pass is «не проверено» with the reason ([RepairPlan.skipReason]) without running; one that throws or takes longer
 * than its limit is «не проверено» too, never an error.
 *
 * A check that fails (or warns) gets the automatic fixes [RepairChecks.fixesFor] offers, one after another: each is
 * recorded in the [journal] before it is applied, then the check runs again; when it passes, the check is «исправлено»
 * and the change stays, otherwise the change is put back at once and the next fix is tried. A change kept only while a
 * later check passes ([RepairJournal.Entry.keepIf]: the VPN raised for the checks through it) is put back when that
 * check ends without passing.
 *
 * Cancelling the coroutine stops it at once: the check in flight and those after it are marked «не проверено:
 * остановлено», every change of the run is put back (connection-repair "Остановка"), then the cancellation goes on.
 *
 * No Android types: the device side is [RepairChecks] and [RepairFix], so JVM unit tests cover the order, the
 * dependencies, the fixes with their rollback, and the stop.
 */
class RepairEngine(
    private val checks: RepairChecks,
    private val journal: RepairJournal = RepairJournal(),
    private val now: () -> Long = System::currentTimeMillis,
    private val timeoutMs: (RepairStep) -> Long = ::defaultTimeout,
    private val fixTimeoutMs: Long = FIX_TIMEOUT_MS,
) {

    suspend fun run(onProgress: (RepairProgress) -> Unit): RepairProgress {
        val steps = LinkedHashMap<RepairStep, StepState>()
        RepairPlan.ORDER.forEach { steps[it] = StepState.Pending }
        fun publish(undoing: Boolean = false) = RepairProgress(LinkedHashMap(steps), undoing).also(onProgress)
        publish()
        val done = LinkedHashMap<RepairStep, StepResult>()
        // The checks fixed in this run, with the result the fix acted on (a stop that reverses the fix shows it again).
        val fixedFrom = LinkedHashMap<RepairStep, StepResult>()
        try {
            for (step in RepairPlan.ORDER) {
                val started = now()
                val skip = RepairPlan.skipReason(step, done)
                var result = if (skip != null) {
                    StepResult.skipped(skip)
                } else {
                    steps[step] = StepState.Running
                    publish()
                    runOne(step, done)
                }
                if (result.status == StepStatus.FAIL || result.status == StepStatus.WARN) {
                    result = tryFixes(step, result, done, fixedFrom = fixedFrom)
                }
                // A change kept only while this check passes (the VPN raised for it) goes when it does not.
                if (!result.status.passed && journal.restoreKeptBy(step).isNotEmpty()) settle(wait = true)
                result = result.copy(startedAt = started, elapsedMs = (now() - started).coerceAtLeast(0L))
                done[step] = result
                steps[step] = StepState.Done(result)
                publish()
            }
        } catch (e: CancellationException) {
            for (step in RepairPlan.ORDER) {
                if (steps[step] !is StepState.Done) steps[step] = StepState.Done(StepResult.skipped(SkipReason.STOPPED))
            }
            // The stop puts back every change of the run, the kept fixes too, before the cancellation goes on.
            withContext(NonCancellable) {
                val restored = if (journal.applied.isNotEmpty()) {
                    publish(undoing = true)
                    journal.restoreAll().also { settle(wait = false) }
                } else {
                    emptyList()
                }
                // A check whose fix was reversed is no longer fixed: it shows what it found and that the fix was undone.
                // A fix whose restore failed is still in effect (UnrestoredChanges retries it), one whose setting was
                // changed since was superseded, and an update of provider content (routes, subscription) stays: those
                // stay «исправлено».
                val reversed = restored.filter { it.reversed }.map { it.step to it.kind }.toSet()
                // The reversed row shows the state the fix acted on (its summary too: after an undone switch the
                // current server is the one that does not answer again), plus that the fix was undone.
                for ((step, before) in fixedFrom) {
                    val result = (steps[step] as? StepState.Done)?.result ?: continue
                    if (result.status != StepStatus.FIXED || (step to result.fix) !in reversed) continue
                    steps[step] = StepState.Done(
                        before.copy(
                            fix = null,
                            undoneFix = result.fix,
                            fixChange = result.fixChange,
                            startedAt = result.startedAt,
                            elapsedMs = result.elapsedMs,
                        )
                    )
                }
                publish()
            }
            throw e
        }
        return RepairProgress(LinkedHashMap(steps))
    }

    /** The fixes offered for [result] of [step], but none of the kinds [tried] already in this step. */
    private suspend fun candidates(
        step: RepairStep,
        result: StepResult,
        done: Map<RepairStep, StepResult>,
        tried: Set<FixKind>,
    ): List<RepairFix>? = try {
        checks.fixesFor(step, result, done).filter { it.kind !in tried }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        null
    }

    /**
     * The fixes for the [failed] result of [step], one after another until one makes the check pass; the result a
     * successful fix acted on goes to [fixedFrom] (the original failure, or the partial progress before a second fix).
     */
    private suspend fun tryFixes(
        step: RepairStep,
        failed: StepResult,
        done: Map<RepairStep, StepResult>,
        tried: Set<FixKind> = emptySet(),
        fixedFrom: MutableMap<RepairStep, StepResult>,
    ): StepResult {
        // Fixes put back because they did not help: only reported (repair_run), the run goes on as before.
        val rolledBack = ArrayList<FixKind>()
        for (fix in candidates(step, failed, done, tried).orEmpty()) {
            val entry = journal.record(
                step, fix.kind, stillOurs = fix::stillApplied, reversible = fix.reversible,
                key = fix.change?.setting, restore = fix::restore,
            )
            val recheck = try {
                withTimeout(fixTimeoutMs) {
                    fix.apply()
                    fix.recheck() ?: checks.run(step, done)
                }
            } catch (e: TimeoutCancellationException) {
                null
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                null
            }
            if (recheck != null && recheck.status.passed) {
                // Partial progress: the check passes with a warning that further fixes can act on (a subscription
                // update made other servers answer, the selected one still does not). It is not fixed until one of
                // them makes it pass; this change stays either way.
                if (recheck.status == StepStatus.WARN) {
                    val tried2 = tried + fix.kind
                    val partial = recheck.copy(values = failed.values + recheck.values, rolledBack = failed.rolledBack + rolledBack)
                    // The follow-up fixes could not be looked up: the warning stays, it is no fix.
                    val more = candidates(step, recheck, done, tried2) ?: return partial
                    if (more.isNotEmpty()) {
                        val further = tryFixes(step, recheck.copy(rolledBack = partial.rolledBack), done, tried2, fixedFrom)
                        // A follow-up fix whose change could not be put back says so on the warning. The fixes put back
                        // before and after the warning are all reported (further carries partial's list on).
                        return if (further.status == StepStatus.FIXED) further else partial.copy(note = further.note ?: partial.note, rolledBack = further.rolledBack)
                    }
                    // No follow-up for a warning that says the check's own problem remains (the selected server does
                    // not answer): still no fix.
                    if (recheck.findings.any { it in UNRESOLVED }) return partial
                }
                fixedFrom[step] = failed
                return failed.copy(
                    status = StepStatus.FIXED,
                    fix = fix.kind,
                    fixChange = fix.change,
                    // A full recheck brings the servers as they are now (after a subscription update, the server it
                    // chose for the checks through the VPN); a light one has none, and the summary found stays.
                    servers = recheck.servers ?: failed.servers,
                    values = failed.values + recheck.values,
                    rolledBack = failed.rolledBack + rolledBack,
                )
            }
            // connection-repair "Откат неудачного исправления": the setting goes back before anything else is tried.
            // A restore that fails is tried once more; if the change still cannot be put back, no other fix is tried
            // on top of it, and the result says so (the checks after it measure the state that is in effect).
            if (!journal.restore(entry) && !journal.restore(entry)) {
                return failed.copy(note = "the ${fix.kind.name.lowercase()} change could not be put back", rolledBack = failed.rolledBack + rolledBack)
            }
            rolledBack.add(fix.kind)
            settle(wait = true)
        }
        return if (rolledBack.isEmpty()) failed else failed.copy(rolledBack = failed.rolledBack + rolledBack)
    }

    private suspend fun settle(wait: Boolean) {
        try {
            if (wait) withTimeout(fixTimeoutMs) { checks.settle(true) } else checks.settle(false)
        } catch (e: TimeoutCancellationException) {
            Unit
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Unit
        }
    }

    private suspend fun runOne(step: RepairStep, done: Map<RepairStep, StepResult>): StepResult = try {
        withTimeout(timeoutMs(step)) { checks.run(step, done) }
    } catch (e: TimeoutCancellationException) {
        StepResult.skipped(SkipReason.TIMED_OUT)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        StepResult.skipped(SkipReason.ERROR, note = "${e.javaClass.simpleName}: ${e.message}")
    }

    companion object {
        /** A fix with its reload and its recheck: a VPN reload may take a while on a slow device. */
        const val FIX_TIMEOUT_MS = 120_000L

        /**
         * Warnings that say the check's own problem is still there: a fix whose recheck ends with one of them is
         * partial progress, never «исправлено» (the selected server still does not answer).
         */
        private val UNRESOLVED = setOf(Finding.CURRENT_SERVER_DOWN)

        /**
         * The URL test of every server takes longest; the checks through the VPN may first ask for the VPN consent and
         * start the VPN.
         */
        fun defaultTimeout(step: RepairStep): Long = when (step) {
            RepairStep.SERVERS -> 150_000L
            RepairStep.DNS_VPN -> 150_000L
            RepairStep.SITES_VPN -> 150_000L
            else -> 30_000L
        }
    }
}
