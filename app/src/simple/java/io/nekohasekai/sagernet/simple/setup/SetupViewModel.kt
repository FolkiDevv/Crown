package io.nekohasekai.sagernet.simple.setup

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import io.nekohasekai.sagernet.SagerNet
import io.nekohasekai.sagernet.ktx.Logs
import io.nekohasekai.sagernet.simple.add.ImportSummary
import io.nekohasekai.sagernet.simple.modes.TrafficModes
import io.nekohasekai.sagernet.simple.repair.DeviceRepairChecks
import io.nekohasekai.sagernet.simple.repair.RepairEnvironment
import io.nekohasekai.sagernet.simple.repair.RepairJournal
import io.nekohasekai.sagernet.simple.repair.RepairLog
import io.nekohasekai.sagernet.simple.repair.RepairStep
import io.nekohasekai.sagernet.simple.repair.RepairStopGate
import io.nekohasekai.sagernet.simple.repair.SerialRuns
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

data class SetupUiState(
    val step: SetupStep,
    /** The permissions this device asks for, and those given. */
    val needed: List<SetupPermission> = emptyList(),
    val granted: Set<SetupPermission> = emptySet(),
    /** The permission screen shown. */
    val permission: SetupPermission? = null,
    /** The user came back from Android without giving [permission]. */
    val refused: Boolean = false,
    /** The user came back from the vendor's autostart screen: is the switch on? */
    val autostartQuestion: Boolean = false,
    /** Another app's VPN is on: the consent turns it off. */
    val otherVpn: Boolean = false,
    /** The host of the link that waits for the server step; "" when the link names none, null when nothing waits. */
    val linkHost: String? = null,
    val cameraRefused: Boolean = false,
    /** The subscription added on the server step, for the first line of the check. */
    val added: ImportSummary? = null,
    val check: CheckProgress = CheckProgress(),
    val checking: Boolean = false,
    /** «Починка» was opened from the failed check. */
    val repaired: Boolean = false,
    /** The check opened from the card on home, after the wizard. */
    val recheck: Boolean = false,
    /** The check was put off: home shows a card. */
    val unchecked: Boolean = false,
    /** Grows when the check on the screen is to start again. */
    val checkRequests: Int = 0,
    val tileAdded: Boolean = false,
    val tour: TourStep = TourStep.WAITING,
) {
    val finished: Boolean get() = step == SetupStep.FINISHED

    /** The wizard, or its check alone, covers the interface. */
    val open: Boolean get() = !finished || recheck

    /** The required permissions that are missing, for the card on home and the settings. */
    val missing: List<SetupPermission> get() = SetupPlan.missing(needed, granted)

    /** The step where something is added: the check follows by itself, in place of the summary. */
    val adds: Boolean get() = step == SetupStep.SERVER || step == SetupStep.CHECK

    /** What another app sends to add waits for the server step. */
    val holdsImports: Boolean get() = step == SetupStep.WELCOME || step == SetupStep.PERMISSIONS
}

/**
 * The wizard of the first start (simple-ui "Мастер первого запуска"), the permissions after it and the hints. The place
 * is stored at each step ([SetupStore]): Android ends the app's processes when some of these permissions change.
 */
class SetupViewModel(application: Application) : AndroidViewModel(application) {

    private val store = SetupStore.of(application)
    val permissions = SetupPermissions(application, store)

    private val mutableState = MutableStateFlow(
        SetupUiState(
            step = store.step,
            permission = store.permission,
            linkHost = store.link?.let(::hostOf),
            unchecked = store.unchecked,
            tour = store.tour,
        )
    )
    val state: StateFlow<SetupUiState> = mutableState.asStateFlow()

    /** Screens of Android that turned out to be missing: their permissions are not asked for. */
    private val unavailable = HashSet<SetupPermission>()

    /** `VpnService.prepare` said the consent is there although its stored mark could not be read. */
    private var vpnPrepared = false

    private var advance: Job? = null

    // ------------------------------------------------------------------------------------------------ permissions

