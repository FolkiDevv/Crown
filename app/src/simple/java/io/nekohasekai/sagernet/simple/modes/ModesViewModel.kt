package io.nekohasekai.sagernet.simple.modes

import android.app.Application
import androidx.annotation.StringRes
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.database.DataStore
import io.nekohasekai.sagernet.database.GroupRepo
import io.nekohasekai.sagernet.database.ProxyGroup
import io.nekohasekai.sagernet.ktx.Logs
import io.nekohasekai.sagernet.simple.regime.RegimeStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** The two app lists the simple UI keeps. */
enum class AppList {
    /** The apps of «Только выбранные приложения». */
    SELECTED,

    /** «Приложения без VPN». */
    BYPASS,
}

data class AppEdit(val list: AppList, val original: List<String>, val packages: List<String>, val revision: Long)

data class ModesUiState(
    val adBlock: Boolean = false,
    val services: Map<ServicePreset, Direction> = emptyMap(),
    val selected: List<String> = emptyList(),
    val bypass: List<String> = emptyList(),
    val revision: Long = 0,
    val mode: TrafficMode = TrafficMode.AUTO,
    /** null until read. */
    val card: ModeCard? = null,
    /** The apps the per-app scope in effect names (read with [card]); null when it names none. */
    val coverage: AppCoverage? = null,
    /** «Только выбранные приложения» lost its last app and «Авто» took over. */
    val fallback: Boolean = false,
    /** A mode is being applied. */
    val busy: Boolean = false,
    /** Counts finished applications, so the home screen reads the server again after one (it may have changed). */
    val applied: Int = 0,
)

/**
 * The traffic modes for the settings section and the home screen's mode card. On its first start the simple UI puts
 * the stored (or default) mode into effect; afterwards a mode is applied when the user picks it or edits one of its
 * app lists, so routing chosen in the classic interface stays until then (the card then shows it as custom routing).
 */
