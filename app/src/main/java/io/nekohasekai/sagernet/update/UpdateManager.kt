package io.nekohasekai.sagernet.update

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageInstaller
import android.os.Build
import androidx.core.content.ContextCompat
import io.nekohasekai.sagernet.BuildConfig
import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.bg.ProxyService
import io.nekohasekai.sagernet.bg.VpnService
import io.nekohasekai.sagernet.database.DataStore
import io.nekohasekai.sagernet.ktx.Logs
import io.nekohasekai.sagernet.ktx.broadcastReceiver
import io.nekohasekai.sagernet.ktx.app
import io.nekohasekai.sagernet.ktx.readableMessage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

/**
 * Main-process updater state shared by [UpdateActivity] and the notifications: one check or download at a time
 * (the desktop's mu_download_update), download into noBackupFilesDir/update/, verify, install.
 */
object UpdateManager {

    sealed class State {
        object Idle : State()
        object Checking : State()
        object UpToDate : State()
        class Available(val offer: UpdateChecker.Offer) : State()
        class Downloading(val offer: UpdateChecker.Offer, val done: Long, val total: Long) : State()
        class Verifying(val offer: UpdateChecker.Offer) : State()
        class Installing(val offer: UpdateChecker.Offer) : State()
        class Failed(val offer: UpdateChecker.Offer?, val message: String) : State()

        // Installing only waits for the installer's answer, which may never come; it can be dismissed.
        val busy get() = this is Checking || this is Downloading || this is Verifying
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _state = MutableStateFlow<State>(State.Idle)
    val state: StateFlow<State> get() = _state

    @Volatile
    private var job: Job? = null

    private val _dialogShown = MutableStateFlow(false)

    /** Whether [UpdateActivity] is on screen: the simple interface keeps its update sheet closed meanwhile. */
    val dialogShown: StateFlow<Boolean> get() = _dialogShown

    /** Set by [UpdateActivity] while it shows the state, so failures need no notification. */
    var uiVisible: Boolean
        get() = _dialogShown.value
        set(value) {
            _dialogShown.value = value
        }

    private val _known = MutableStateFlow<UpdateChecker.Offer?>(null)

    /**
     * The newest release the checks of this process found, kept after «Позже» (the simple interface's home card)
     * until a check finds none. A new process (the update installed) starts without it.
     */
    val known: StateFlow<UpdateChecker.Offer?> get() = _known

    @Volatile
    private var checkedAt = 0L

    /** The running check was started on entry: it ends showing only an offer the user did not skip. */
    @Volatile
    private var quietCheck = false

    /** How often entering the app asks GitHub again; in between, the release found last is offered again. */
    private const val ENTRY_INTERVAL = 6 * 60 * 60 * 1000L

    private val _ready = MutableStateFlow<String?>(null)
    val ready: StateFlow<String?> get() = _ready

    private var cacheRevision = 0L

    @Synchronized
    private fun refreshCache(cleanup: Boolean = false) {
        val revision = ++cacheRevision
        scope.launch {
            try {
                val cached = UpdateCache.restore(cleanup)
                val current = UpdateCache.current()
                synchronized(this@UpdateManager) {
                    if (revision != cacheRevision) return@launch
                    _ready.value = cached?.key?.takeIf { it == current?.key }
                    if (_known.value?.installable == true && _known.value?.key != current?.key) _known.value = null
                    val shown = (_state.value as? State.Available)?.offer
                    if (shown?.installable == true && shown.key != current?.key) _state.value = State.Idle
                    if (cached != null && cached.key == current?.key && !unwanted(cached) &&
                        DataStore.updateCheckAuto && _known.value?.key != cached.key) _known.value = cached
                }
            } catch (e: Exception) {
                Logs.w("Cannot restore update cache", e)
            }
        }
    }

    fun onAppStart(context: Context) {
        ContextCompat.registerReceiver(context, broadcastReceiver { _, _ -> refreshCache() },
            IntentFilter(UpdateCache.CHANGED), ContextCompat.RECEIVER_NOT_EXPORTED)
        refreshCache(cleanup = true)
        // A notification may still offer the release installed meanwhile (from the browser, or another way).
        UpdateNotifications.cancelInstalled(context)
        if (BuildConfig.IN_APP_UPDATER) UpdateScheduler.start()
    }