    /** Reads the permissions again; [serviceOff]: a VPN seen now belongs to another app. */
    fun refresh(serviceOff: Boolean) {
        val needed = permissions.needed() - unavailable
        val granted = permissions.granted() + if (vpnPrepared) setOf(SetupPermission.VPN) else emptySet()
        val before = state.value
        mutableState.update {
            it.copy(
                needed = needed,
                granted = granted,
                refused = it.refused && it.permission !in granted,
                otherVpn = serviceOff && SetupPermission.VPN !in granted && SetupPermissions.vpnNetworkPresent(),
                autostartQuestion = store.autostartOpened,
            )
        }
        if (before.step != SetupStep.PERMISSIONS) return
        val current = before.permission
        when {
            current == null || current !in needed -> openPermission(SetupPlan.next(needed, granted, current))
            // Given just now, not opened again with «Назад»: the next screen comes by itself.
            current in granted && (store.asking || before.needed.isNotEmpty() && current !in before.granted) -> advanceSoon()
        }
    }

    /** Android is asked for the permission shown. */
    fun asked() {
        store.asking = true
    }

    /** The user is back from a request of Android. */
    fun returned(serviceOff: Boolean) {
        refresh(serviceOff)
        if (state.value.let { it.permission !in it.granted }) store.asking = false
        mutableState.update {
            it.copy(refused = it.permission != null && it.permission !in it.granted && !it.autostartQuestion)
        }
    }

    /** `VpnService.prepare` found the consent given. */
    fun vpnPrepared(serviceOff: Boolean) {
        vpnPrepared = true
        refresh(serviceOff)
    }

    /** Android has no screen for [permission]: it is not asked for. */
    fun unavailable(permission: SetupPermission, serviceOff: Boolean) {
        Logs.w("simple setup: no screen for ${permission.name.lowercase()}")
        unavailable += permission
        refresh(serviceOff)
    }

    fun autostartOpened() {
        store.autostartOpened = true
        mutableState.update { it.copy(autostartQuestion = false) }
    }

    /** The answer about the vendor's switch: on, or no such switch. */
    fun autostartAnswered(serviceOff: Boolean) {
        store.autostartOpened = false
        store.autostartAnswered = true
        refresh(serviceOff)
    }

    fun autostartQuestionClosed() {
        store.autostartOpened = false
        mutableState.update { it.copy(autostartQuestion = false, refused = it.permission == SetupPermission.AUTOSTART) }
    }

    private fun advanceSoon() {
        if (advance?.isActive == true) return
        advance = viewModelScope.launch {
            // The check mark is seen before the screen changes.
            delay(ADVANCE_MS)
            nextPermission()
        }
    }

    /** «Дальше»: the next permission not given yet, or the server step. */
    fun nextPermission() {
        val now = state.value
        if (now.step != SetupStep.PERMISSIONS) return
        openPermission(SetupPlan.next(now.needed, now.granted, now.permission))
    }

    private fun openPermission(permission: SetupPermission?) {
        advance?.cancel()
        if (permission == null) return toServer()
        store.permission = permission
        store.asking = false
        mutableState.update { it.copy(permission = permission, refused = false) }
    }

    /** «Дальше без уведомлений». */
    fun skipPermission() {
        val now = state.value
        val current = now.permission ?: return
        if (current.required) return
        // Counted as given only here: the plan would come back to it otherwise.
        openPermission(SetupPlan.next(now.needed, now.granted + current, current))
    }

    // ------------------------------------------------------------------------------------------------ steps

    fun start() {
        store.step = SetupStep.PERMISSIONS
        val now = state.value
        mutableState.update { it.copy(step = SetupStep.PERMISSIONS) }
        openPermission(SetupPlan.next(now.needed, now.granted, null))
    }

    /** «Назад»; false: the wizard is on its first screen, or on the last one, and the app closes. */
    fun back(): Boolean {
        val now = state.value
        advance?.cancel()
        when {
            now.recheck -> closeRecheck()
            now.step == SetupStep.PERMISSIONS -> {
                val previous = now.permission?.let { SetupPlan.previous(now.needed, it) }
                if (previous != null) openPermission(previous) else show(SetupStep.WELCOME)
            }

            now.step == SetupStep.SERVER -> {
                val last = now.needed.lastOrNull()
                if (last == null) {
                    show(SetupStep.WELCOME)
                } else {
                    show(SetupStep.PERMISSIONS)
                    openPermission(last)
                }
            }

            now.step == SetupStep.CHECK -> {
                stopCheck()
                show(SetupStep.SERVER)
            }

            else -> return false
        }
        return true
    }

