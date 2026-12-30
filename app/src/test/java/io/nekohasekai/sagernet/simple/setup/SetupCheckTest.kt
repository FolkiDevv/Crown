package io.nekohasekai.sagernet.simple.setup

import io.nekohasekai.sagernet.simple.repair.RepairChecks
import io.nekohasekai.sagernet.simple.repair.RepairStep
import io.nekohasekai.sagernet.simple.repair.SkipReason
import io.nekohasekai.sagernet.simple.repair.StepResult
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** What each result of the checks means for the wizard's last step. */
class SetupCheckTest {

    private val shown = ArrayList<CheckProgress>()
    private val ran = ArrayList<RepairStep>()

    private fun check(vararg results: Pair<RepairStep, StepResult>, hangs: RepairStep? = null, connects: Boolean = true): CheckProgress {
        lateinit var check: SetupCheck
        val checks = RepairChecks { step, _ ->
            ran += step
            if (step == RepairStep.SITES_VPN && connects) check.vpnConnected()
            if (step == hangs) delay(60_000)
            results.toMap()[step] ?: StepResult.ok()
        }
        check = SetupCheck(checks, timeoutMs = { 200 }) { shown += it }
        return runBlocking { check.run() }
    }

    @Test
    fun allPassedOneAfterAnother() {
        val result = check()
        assertTrue(result.passed)
        assertEquals(RowState.RUNNING, shown.first().rows[CheckRow.SERVER])
        assertTrue(shown.any { it.rows[CheckRow.VPN] == RowState.OK && it.rows[CheckRow.SITES] == RowState.RUNNING })
        assertEquals(result, shown.last())
    }

    @Test
    fun russianSitesOnlyWarn() {
        val result = check(RepairStep.RU_DIRECT to StepResult.fail())
        assertTrue(result.passed)
        assertEquals(RowState.WARNING, result.rows[CheckRow.RUSSIAN])
    }

    @Test
    fun aFailureEndsTheCheck() {
        val result = check(RepairStep.SERVERS to StepResult.fail())
        assertEquals(CheckFailure.SERVER, result.failure)
        assertFalse(result.passed)
        assertEquals(RowState.FAILED, result.rows[CheckRow.SERVER])
        assertFalse(RepairStep.SITES_VPN in ran)
    }

    @Test
    fun theReasonOfTheVpnIsTold() {
        fun reason(skip: SkipReason, connects: Boolean = false) =
            check(RepairStep.SITES_VPN to StepResult.skipped(skip), connects = connects).failure
        assertEquals(CheckFailure.VPN_PERMISSION, reason(SkipReason.NO_VPN_PERMISSION))
        assertEquals(CheckFailure.OTHER_VPN, reason(SkipReason.OTHER_VPN))
        assertEquals(CheckFailure.VPN_START, reason(SkipReason.VPN_START_FAILED))
        assertEquals(CheckFailure.NO_INTERNET, check(RepairStep.INTERNET to StepResult.fail()).failure)
        assertEquals(CheckFailure.OTHER_VPN, check(RepairStep.INTERNET to StepResult.skipped(SkipReason.OTHER_VPN)).failure)
        assertEquals(CheckFailure.SITES, check(RepairStep.SITES_VPN to StepResult.fail()).failure)
    }

    @Test
    fun nothingRunsAfterAFailure() {
        val otherVpn = check(RepairStep.INTERNET to StepResult.skipped(SkipReason.OTHER_VPN))
        val late = check(RepairStep.SITES_VPN to StepResult.skipped(SkipReason.NO_WORKING_SERVER))
        for (result in listOf(otherVpn, late)) assertFalse(result.rows.toString(), RowState.RUNNING in result.rows.values)
    }

    @Test
    fun aCheckThatHangsFails() {
        assertEquals(CheckFailure.SITES, check(hangs = RepairStep.SITES_VPN).failure)
        assertEquals(CheckFailure.VPN_START, check(hangs = RepairStep.SITES_VPN, connects = false).failure)
        assertEquals(CheckFailure.SERVER, check(hangs = RepairStep.SERVERS).failure)
    }
}