    /**
     * [quiet]: the check on entry ([checkOnEntry]), which ends [State.Idle] unless it finds a release the user did not
     * skip. A check asked while a quiet one runs turns it into a normal one.
     */
    @Synchronized
    fun check(quiet: Boolean = false) {
        if (_state.value.busy) {
            if (!quiet && _state.value is State.Checking) quietCheck = false
            return
        }
        quietCheck = quiet
        _state.value = State.Checking
        job = scope.launch {
            val checked = UpdateCache.check(if (quiet) UpdateCache.Check.ENTRY else UpdateCache.Check.MANUAL)
            val revision = synchronized(this@UpdateManager) { cacheRevision }
            val cached = try {
                UpdateCache.restore()
            } catch (_: Exception) {
                null
            }
            val result = if (checked is UpdateChecker.Result.Failed && cached != null)
                UpdateChecker.Result.Available(cached) else checked
            synchronized(this@UpdateManager) {
                // Inside the lock: cancel() takes it too, so a cancelled check never sets the state.
                ensureActive()
                if (revision == cacheRevision) {
                    cacheRevision++
                    _ready.value = cached?.key
                }
                when (result) {
                    is UpdateChecker.Result.UpToDate -> {
                        _known.value = null
                        checkedAt = System.currentTimeMillis()
                        // A notification of an earlier check may offer what is installed now.
                        UpdateNotifications.cancelAvailable(app)
                    }

                    is UpdateChecker.Result.Available -> {
                        _known.value = result.offer
                        checkedAt = System.currentTimeMillis()
                    }

                    is UpdateChecker.Result.Failed -> Unit
                }
                _state.value = when {
                    quietCheck && (result !is UpdateChecker.Result.Available || unwanted(result.offer)) -> State.Idle
                    result is UpdateChecker.Result.Available -> State.Available(result.offer)
                    result is UpdateChecker.Result.Failed -> State.Failed(null, result.message)
                    else -> State.UpToDate
                }
                quietCheck = false
            }
        }
    }

    /**
     * The simple interface opens: a new release is offered (its sheet) while the daily check is on. GitHub is asked
     * at most every [ENTRY_INTERVAL]; in between, the release found last is offered again.
     */
    @Synchronized
    fun checkOnEntry() {
        if (!BuildConfig.IN_APP_UPDATER || !DataStore.updateCheckAuto) return
        // A result the dialog left behind (closed with Back) does not hold off later entries.
        val state = _state.value
        if (state.busy || state is State.Installing || state is State.Available || _dialogShown.value) return
        if (System.currentTimeMillis() - checkedAt >= ENTRY_INTERVAL) return check(quiet = true)
        _known.value?.takeUnless(::unwanted)?.let { _state.value = State.Available(it) }
    }

    /** Offers [offer] again (the home card), unless an update is already under way. */
    @Synchronized
    fun offer(offer: UpdateChecker.Offer) {
        val state = _state.value
        if (!state.busy && state !is State.Installing) _state.value = State.Available(offer)
    }

    /**
     * Not offered unasked: the user chose «Пропустить эту версию» for [offer] in its notification, or turned the
     * pre-releases off after it was found.
     */
    fun unwanted(offer: UpdateChecker.Offer) =
        offer.versionCode != 0L && offer.versionCode == DataStore.updateSkippedVersionCode ||
            offer.release.prerelease && !DataStore.allowBetaUpdate

    /** «Пропустить эту версию» of the notification: the card and the sheet of that version go too. */
    @Synchronized
    fun skip(versionCode: Long) {
        DataStore.updateSkippedVersionCode = versionCode
        if (versionCode == 0L) return
        if (_known.value?.versionCode == versionCode) _known.value = null
        if ((_state.value as? State.Available)?.offer?.versionCode == versionCode) _state.value = State.Idle
    }