    private fun show(step: SetupStep) {
        store.step = step
        mutableState.update { it.copy(step = step) }
    }

    /** The server step, or the check at once when there are servers already. */
    private fun toServer() {
        viewModelScope.launch {
            val servers = withContext(Dispatchers.IO) {
                runCatching { TrafficModes.hasServers() }.onFailure { Logs.w(it) }.getOrDefault(false)
            }
            if (state.value.step == SetupStep.PERMISSIONS) {
                // A waiting link or file is asked about first, also when there are servers.
                if (servers && state.value.linkHost == null) toCheck() else show(SetupStep.SERVER)
            }
        }
    }

    fun toCheck() {
        stopCheck()
        mutableState.update { it.copy(check = CheckProgress(), repaired = false, cameraRefused = false) }
        show(SetupStep.CHECK)
    }

    /** Something was added on the server step, or over the check from another app: the check starts from the beginning. */
    fun checkAdded(summary: ImportSummary?) {
        mutableState.update { it.copy(added = summary) }
        toCheck()
        requestCheck()
    }

    /** «Добавить другую подписку», also from «Починка». */
    fun addAnother() {
        stopCheck()
        mutableState.update { it.copy(recheck = false, added = null, check = CheckProgress(), repaired = false) }
        if (!state.value.finished) show(SetupStep.SERVER)
    }

    /** Leaves the wizard: at its end, with «Добавить позже» or with «Проверить позже». */
    fun finish() {
        stopCheck()
        store.permission = null
        mutableState.update { it.copy(permission = null, added = null, recheck = false) }
        show(SetupStep.FINISHED)
    }

    // ------------------------------------------------------------------------------------------------ adding

    /** A text another app sent before the server step: kept until it is confirmed or turned down there. */
    fun holdLink(text: String) {
        store.link = text
        mutableState.update { it.copy(linkHost = store.link?.let(::hostOf)) }
    }

    /** A file another app sent waits for the server step; the activity keeps its intent. */
    fun holdsFile(held: Boolean) = mutableState.update { it.copy(linkHost = if (held) "" else store.link?.let(::hostOf)) }

    private var linkOffered = false

    /** The waiting link, once for this screen; it stays stored until [linkTaken]. */
    fun offerLink(): String? = if (linkOffered) null else store.link?.also { linkOffered = true }

    fun linkTaken() {
        store.link = null
        linkOffered = false
        mutableState.update { it.copy(linkHost = null) }
    }

    fun cameraRefused(refused: Boolean) = mutableState.update { it.copy(cameraRefused = refused) }

    // ------------------------------------------------------------------------------------------------ the check

    private var checkJob: Job? = null
    private var runs = 0

    /** Owns the runs: closed with this view model, it stops the newest one first ([SerialRuns.Owner]). */
    private val runOwner = SerialRuns.Owner(Dispatchers.Main.immediate).also { addCloseable(it) }

    /** The check starts again although its result is on the screen: after «Починка», a takeover of the VPN, a new server. */
    private var again = false

    /** The check's screen is shown: it starts by itself, and again after «Починка». */
    fun checkShown(environment: RepairEnvironment) {
        if (state.value.check.failure != null && !again) return
        startCheck(environment)
    }

    private fun requestCheck() {
        again = true
        mutableState.update { it.copy(checkRequests = it.checkRequests + 1) }
    }

    /** This app took the VPN over from another one: the check starts again once that VPN is gone. */
    fun vpnTaken() {
        viewModelScope.launch {
            withTimeoutOrNull(TAKEOVER_MS) { while (SetupPermissions.vpnNetworkPresent()) delay(100) }
            requestCheck()
        }
    }