class ModesViewModel(application: Application) : AndroidViewModel(application),
    GroupRepo.Listener {

    private val mutableState = MutableStateFlow(ModesUiState())
    val state: StateFlow<ModesUiState> = mutableState.asStateFlow()

    private val mutableMessages = MutableSharedFlow<Int>(extraBufferCapacity = 4)

    /** One-off snackbar texts (string resources) for the settings section. */
    val messages: SharedFlow<Int> = mutableMessages.asSharedFlow()

    private val work = Mutex()

    /** An application is running; the screen disables the choices meanwhile. */
    @Volatile
    private var busy = false

    @Volatile
    private var applied = 0

    init {
        GroupRepo.addListener(this)
        viewModelScope.launch {
            applying {
                // The first start, or an include list without apps left behind: apply now. Otherwise only bring the
                // managed entities up to date (groups added meanwhile, a newer configuration).
                val applyNow = withContext(Dispatchers.IO) {
                    !TrafficModes.isModeStored() || TrafficModeApplier.hasEmptyIncludeList()
                }
                if (applyNow) {
                    TrafficModeApplier.apply(getApplication())
                } else {
                    TrafficModeApplier.ensure(getApplication())
                }
            }
        }
    }

    /**
     * Reads the state again (the screen came back, the service state changed); creates the managed entities that
     * could not be created before (the auto-selectors wait for the first server).
     */
    fun refresh() {
        viewModelScope.launch {
            withContext(Dispatchers.IO) {
                try {
                    val ids = TrafficModes.managedIds()
                    if (TrafficModes.isModeStored() && listOf(ids.smartRoute, ids.whitelistRoute, ids.auto, ids.autoWhitelist).any { it <= 0L }) {
                        work.withLock { TrafficModeApplier.ensure(getApplication()) }
                    }
                } catch (e: Exception) {
                    Logs.w(e)
                }
            }
            publish()
        }
    }

    fun select(mode: TrafficMode) {
        if (busy) return
        viewModelScope.launch { applying { TrafficModeApplier.select(getApplication(), mode) } }
    }

    fun saveApps(edit: AppEdit) {
        if (busy) return
        viewModelScope.launch { applying { TrafficModeApplier.saveApps(getApplication(), edit) } }
    }

    fun setService(service: ServicePreset, direction: Direction) {
        if (busy || state.value.services[service] == direction) return
        viewModelScope.launch {
            applying {
                withContext(Dispatchers.IO) { service.save(direction) }
                TrafficModeApplier.routingOptionsChanged()
            }
        }
    }

    fun setAdBlock(enabled: Boolean) {
        if (busy || state.value.card == null || state.value.adBlock == enabled) return
        viewModelScope.launch {
            applying {
                withContext(Dispatchers.IO) { DataStore.adblockEnable = enabled }
                TrafficModeApplier.routingOptionsChanged()
            }
        }
    }

    fun dismissFallback() {
        viewModelScope.launch {
            withContext(Dispatchers.IO) { TrafficModes.setFallbackNotice(false) }
            publish()
        }
    }

    override fun onCleared() {
        GroupRepo.removeListener(this)
        super.onCleared()
    }

    // The managed auto-selectors follow the groups (design.md D5).
    override suspend fun groupAdd(group: ProxyGroup) = syncGroups()
    override suspend fun groupRemoved(groupId: Long) = syncGroups()
    override suspend fun groupUpdated(group: ProxyGroup) = Unit
    override suspend fun groupUpdated(groupId: Long) = Unit

    /**
     * Brings the managed auto-selectors' groups up to date. GroupRepo's listeners only hear about groups added in this
     * process; a subscription added through SubscriptionClient is created in `:bg`, so the add flow calls this itself.
     */
    fun syncGroups() {
        viewModelScope.launch {
            work.withLock {
                withContext(Dispatchers.IO) {
                    try {
                        TrafficModeApplier.ensure(getApplication())
                    } catch (e: Exception) {
                        Logs.w(e)
                    }
                }
            }
        }
    }

    /** Runs [block] (an application) with the busy flag, reports a fallback to «Авто», and publishes the result. */
    private suspend fun applying(block: suspend () -> Any?) {
        work.withLock {
            busy = true
            mutableState.value = mutableState.value.copy(busy = true)
            try {
                val result = block()
                if ((result as? TrafficModeApplier.Result)?.fellBack == true) {
                    mutableMessages.tryEmit(R.string.simple_mode_fallback_auto)
                }
            } catch (e: Exception) {
                Logs.w("simple modes: applying failed", e)
                message(R.string.simple_mode_apply_failed)
            } finally {
                busy = false
                applied++
                publish()
            }
        }
    }

    private fun message(@StringRes text: Int) {
        mutableMessages.tryEmit(text)
    }

    private suspend fun publish() {
        val next = withContext(Dispatchers.IO) {
            try {
                val mode = TrafficModes.mode()
                val scope = PerAppScope(DataStore.proxyApps, DataStore.bypass, TrafficModePlan.parseList(DataStore.individual))
                // `:bg` clears the flag when the VPN stops, but not when it is killed: with no core it is stale.
                val whitelistRules = DataStore.serviceState.started && RegimeStore.whitelistRulesRunning()
                ModesUiState(
                    mode = mode,
                    card = TrafficModePlan.card(mode, DataStore.currentRouteId, TrafficModes.managedIds(), scope, whitelistRules),
                    coverage = TrafficModePlan.coverage(scope, getApplication<Application>().packageName),
                    adBlock = DataStore.adblockEnable,
                    services = ServicePreset.read(),
                    revision = TrafficModes.modeRevision(),
                    selected = TrafficModes.selectedApps(),
                    bypass = TrafficModes.bypassApps(),
                    fallback = TrafficModes.fallbackNotice(),
                    busy = false,
                )
            } catch (e: Exception) {
                Logs.w(e)
                null
            }
        } ?: return
        mutableState.value = next.copy(busy = busy, applied = applied)
    }

}