    @Synchronized
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    fun download(offer: UpdateChecker.Offer, cacheOnly: Boolean) {
        if (_state.value.busy || !offer.installable) return
        UpdateNotifications.cancelAvailable(app)
        val size = offer.expected!!.size
        _state.value = if (cacheOnly) State.Verifying(offer) else State.Downloading(offer, 0, size)
        job = scope.launch(start = CoroutineStart.ATOMIC) {
            try {
                ensureActive()
                UpdateCache.prepare(
                    offer,
                    progress = if (cacheOnly) null else { done ->
                        _state.value = State.Downloading(offer, done, size)
                        UpdateNotifications.progress(app, offer, done, size)
                    },
                    verifying = { _state.value = State.Verifying(offer) },
                ) { file ->
                    synchronized(this@UpdateManager) {
                        ensureActive()
                        cacheRevision++
                        _ready.value = offer.key
                        _state.value = State.Installing(offer)
                    }
                    DataStore.resumeAfterUpdate = if (isServiceRunning()) DataStore.selectedProxy else 0
                    UpdateNotifications.cancelAvailable(app)
                    UpdateNotifications.cancelProgress(app)
                    UpdateInstaller.install(app, file)
                }
            } catch (e: Exception) {
                // cancel() aborts the HTTP call too, which surfaces as an IOException
                if (e is CancellationException || !isActive) {
                    UpdateNotifications.cancelProgress(app)
                    _state.value = State.Available(offer)
                } else {
                    if (cacheOnly && _state.value !is State.Installing) {
                        _ready.value = null
                        refreshCache()
                    }
                    Logs.w("Update failed", e)
                    fail(offer, if (e is UpdateVerifier.Rejected) e.message!! else e.readableMessage)
                }
            }
        }
    }

    @Synchronized
    fun cancel() {
        if (!_state.value.busy) return
        job?.cancel()
        if (_state.value is State.Checking) _state.value = State.Idle
    }

    /** Leaves a finished state (offer shown, up to date, failure) once the UI is done with it. */
    @Synchronized
    fun dismiss() {
        if (!_state.value.busy) _state.value = State.Idle
    }

    private fun fail(offer: UpdateChecker.Offer?, message: String) {
        DataStore.resumeAfterUpdate = 0
        _state.value = State.Failed(offer, message)
        if (uiVisible) UpdateNotifications.cancelProgress(app) else UpdateNotifications.failed(app, message)
    }

    /** [UpdateReceiver]: the PackageInstaller session result. */
    fun onInstallStatus(context: Context, intent: Intent) {
        val offer = (_state.value as? State.Installing)?.offer
        when (val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                @Suppress("DEPRECATION")
                val confirm = (if (Build.VERSION.SDK_INT >= 33) {
                    intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
                } else intent.getParcelableExtra(Intent.EXTRA_INTENT)) ?: return
                if (isForeground()) {
                    try {
                        context.startActivity(confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                        return
                    } catch (e: Exception) {
                        Logs.w("Update: cannot open the installer", e)
                    }
                }
                UpdateNotifications.installPrompt(context, confirm)
            }

            PackageInstaller.STATUS_SUCCESS -> _state.value = State.Idle

            PackageInstaller.STATUS_FAILURE_ABORTED -> fail(offer, context.getString(R.string.update_install_cancelled))

            else -> {
                val message = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE) ?: "status $status"
                fail(offer, context.getString(R.string.update_install_failed, message))
            }
        }
    }

    private fun isForeground(): Boolean {
        val info = ActivityManager.RunningAppProcessInfo()
        ActivityManager.getMyMemoryState(info)
        return info.importance <= ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND
    }

    // The main process may not be bound to the service (update started from a notification), so ask the system.
    @Suppress("DEPRECATION")
    private fun isServiceRunning(): Boolean {
        val services = setOf(VpnService::class.java.name, ProxyService::class.java.name)
        return runCatching {
            app.getSystemService(ActivityManager::class.java).getRunningServices(Int.MAX_VALUE)
                .any { it.service.className in services && it.started }
        }.getOrDefault(false) || DataStore.serviceState.canStop
    }
}