    fun startCheck(environment: RepairEnvironment) {
        if (checkJob?.isActive == true) return
        again = false
        val run = ++runs
        // A stopped run still putting its changes back must not overwrite the state of the next one.
        fun publish(change: (SetupUiState) -> SetupUiState) {
            if (run == runs) mutableState.update(change)
        }
        publish { it.copy(check = CheckProgress(), checking = true) }
        val gate = RepairStopGate().also { runOwner.gate = it }
        // One after another with the runs of «Починка»: each reads the settings only after the other put its own back.
        checkJob = RepairLog.runs.launch(runOwner.scope) {
            // As each run of «Починка»: what an earlier one could not put back is tried again first.
            RepairLog.unrestored.retryUnlessCancelled()
            val journal = RepairLog.journal()
            lateinit var check: SetupCheck
            val checks = DeviceRepairChecks(getApplication(), environment.whenVpnAnswers { check.vpnConnected() }, journal, gate)
            check = SetupCheck(checks) { progress -> publish { it.copy(check = progress) } }
            var passed = false
            try {
                val result = check.run()
                passed = result.passed
                Logs.i("simple setup: the check ${result.failure?.let { "failed: ${it.name.lowercase()}" } ?: "passed"}")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Logs.w("simple setup: the check", e)
                publish { it.copy(check = it.check.failed(CheckFailure.SERVER)) }
            } finally {
                // The VPN and the server chosen for the check stay only when it passed, as in «Починка».
                withContext(NonCancellable) {
                    if (!passed && journal.restoreKeptBy(RepairStep.SITES_VPN).isNotEmpty()) checks.settle(false)
                }
                RepairLog.unrestored.keep(journal, checks)
                publish { it.copy(checking = false) }
            }
            if (passed) {
                delay(PASSED_MS)
                onPassed()
            }
        }
    }

    private fun stopCheck() {
        runOwner.gate?.close()
        checkJob?.cancel()
        checkJob = null
        again = false
    }

    private fun onPassed() {
        store.unchecked = false
        mutableState.update { it.copy(unchecked = false) }
        when {
            state.value.recheck -> closeRecheck()
            state.value.step != SetupStep.CHECK -> Unit
            // Android TV has no quick settings; nothing else is left to set there.
            SagerNet.isTv -> finish()
            else -> show(SetupStep.DONE)
        }
    }

    fun repairOpened() {
        stopCheck()
        again = true
        mutableState.update { it.copy(repaired = true) }
    }

    /** «Проверить позже»: home reminds of it until the check passes. */
    fun checkLater() {
        store.unchecked = true
        mutableState.update { it.copy(unchecked = true) }
        finish()
    }

    /** The card on home: the check alone. */
    fun openRecheck() = mutableState.update { it.copy(recheck = true, check = CheckProgress(), repaired = false) }

    private fun closeRecheck() {
        stopCheck()
        mutableState.update { it.copy(recheck = false) }
    }

    /** The last screen has yet to turn «Подключаться при включении устройства» on. */
    val autoConnectDue: Boolean get() = !store.autoConnectSet

    /** True once, when it is to be turned on. */
    fun takeAutoConnect(): Boolean = !store.autoConnectSet.also { store.autoConnectSet = true }

    fun tileAdded() = mutableState.update { it.copy(tileAdded = true) }

    // ------------------------------------------------------------------------------------------------ hints

    fun showTour(step: TourStep) {
        store.tour = step
        mutableState.update { it.copy(tour = step) }
    }

    private fun hostOf(text: String): String =
        Regex("""https?://([^/?#\s]+)""").find(text)?.groupValues?.get(1)?.substringAfterLast('@')?.substringBefore(':').orEmpty()

    private companion object {
        const val ADVANCE_MS = 450L

        /** The four check marks are seen before the screen changes. */
        const val PASSED_MS = 700L

        /** The network of the other VPN goes away a moment after its app loses it. */
        const val TAKEOVER_MS = 3_000L
    }
}

/** This environment, telling [onAnswer] when the connected VPN is asked for the first time. */
private fun RepairEnvironment.whenVpnAnswers(onAnswer: () -> Unit) = RepairEnvironment(
    vpnConnected = vpnConnected,
    serviceOff = serviceOff,
    testConnection = { timeoutMs ->
        withContext(Dispatchers.Main.immediate) { onAnswer() }
        testConnection(timeoutMs)
    },
    requestConsent = requestConsent,
    startVpn = startVpn,
    stopVpn = stopVpn,
    connects = connects,
    awaitConnected = awaitConnected,
    mayStartVpn = mayStartVpn,
    canTestConnection = canTestConnection,
)
