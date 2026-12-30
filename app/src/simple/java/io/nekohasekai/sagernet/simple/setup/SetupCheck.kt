package io.nekohasekai.sagernet.simple.setup

import io.nekohasekai.sagernet.simple.repair.RepairChecks
import io.nekohasekai.sagernet.simple.repair.RepairEngine
import io.nekohasekai.sagernet.simple.repair.RepairStep
import io.nekohasekai.sagernet.simple.repair.SkipReason
import io.nekohasekai.sagernet.simple.repair.StepResult
import io.nekohasekai.sagernet.simple.repair.StepStatus
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withTimeout

/** The lines of the connection check. */
enum class CheckRow { SERVER, VPN, SITES, RUSSIAN }

enum class RowState { WAITING, RUNNING, OK, WARNING, FAILED }

/** Why the check did not pass. */
enum class CheckFailure(val row: CheckRow) {
    NO_INTERNET(CheckRow.SERVER),
    SERVER(CheckRow.SERVER),
    VPN_PERMISSION(CheckRow.VPN),
    OTHER_VPN(CheckRow.VPN),
    VPN_START(CheckRow.VPN),
    SITES(CheckRow.SITES),
}

data class CheckProgress(
    val rows: Map<CheckRow, RowState> = CheckRow.entries.associateWith { RowState.WAITING },
    val failure: CheckFailure? = null,
) {
    val passed: Boolean get() = failure == null && rows.values.all { it == RowState.OK || it == RowState.WARNING }

    fun with(row: CheckRow, state: RowState) = copy(rows = rows + (row to state))

    /** The check ends here: a line it was still on, before the one that failed, waits again. */
    fun failed(failure: CheckFailure) = copy(
        rows = rows.mapValues { (row, state) ->
            when {
                row == failure.row -> RowState.FAILED
                state == RowState.RUNNING -> RowState.WAITING
                else -> state
            }
        },
        failure = failure,
    )
}

/**
 * The connection check of the wizard: a few checks of «Починка» ([RepairChecks]) without its fixes, told in four lines.
 * No Android types: JVM unit tests cover which result ends it and how.
 */
class SetupCheck(
    private val checks: RepairChecks,
    private val timeoutMs: (RepairStep) -> Long = RepairEngine::defaultTimeout,
    private val onProgress: (CheckProgress) -> Unit,
) {
    private var progress = CheckProgress()

    private fun show(next: CheckProgress) {
        progress = next
        onProgress(next)
    }

    /** The VPN started for the check is connected; the sites are next. */
    fun vpnConnected() {
        if (progress.rows[CheckRow.VPN] == RowState.RUNNING) {
            show(progress.with(CheckRow.VPN, RowState.OK).with(CheckRow.SITES, RowState.RUNNING))
        }
    }

    suspend fun run(): CheckProgress {
        val done = LinkedHashMap<RepairStep, StepResult>()
        suspend fun check(step: RepairStep) = try {
            withTimeout(timeoutMs(step)) { checks.run(step, done) }
        } catch (e: TimeoutCancellationException) {
            StepResult.skipped(SkipReason.TIMED_OUT)
        }.also { done[step] = it }

        show(CheckProgress().with(CheckRow.SERVER, RowState.RUNNING))
        val internet = check(RepairStep.INTERNET)
        // Another app's VPN can keep this app off the network; the start of this one takes over from it.
        if (internet.skip == SkipReason.OTHER_VPN) return fail(CheckFailure.OTHER_VPN)
        if (!internet.status.passed) return fail(CheckFailure.NO_INTERNET)
        check(RepairStep.WHITELISTS)
        if (!check(RepairStep.SERVERS).status.passed) return fail(CheckFailure.SERVER)

        show(progress.with(CheckRow.SERVER, RowState.OK).with(CheckRow.VPN, RowState.RUNNING))
        val sites = check(RepairStep.SITES_VPN)
        if (!sites.status.passed) return fail(failureOf(sites))

        vpnConnected()
        show(progress.with(CheckRow.SITES, RowState.OK).with(CheckRow.RUSSIAN, RowState.RUNNING))
        // Abroad they may be closed to everyone: worth a word, not a reason to hold the user here.
        val russian = check(RepairStep.RU_DIRECT).status == StepStatus.OK
        show(progress.with(CheckRow.RUSSIAN, if (russian) RowState.OK else RowState.WARNING))
        return progress
    }

    private fun failureOf(sites: StepResult): CheckFailure = when (sites.skip) {
        SkipReason.NO_VPN_PERMISSION -> CheckFailure.VPN_PERMISSION
        SkipReason.OTHER_VPN -> CheckFailure.OTHER_VPN
        SkipReason.VPN_START_FAILED, SkipReason.VPN_OFF -> CheckFailure.VPN_START
        SkipReason.NO_WORKING_SERVER -> CheckFailure.SERVER
        // Failed, or no answer in time: the VPN is on by then, unless it never came up.
        else -> if (progress.rows[CheckRow.VPN] == RowState.OK) CheckFailure.SITES else CheckFailure.VPN_START
    }

    private fun fail(failure: CheckFailure): CheckProgress = progress.failed(failure).also(::show)
}
