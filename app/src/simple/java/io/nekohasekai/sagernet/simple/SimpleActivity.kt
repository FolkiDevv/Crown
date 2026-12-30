package io.nekohasekai.sagernet.simple

import android.Manifest
import android.app.Activity
import android.app.ActivityManager
import android.app.StatusBarManager
import android.content.ActivityNotFoundException
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.drawable.Icon
import android.net.Uri
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import android.os.Parcel
import android.os.PowerManager
import android.provider.Settings as AndroidSettings
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.annotation.RequiresApi
import androidx.annotation.StringRes
import androidx.appcompat.app.AppCompatActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.List
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon as M3Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.adaptive.ExperimentalMaterial3AdaptiveApi
import androidx.compose.material3.adaptive.currentWindowAdaptiveInfo
import androidx.compose.material3.adaptive.layout.AnimatedPane
import androidx.compose.material3.adaptive.layout.ListDetailPaneScaffold
import androidx.compose.material3.adaptive.layout.PaneScaffoldDirective
import androidx.compose.material3.adaptive.layout.calculatePaneScaffoldDirective
import androidx.compose.material3.adaptive.navigation.rememberListDetailPaneScaffoldNavigator
import androidx.compose.material3.adaptive.navigationsuite.ExperimentalMaterial3AdaptiveNavigationSuiteApi
import androidx.compose.material3.adaptive.navigationsuite.NavigationSuiteScaffold
import androidx.compose.material3.adaptive.navigationsuite.NavigationSuiteType
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.dp
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.core.content.ContextCompat
import androidx.core.os.BundleCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.window.core.layout.WindowHeightSizeClass
import androidx.window.core.layout.WindowWidthSizeClass
import io.nekohasekai.sagernet.BuildConfig
import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.SagerNet
import io.nekohasekai.sagernet.bg.TileService
import io.nekohasekai.sagernet.bg.VpnAuthClient
import io.nekohasekai.sagernet.database.DataStore
import io.nekohasekai.sagernet.database.GroupRepo
import io.nekohasekai.sagernet.database.ProfileManager
import io.nekohasekai.sagernet.ktx.Logs
import io.nekohasekai.sagernet.simple.add.AddActions
import io.nekohasekai.sagernet.simple.data.DataGate
import io.nekohasekai.sagernet.simple.add.AddBusyDialog
import io.nekohasekai.sagernet.simple.add.AddDialog
import io.nekohasekai.sagernet.simple.add.AddEvent
import io.nekohasekai.sagernet.simple.add.AddResultDialog
import io.nekohasekai.sagernet.simple.add.AddSheet
import io.nekohasekai.sagernet.simple.add.AddUiState
import io.nekohasekai.sagernet.simple.add.AddViewModel
import io.nekohasekai.sagernet.simple.add.ClipboardOfferDialog
import io.nekohasekai.sagernet.simple.add.CrownLinks
import io.nekohasekai.sagernet.simple.add.LinkConfirmDialog
import io.nekohasekai.sagernet.simple.add.LinkDialog
import io.nekohasekai.sagernet.simple.add.Notice
import io.nekohasekai.sagernet.simple.add.SimpleImport
import io.nekohasekai.sagernet.simple.home.ConnectionPhase
import io.nekohasekai.sagernet.simple.home.HomeActions
import io.nekohasekai.sagernet.simple.home.HomeScreen
import io.nekohasekai.sagernet.simple.home.HomeProblem
import io.nekohasekai.sagernet.simple.home.HomeViewModel
import io.nekohasekai.sagernet.simple.settings.RoutingScreen
import io.nekohasekai.sagernet.simple.modes.ModesViewModel
import io.nekohasekai.sagernet.simple.modes.TrafficModes
import io.nekohasekai.sagernet.simple.repair.RepairAction
import io.nekohasekai.sagernet.simple.repair.RepairActions
import io.nekohasekai.sagernet.simple.repair.RepairEnvironment
import io.nekohasekai.sagernet.simple.repair.RepairReportExport
import io.nekohasekai.sagernet.simple.repair.RepairScreen
import io.nekohasekai.sagernet.simple.repair.RepairViewModel
import io.nekohasekai.sagernet.simple.servers.ManageActions
import io.nekohasekai.sagernet.simple.servers.ServersActions
import io.nekohasekai.sagernet.simple.servers.ServersEvent
import io.nekohasekai.sagernet.simple.servers.ServersScreen
import io.nekohasekai.sagernet.simple.servers.ServersViewModel
import io.nekohasekai.sagernet.simple.settings.LocalProxyActions
import io.nekohasekai.sagernet.simple.settings.LocalProxyScreen
import io.nekohasekai.sagernet.simple.settings.SettingsActions
import io.nekohasekai.sagernet.simple.settings.ClassicScreen
import io.nekohasekai.sagernet.simple.settings.ClassicVisit
import io.nekohasekai.sagernet.simple.settings.SettingsScreen
import io.nekohasekai.sagernet.simple.settings.SettingsViewModel
import io.nekohasekai.sagernet.simple.settings.RemoteHistoryRequest
import io.nekohasekai.sagernet.simple.settings.RemoteHistoryScreen
import io.nekohasekai.sagernet.simple.settings.TelemetryStatusScreen
import io.nekohasekai.sagernet.simple.telemetry.RemoteChangeNotification
import io.nekohasekai.sagernet.simple.telemetry.RemoteChangeSignal
import io.nekohasekai.sagernet.simple.settings.rememberTelemetryStatus
import io.nekohasekai.sagernet.simple.setup.LocalTourTargets
import io.nekohasekai.sagernet.simple.setup.PermissionsScreen
import io.nekohasekai.sagernet.simple.setup.SetupActions
import io.nekohasekai.sagernet.simple.setup.SetupCards
import io.nekohasekai.sagernet.simple.setup.SetupPermission
import io.nekohasekai.sagernet.simple.setup.SetupScreen
import io.nekohasekai.sagernet.simple.setup.SetupStep
import io.nekohasekai.sagernet.simple.setup.SetupStore
import io.nekohasekai.sagernet.simple.setup.SetupViewModel
import io.nekohasekai.sagernet.simple.setup.Tour
import io.nekohasekai.sagernet.simple.setup.TourStep
import io.nekohasekai.sagernet.simple.setup.permissionsSummary
import io.nekohasekai.sagernet.simple.setup.tourTarget
import io.nekohasekai.sagernet.simple.subs.AnnouncementSheet
import io.nekohasekai.sagernet.simple.subs.NoticeActions
import io.nekohasekai.sagernet.simple.subs.NoticeCard
import io.nekohasekai.sagernet.simple.subs.NoticesViewModel
import io.nekohasekai.sagernet.simple.subs.SubscriptionAlerts
import io.nekohasekai.sagernet.simple.subs.SubscriptionState
import io.nekohasekai.sagernet.simple.subs.openLink
import io.nekohasekai.sagernet.ui.GroupSettingsActivity
import io.nekohasekai.sagernet.ui.MainActivity
import io.nekohasekai.sagernet.ui.ScannerActivity
import io.nekohasekai.sagernet.ui.VpnAuthActivity
import io.nekohasekai.sagernet.ui.VpnRequestActivity
import io.nekohasekai.sagernet.ui.profile.ProfileSettingsActivity
import io.nekohasekai.sagernet.ui.profile.profileSettingsIntent
import io.nekohasekai.sagernet.simple.update.UpdateCard
import io.nekohasekai.sagernet.simple.update.UpdatePrompt
import io.nekohasekai.sagernet.update.UpdateActivity
import io.nekohasekai.sagernet.update.UpdateManager
import io.nekohasekai.sagernet.update.UpdateNotifications
import io.nekohasekai.sagernet.utils.AlwaysOnVpn
import io.nekohasekai.sagernet.utils.BatteryOptimizations
import io.nekohasekai.sagernet.utils.OemBackground
import io.nekohasekai.sagernet.utils.Theme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * The simple interface (openspec simple-ui-redesign). Opened by [SimpleUi.redirect] from MainActivity, which stays
 * the entry point of the launcher, notification, tile and shortcuts. Batch 1: the adaptive three-section frame
 * (bottom bar on narrow windows, navigation rail on medium/wide ones) and the switch to the classic interface.
 * Batch 2: the home section (connect button with its status, server and mode cards, problem banner).
 * Batch 4: adding servers (clipboard, QR, link, file; links, files and shares opened from other apps) and the
 * clipboard offer when the interface opens while there is no server yet (#152).
 * Batch 10: the whole settings section with the advanced mode (classic screens through [ClassicVisit]); the switch to
 * the classic interface sits in the advanced mode behind a warning and is not remembered.
 * Batch 7: «Починка» (RepairScreen) over the sections, from the settings' top button and the home banner.
 * Batch 11: home and «Серверы» side by side (ListDetailPaneScaffold) on a wide window that is not low, and the D-pad
 * (Android TV): a focus ring on every control and the focus on the main control of a screen as it opens (Focus.kt).
 */
class SimpleActivity : AppCompatActivity() {

    private val home: HomeViewModel by viewModels()
    private val modes: ModesViewModel by viewModels()
    private val add: AddViewModel by viewModels()
    private val servers: ServersViewModel by viewModels()
    private val settings: SettingsViewModel by viewModels()
    private val repair: RepairViewModel by viewModels()
    private val notices: NoticesViewModel by viewModels()
    private val setup: SetupViewModel by viewModels()

    /**
     * A classic editor of a server or a subscription; it reports a change the running connection must take (it reloads
     * the connection itself only in classic). Here, not in a section: the result must outlive a switch of the layout.
     */
    private val editor = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (result.data?.getBooleanExtra(ProfileSettingsActivity.EXTRA_RESTART_NEEDED, false) == true) servers.settingsChanged()
    }

    /** The VPN consent, then the start of the service; true in the result when the consent was refused. */
    private val connect = registerForActivityResult(VpnRequestActivity.StartService()) { refused ->
        if (refused) home.message(R.string.simple_vpn_permission_denied)
    }

    /** The system's VPN consent dialog «Починка» asks for; the answer goes back to it (a rotation keeps it). */
    private val repairConsent = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        repair.consentAnswered(result.resultCode == RESULT_OK)
    }

    /** The VPN consent asked for by the wizard or the settings. */
    private val vpnConsent = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        setup.returned(home.serviceOff)
    }

    /** The VPN consent that takes the VPN over from another app for the wizard's check. */
    private val vpnTakeover = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (result.resultCode == RESULT_OK) setup.vpnTaken()
    }

    /** A screen of Android where a permission is given; the connection that waited for it goes on. */
    private val permissionScreen = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { permissionAnswered() }

    private val notificationPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { setup.returned(home.serviceOff) }

    /** The connect button asked for a missing permission first ([requestStart]); a recreation keeps it. */
    private var connectAfter = false

    /** What another app sent to add (a file, several texts) waits here for the wizard's server step. */
    private var heldImport: Intent? = null

    /** The question whether to send the log of a crash of this process (CrashReport); the marker keeps it. */
    private val crashPrompt = mutableStateOf<CrashReport.Prompt?>(null)

    /** A screen this activity opened itself is in front (system settings, a classic screen, the scanner...). */
    private var ownLaunch = false

    /** The user left the app (not for a screen it opened, not a rotation): the next start is an entry. */
    private var leftApp = false

    /** «Открыть файл»: any file; a backup goes to the stock restore, the rest to the import. */
    private val pickFile = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri?.let { add.openFile(it) }
    }

    /** The QR scanner returns the texts of its codes here; scanned by the user, they are added without a question. */
    private val scan = registerForActivityResult(ScannerActivity.Scan()) { texts ->
        setup.cameraRefused(
            texts == null && packageManager.hasSystemFeature(PackageManager.FEATURE_CAMERA_ANY) &&
                ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED
        )
        texts?.let(add::importTexts)
    }

    /**
     * The clipboard is looked at once each time the interface comes to the front, when its window has the focus, and
     * only while there is no server yet (#152): afterwards it is read only on the user's action.
     */
    private var clipboardCheck = false

    // As ThemedActivity: the night mode AppCompat holds is resolved again (the system's may have changed) before it
    // derives this activity's configuration, which SimpleTheme reads for "follow the system".
    override fun attachBaseContext(newBase: Context) {
        Theme.applyNightTheme()
        super.attachBaseContext(newBase)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        // Subscription defaults of the simple UI (HWID, the provider's interval), once per install.
        lifecycleScope.launch(Dispatchers.IO) { SimpleDefaults.apply(applicationContext) }
        // The notification channels of the subscription messages exist from the start, so Android lists them to set up.
        SubscriptionAlerts.ensureChannels(applicationContext)
        if (savedInstanceState == null) requestedSection.value = sectionOf(intent)
        if (savedInstanceState == null) {
            openRemoteHistory(intent)
            openAnnouncement(intent)
            openProvider(intent)
        }
        // The data was damaged and rebuilt (stop-wiping-database-on-open-error): said once, with the restore, also
        // when a restore after process death recreates this screen.
        DataGate.showRebuiltNotice(this)
        setContent {
            SimpleTheme {
                SimpleApp(
                    home = home,
                    modes = modes,
                    add = add,
                    servers = servers,
                    settings = settings,
                    repair = repair,
                    notices = notices,
                    setup = setup,
                    permissions = PermissionLaunchers(
                        ask = ::askPermission,
                        autostartAnswered = { setup.autostartAnswered(home.serviceOff) },
                        takeVpn = ::takeVpnOver,
                        addTile = if (Build.VERSION.SDK_INT >= 33) ::addTile else null,
                    ),
                    questionOpen = crashPrompt.value != null,
                    openRepairTarget = ::openRepairTarget,
                    launchers = AddLaunchers(::pasteClipboard, ::openScanner, ::chooseFile),
                    requestStart = ::requestStart,
                    onOpenClassic = { SimpleUi.switchTo(this, simple = false) },
                    openClassicScreen = ::openClassicScreen,
                    openEditor = { editor.launch(it) },
                    requestedSection = requestedSection.value,
                    onSectionShown = { requestedSection.value = null },
                )
                val crash = crashPrompt.value
                if (crash != null) {
                    CrashPromptDialog(crash, onSend = { answerCrash(true) }, onDismiss = { answerCrash(false) })
                } else {
                    // A new version (on entry, after a check, from the notification), after the question above and the
                    // wizard: it may not be allowed to install anything yet.
                    val setupState by setup.state.collectAsStateWithLifecycle()
                    if (!setupState.open) UpdatePrompt()
                }
            }
        }
        // «Починка» asks for the VPN consent before starting the VPN for its checks through it.
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                repair.consentRequests.collect { askRepairConsent() }
            }
        }
        // The wizard's server step opens with what another app sent before it, or with the clipboard.
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                setup.state.map { it.step }.distinctUntilChanged().collect { step ->
                    if (step == SetupStep.SERVER) offerHeld()
                }
            }
        }
        // A VPN sign-in (OpenVPN, OpenConnect) the connection waits for opens over the interface, as in classic
        // (MainActivity.promptVpnSignIn): the service posts its notification silently while this screen is in front.
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                VpnAuthClient.state.collect {
                    val challenge = VpnAuthClient.unprompted() ?: return@collect
                    VpnAuthClient.markPrompted(challenge)
                    startActivity(VpnAuthActivity.intent(this@SimpleActivity, challenge.tag))
                }
            }
        }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                add.events.collect { event ->
                    when (event) {
                        AddEvent.Added -> {
                            // The new subscription group was created in :bg: the «Авто» selectors take it in here.
                            modes.syncGroups()
                            home.refreshServer()
                            modes.refresh()
                            // The new servers get their delay (and country by exit IP) without waiting for the next round,
                            // whichever section is shown: the user asked for them.
                            // The wizard's own check tests them itself.
                            if (!setup.state.value.adds) servers.testAdded()
                            // The import may have switched automatic subscription updates on (never set before).
                            settings.refresh()
                            // Its provider may have sent an announcement or a warning with the first download.
                            notices.reload()
                        }

                        is AddEvent.OpenClassic -> openClassicImport(event.text)
                        is AddEvent.OpenBackup -> openBackup(event.uri)
                    }
                }
            }
        }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                servers.events.collect { event ->
                    when (event) {
                        ServersEvent.Chosen -> home.refreshServer()
                        // An update in :bg may have renamed or replaced the servers of the chosen country.
                        ServersEvent.Updated -> {
                            modes.syncGroups()
                            home.refreshServer()
                            notices.reload()
                        }
                    }
                }
            }
        }
        if (savedInstanceState == null) {
            // The end of a visit to a classic screen (EXTRA_SECTION) creates a new instance: not an entry.
            if (sectionOf(intent) == null && !showUpdate(intent)) checkUpdateOnEntry()
            handleImportIntent(intent)
        } else {
            connectAfter = savedInstanceState.getBoolean(STATE_CONNECT_AFTER)
            if (savedInstanceState.getBoolean(STATE_IMPORT_HELD)) {
                heldImport = BundleCompat.getParcelable(savedInstanceState, STATE_HELD_IMPORT, Intent::class.java) ?: intent
                setup.holdsFile(true)
            }
            leftApp = savedInstanceState.getBoolean(STATE_LEFT_APP)
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(STATE_CONNECT_AFTER, connectAfter)
        outState.putBoolean(STATE_IMPORT_HELD, heldImport != null)
        // Another app chose its size, and a state too large ends the app: then only the intent Android keeps is left.
        heldImport?.takeIf { sizeOf(it) <= SetupStore.MAX_LINK }?.let { outState.putParcelable(STATE_HELD_IMPORT, it) }
        // Called before onStop below Android 9: count the leaving already, so a process killed meanwhile keeps it.
        outState.putBoolean(STATE_LEFT_APP, leftApp || leaving())
    }

    private fun sizeOf(intent: Intent): Int {
        val parcel = Parcel.obtain()
        return try {
            intent.writeToParcel(parcel, 0)
            parcel.dataSize()
        } finally {
            parcel.recycle()
        }
    }

    private fun answerCrash(send: Boolean) {
        crashPrompt.value = null
        CrashReport.answered(this, send)
    }

    /** Every launch goes through here (startActivity too, and the activity result launchers). */
    @Deprecated("Deprecated in Java")
    override fun startActivityForResult(intent: Intent, requestCode: Int, options: Bundle?) {
        val before = ownLaunch
        ownLaunch = true
        try {
            super.startActivityForResult(intent, requestCode, options)
        } catch (e: RuntimeException) {
            // Nothing opened (no such screen): the next leave is a real one.
            ownLaunch = before
            throw e
        }
    }

    /** A link, file, share or QR scan for the running interface (singleTask), handed over by MainActivity. */
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        sectionOf(intent)?.let { requestedSection.value = it }
        openRemoteHistory(intent)
        openAnnouncement(intent)
        openProvider(intent)
        showUpdate(intent)
        handleImportIntent(intent)
    }

    /**
     * The update notification was tapped: the check runs in its dialog, and the release found opens in the sheet.
     * Any app can send the extra to the launcher activity; it only starts a check.
     */
    private fun showUpdate(intent: Intent?): Boolean {
        if (intent?.getBooleanExtra(UpdateNotifications.EXTRA_SHOW_UPDATE, false) != true) return false
        intent.removeExtra(UpdateNotifications.EXTRA_SHOW_UPDATE)
        // Not over the wizard, as in [checkUpdateOnEntry]: the first entry after it checks.
        if (!BuildConfig.IN_APP_UPDATER || setup.state.value.open) return false
        requestedSection.value = SimpleSection.HOME
        UpdateActivity.start(this, handoff = true)
        return true
    }

    /** A section to show, asked by [EXTRA_SECTION] (the end of a visit to a classic screen: settings). */
    private val requestedSection = mutableStateOf<SimpleSection?>(null)

    private fun sectionOf(intent: Intent?): SimpleSection? =
        intent?.getStringExtra(EXTRA_SECTION)?.let { name -> SimpleSection.entries.firstOrNull { it.name == name } }

    /** The remote change notification (add-proactive-telemetry C7): «Изменения администратора» over the settings. */
    private fun openRemoteHistory(intent: Intent?) {
        if (intent?.getBooleanExtra(RemoteChangeNotification.EXTRA_HISTORY, false) != true) return
        // The task reopened from Recents brings the old notification intent back: not a new tap.
        if (intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0) return
        intent.removeExtra(RemoteChangeNotification.EXTRA_HISTORY)
        requestedSection.value = SimpleSection.SETTINGS
        RemoteHistoryRequest.pending.value = true
    }

    /** A remote change applied in :bg while this screen is started: the sections read the stored values again. */
    private val remoteChanges = RemoteChangeSignal.Watch {
        modes.refresh()
        settings.refresh()
        home.refreshServer()
    }

    /** A provider message notification's «Подробнее»: the announcement opens over the home screen, once. */
    private fun openAnnouncement(intent: Intent?) {
        val gid = intent?.getLongExtra(SubscriptionAlerts.EXTRA_ANNOUNCE, 0L) ?: 0L
        if (gid <= 0L) return
        intent?.removeExtra(SubscriptionAlerts.EXTRA_ANNOUNCE)
        requestedSection.value = SimpleSection.HOME
        notices.openAnnouncement(gid)
    }

    /**
     * A subscription notification's «Продлить» / «Личный кабинет»: the provider's page opens, and the subscription is
     * checked again when the user comes back, as from the home card.
     */
    private fun openProvider(intent: Intent?) {
        val gid = intent?.getLongExtra(SubscriptionAlerts.EXTRA_PROVIDER_GROUP, 0L) ?: 0L
        val url = intent?.getStringExtra(SubscriptionAlerts.EXTRA_PROVIDER_URL).orEmpty()
        intent?.removeExtra(SubscriptionAlerts.EXTRA_PROVIDER_GROUP)
        intent?.removeExtra(SubscriptionAlerts.EXTRA_PROVIDER_URL)
        if (gid <= 0L || url.isEmpty()) return
        requestedSection.value = SimpleSection.HOME
        // The extras can come from any app (MainActivity passes them on): only a page this subscription itself names,
        // as its buttons may open it, is opened.
        lifecycleScope.launch {
            val allowed = withContext(Dispatchers.IO) {
                runCatching {
                    GroupRepo.get(gid)?.takeIf { it.isSubscription }?.let { group ->
                        SubscriptionState.factsOf(group, 0, emptyList()).let { url == it.webUrl || url == it.supportUrl }
                    } == true
                }.getOrDefault(false)
            }
            if (allowed && openLink(this@SimpleActivity, url)) notices.leavingFor(gid)
        }
    }

    override fun onStart() {
        super.onStart()
        // Each start, also after a recreation: a crash while this activity lived is asked about too (notifications off),
        // and a question a notification took meanwhile goes away. It ends only with an answer.
        crashPrompt.value = CrashReport.onInterfaceOpen(this)
        home.setForeground(true)
        modes.refresh()
        // Groups added meanwhile in :bg (a subscription added in the classic interface) join the «Авто» selectors.
        modes.syncGroups()
        servers.reload()
        // A subscription the user left to renew is checked again; the messages may have changed meanwhile.
        notices.resumed()
        // Auto connect, updates and the theme may have been changed in the classic interface meanwhile.
        settings.refresh()
        remoteChanges.start(this)
        clipboardCheck = true
        // Each time the user comes back to the app: a permission may have been taken away in Android's settings.
        setup.refresh(home.serviceOff)
        if (leftApp) {
            leftApp = false
            checkUpdateOnEntry()
        }
        // A subscription whose import was interrupted (process killed during its first download) updates itself again.
        lifecycleScope.launch {
            val healed = withContext(Dispatchers.IO) {
                runCatching { SimpleImport.healInterrupted() }
                    .onFailure { Logs.w("simple add: interrupted imports", it) }.getOrDefault(false)
            }
            // The heal may have turned the global automatic updates on (an interrupted first import).
            if (healed) settings.refresh()
        }
    }

    override fun onPause() {
        // The provider's page now covers the app. Armed here, before the state is saved: on Android 8.1 and older that
        // happens before onStop, and a process ended while the page is open must still check the subscription.
        notices.stopped()
        super.onPause()
    }

    override fun onStop() {
        remoteChanges.stop(this)
        home.setForeground(false)
        if (leaving()) leftApp = true
        // A page opened as the activity starts can hide it before its first onResume, with no onPause to arm it.
        notices.stopped()
        super.onStop()
    }

    /** Stopping now leaves the app: not a rotation, a screen opened here or the screen turning off (app in front). */
    private fun leaving() = !isChangingConfigurations && !ownLaunch &&
        getSystemService(PowerManager::class.java)?.isInteractive != false

    override fun onResume() {
        super.onResume()
        ownLaunch = false
        setup.refresh(home.serviceOff)
        // Same as MainActivity.onResume: MainActivity finishes before its onResume when it redirects here
        if (DataStore.hideFromRecentApps) excludeFromRecents()
    }

    /** Android lets only the focused app read the clipboard (10+). */
    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) lookAtClipboard()
    }

    private fun lookAtClipboard() {
        if (!clipboardCheck) return
        // The wizard offers it on its server step, after what another app sent.
        val now = setup.state.value
        if (!now.finished && (now.step != SetupStep.SERVER || now.linkHost != null)) return
        clipboardCheck = false
        lifecycleScope.launch {
            val none = withContext(Dispatchers.IO) {
                runCatching { !TrafficModes.hasServers() }.onFailure { Logs.w(it) }.getOrDefault(false)
            }
            if (!none) return@launch
            // The focus left during the query: the next focus checks again.
            if (hasWindowFocus()) add.checkClipboard(clipboardText(onlyNew = true)) else clipboardCheck = true
        }
    }

    // ------------------------------------------------------------------------------------------------ adding

    /**
     * VIEW links and files, SEND texts and streams, as MainActivity took them before batch 4 — now without the classic
     * choice dialogs. They come from a browser or another app: a subscription or servers are added only after the user
     * confirms them. The QR scanner's texts come here only from the app itself ([SimpleUi.isOwn]): the scanner of the
     * launcher shortcut. Reopened from Recents (this activity may have become the task's root), nothing is imported again.
     */
    private fun handleImportIntent(intent: Intent?) {
        intent ?: return
        if (intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0) return
        if (setup.state.value.holdsImports && holdImport(intent)) return
        intent.getStringExtra(SimpleUi.EXTRA_UNREADABLE_FILE)?.let {
            if (SimpleUi.isOwn(intent)) add.fileUnreadable(it)
            return
        }
        intent.getStringArrayListExtra(MainActivity.EXTRA_IMPORT_TEXTS)?.let {
            if (SimpleUi.isOwn(intent)) add.importTexts(it)
            return
        }
        when (intent.action) {
            Intent.ACTION_VIEW -> {
                val uri = intent.data ?: return
                val scheme = uri.scheme?.lowercase()
                // A file opened from a file manager is sent by another app too: what it would add is confirmed alike.
                if (scheme == "content" || scheme == "file") {
                    add.openFile(uri, external = true)
                } else {
                    CrownLinks.viewLink(uri.toString())?.let { add.importText(it, external = true) }
                }
            }

            Intent.ACTION_SEND -> {
                @Suppress("DEPRECATION")
                val stream = intent.getParcelableExtra<Uri>(Intent.EXTRA_STREAM)
                if (stream != null) {
                    add.openFile(stream, external = true)
                } else {
                    intent.getStringExtra(Intent.EXTRA_TEXT)?.let { add.importText(it, external = true) }
                }
            }

            Intent.ACTION_SEND_MULTIPLE -> {
                @Suppress("DEPRECATION")
                val streams = intent.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM)
                    .orEmpty().filterIsInstance<Uri>()
                if (streams.size == 1) add.openFile(streams[0], external = true) else openClassicImport(intent, streams)
            }
        }
    }

    /**
     * Before the wizard's server step nothing is added: a link is stored, so it also survives the end of the process,
     * and anything else stays in its intent: Android keeps the right to read its file as long as this activity.
     */
    private fun holdImport(intent: Intent): Boolean {
        val text = when (intent.action) {
            Intent.ACTION_VIEW -> intent.data?.takeIf { it.scheme?.lowercase() != "content" && it.scheme?.lowercase() != "file" }
                ?.let { CrownLinks.viewLink(it.toString()) }

            Intent.ACTION_SEND -> if (intent.hasExtra(Intent.EXTRA_STREAM)) null else intent.getStringExtra(Intent.EXTRA_TEXT)
            else -> null
        }
        if (text != null && text.length <= SetupStore.MAX_LINK) {
            heldImport = null
            setup.holdLink(text)
            return true
        }
        val brought = intent.action == Intent.ACTION_VIEW && intent.data != null || intent.action == Intent.ACTION_SEND ||
            intent.action == Intent.ACTION_SEND_MULTIPLE || intent.hasExtra(MainActivity.EXTRA_IMPORT_TEXTS) ||
            intent.hasExtra(SimpleUi.EXTRA_UNREADABLE_FILE)
        if (!brought) return false
        // The last thing sent is the one offered.
        setup.linkTaken()
        heldImport = intent
        setup.holdsFile(true)
        return true
    }

    /** The wizard's server step is open: what waited for it is asked about now, else the clipboard is looked at. */
    private fun offerHeld() {
        val link = setup.offerLink()
        val held = heldImport
        when {
            link != null -> add.importHeld(link, setup::linkTaken)
            held != null -> {
                heldImport = null
                setup.holdsFile(false)
                handleImportIntent(held)
            }

            hasWindowFocus() -> lookAtClipboard()
        }
    }

    /**
     * Several files shared at once: the simple import takes one file, so they go to the classic import, which reads
     * them all (zips too) and confirms what they would add first, as for a backup ([openBackup]).
     */
    private fun openClassicImport(source: Intent, streams: List<Uri>) {
        if (streams.isEmpty()) return
        try {
            startActivity(
                SimpleUi.markOwn(
                    Intent(this, MainActivity::class.java)
                        .setAction(Intent.ACTION_SEND_MULTIPLE)
                        .setType(source.type)
                        .putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList(streams))
                        .addFlags(source.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        .putExtra(SimpleUi.EXTRA_OPEN_CLASSIC, true)
                ).also { it.clipData = source.clipData }
            )
        } catch (e: ActivityNotFoundException) {
            Logs.w(e)
        } catch (e: SecurityException) {
            // Shared without the right to read them: nothing is imported, as for one such file.
            Logs.w(e)
            add.fileUnreadable(streams[0].lastPathSegment ?: streams[0].toString())
        }
    }

    /**
     * A backup: MainActivity takes it as a VIEW of the file, like one opened from a file manager, and BackupEntry.open
     * there brings up the stock restore (Tools › Backup). The classic flag on this very intent, sent by the app itself,
     * keeps the redirect from sending it back here.
     */
    private fun openBackup(uri: Uri) {
        try {
            startActivity(
                SimpleUi.markOwn(
                    Intent(this, MainActivity::class.java)
                        .setAction(Intent.ACTION_VIEW)
                        .setData(uri)
                        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        .putExtra(SimpleUi.EXTRA_OPEN_CLASSIC, true)
                )
            )
        } catch (e: ActivityNotFoundException) {
            Logs.w(e)
        }
    }

    private fun pasteClipboard() {
        add.importText(clipboardText(onlyNew = false), fromClipboard = true)
    }

    private fun openScanner() {
        try {
            scan.launch(Unit)
        } catch (e: ActivityNotFoundException) {
            Logs.w(e)
        }
    }

    private fun chooseFile() {
        try {
            pickFile.launch(arrayOf("*/*"))
        } catch (e: ActivityNotFoundException) {
            Logs.w(e)
            home.message(R.string.simple_add_no_file_picker)
        }
    }

    /** A routing profile link: the classic interface imports it, for this visit (the choice of interface stays). */
    private fun openClassicImport(text: String) {
        startActivity(
            SimpleUi.markOwn(
                Intent(this, MainActivity::class.java)
                    .putExtra(SimpleUi.EXTRA_OPEN_CLASSIC, true)
                    .putExtra(SimpleUi.EXTRA_ROUTE_LINK, text)
            )
        )
    }

    /**
     * The clipboard text; [onlyNew]: null when this clip was looked at already in this process (no second read, so
     * no second "pasted from your clipboard" notice of Android 12+). Only text clips are read.
     */
    private fun clipboardText(onlyNew: Boolean): String? = try {
        val clipboard = getSystemService(ClipboardManager::class.java)
        val description = clipboard?.primaryClipDescription
        when {
            clipboard == null || description == null || !clipboard.hasPrimaryClip() -> null
            !description.hasMimeType("text/*") -> null
            else -> {
                val stamp = if (Build.VERSION.SDK_INT >= 26) description.timestamp else 0L
                if (onlyNew && stamp != 0L && stamp == lastClipStamp) {
                    null
                } else {
                    lastClipStamp = stamp
                    clipboard.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(this)?.toString()
                }
            }
        }
    } catch (e: Exception) {
        Logs.w(e)
        null
    }

    // ------------------------------------------------------------------------------------------------ other

    /**
     * A classic screen for this visit (the choice of interface stays). This interface closes meanwhile, as for the
     * switch to the classic one: a window of it left below the classic start, which can be slow, would run into the
     * input timeout waiting to lose its focus. Leaving the visit opens it again on the settings section.
     */
    private fun openClassicScreen(screen: ClassicScreen) {
        try {
            startActivity(ClassicVisit.intent(this, screen))
        } catch (e: ActivityNotFoundException) {
            Logs.w(e)
            return
        }
        finish()
        // No transition, as SimpleUi.switchTo: with an animation the finishing window stays (and must still lose its
        // focus) until the classic window is drawn, which is what timed out; without, it is removed right away.
        @Suppress("DEPRECATION")
        overridePendingTransition(0, 0)
    }

    /**
     * A system settings screen «Починка» points to (connection-repair "Системные настройки только по действию
     * пользователя"); the general settings when the device has no such screen.
     */
    private fun openRepairTarget(target: RepairAction) {
        val intent = when (target) {
            RepairAction.DATE_SETTINGS -> Intent(AndroidSettings.ACTION_DATE_SETTINGS)
            RepairAction.NETWORK_SETTINGS -> Intent(AndroidSettings.ACTION_WIRELESS_SETTINGS)
            RepairAction.VPN_SETTINGS -> Intent(AndroidSettings.ACTION_VPN_SETTINGS)
            RepairAction.WIFI_SETTINGS -> Intent(AndroidSettings.ACTION_WIFI_SETTINGS)
            // Android TV has no battery screens (the request does nothing there): its app info has the permissions.
            RepairAction.BACKGROUND -> if (SagerNet.isTv) {
                Intent(AndroidSettings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null))
            } else if (BatteryOptimizations.isBackgroundRestricted(this)) {
                BatteryOptimizations.detailsIntent(this)
            } else {
                BatteryOptimizations.requestIntent(this)
            }

            RepairAction.SERVERS -> null
        } ?: Intent(AndroidSettings.ACTION_SETTINGS)
        try {
            startActivity(intent)
        } catch (e: ActivityNotFoundException) {
            Logs.w(e)
            try {
                startActivity(Intent(AndroidSettings.ACTION_SETTINGS))
            } catch (e: ActivityNotFoundException) {
                Logs.w(e)
            }
        }
    }

    /** Shows the system's VPN consent dialog for «Починка»; a device without it counts as a refusal. */
    private fun askRepairConsent() {
        // A request whose check has ended meanwhile opens no dialog.
        if (!repair.consentWaited) return
        val intent = try {
            VpnService.prepare(this)
        } catch (e: Exception) {
            Logs.w(e)
            repair.consentAnswered(false)
            return
        }
        if (intent == null) {
            repair.consentAnswered(true)
            return
        }
        try {
            repairConsent.launch(intent)
            repair.consentDialogShown()
        } catch (e: ActivityNotFoundException) {
            Logs.w(e)
            repair.consentAnswered(false)
        } catch (e: SecurityException) {
            Logs.w(e)
            repair.consentAnswered(false)
        }
    }

    /**
     * The start asked for by the user. A permission the connection does not last without comes first when it was taken
     * away; the VPN consent is asked for by the start itself.
     */
    private fun requestStart() {
        val missing = setup.state.value.missing.firstOrNull { it.toConnect && it != SetupPermission.VPN }
        if (missing != null) {
            connectAfter = true
            askPermission(missing)
            return
        }
        try {
            connect.launch(null)
        } catch (_: ActivityNotFoundException) {
            VpnRequestActivity.showConsentUnavailable(this)
        } catch (_: SecurityException) {
            VpnRequestActivity.showConsentUnavailable(this)
        }
    }

    private fun permissionAnswered() {
        setup.returned(home.serviceOff)
        if (!connectAfter) return
        connectAfter = false
        if (setup.state.value.missing.none { it.toConnect && it != SetupPermission.VPN }) {
            requestStart()
        } else {
            home.message(R.string.simple_setup_connect_refused)
        }
    }

    /** Asks Android for a permission: from the wizard, the settings, the card on home or the connect button. */
    private fun askPermission(permission: SetupPermission) {
        setup.asked()
        when (permission) {
            SetupPermission.VPN -> askVpnConsent()
            SetupPermission.BACKGROUND -> openPermissionScreen(permission, setup.permissions.backgroundIntent())
            SetupPermission.INSTALL -> openPermissionScreen(permission, setup.permissions.installIntent())
            SetupPermission.AUTOSTART -> {
                // Before the vendor's screen: some of them end the app's processes.
                setup.autostartOpened()
                openPermissionScreen(permission, OemBackground.autostartIntent(this))
            }

            SetupPermission.NOTIFICATIONS -> askNotifications()
        }
    }

    private fun openPermissionScreen(permission: SetupPermission, intent: Intent?) {
        try {
            if (intent != null) return permissionScreen.launch(intent)
        } catch (e: ActivityNotFoundException) {
            Logs.w(e)
        } catch (e: SecurityException) {
            Logs.w(e)
        }
        // There is nothing to turn on here: the user is not held back by it.
        if (permission == SetupPermission.AUTOSTART) setup.autostartAnswered(home.serviceOff)
        else setup.unavailable(permission, home.serviceOff)
        if (connectAfter) permissionAnswered()
    }

    private fun askVpnConsent() {
        val intent = try {
            VpnService.prepare(this)
        } catch (e: Exception) {
            Logs.w(e)
            return setup.returned(home.serviceOff)
        } ?: return setup.vpnPrepared(home.serviceOff)
        val missing = { VpnRequestActivity.showConsentUnavailable(this, start = false) { setup.returned(home.serviceOff) } }
        try {
            vpnConsent.launch(intent)
        } catch (_: ActivityNotFoundException) {
            missing()
        } catch (_: SecurityException) {
            missing()
        }
    }

    /** Android shows its request only until a refusal; after that the switch is in its settings. */
    private fun askNotifications() {
        if (Build.VERSION.SDK_INT < 33) return
        val prefs = getSharedPreferences(SimpleUi.PREFS, Context.MODE_PRIVATE)
        val refused = prefs.getBoolean(KEY_NOTIFICATIONS_ASKED, false) &&
            !shouldShowRequestPermissionRationale(Manifest.permission.POST_NOTIFICATIONS)
        prefs.edit().putBoolean(KEY_NOTIFICATIONS_ASKED, true).apply()
        if (refused) {
            openPermissionScreen(
                SetupPermission.NOTIFICATIONS,
                Intent(AndroidSettings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(AndroidSettings.EXTRA_APP_PACKAGE, packageName),
            )
            return
        }
        try {
            notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        } catch (e: ActivityNotFoundException) {
            Logs.w(e)
            setup.unavailable(SetupPermission.NOTIFICATIONS, home.serviceOff)
        }
    }

    /** «Включить Crown» on the wizard's check while another app's VPN is on: `prepare` takes it over, or its dialog does. */
    private fun takeVpnOver() {
        try {
            val intent = VpnService.prepare(this) ?: return setup.vpnTaken()
            vpnTakeover.launch(intent)
        } catch (e: Exception) {
            Logs.w(e)
        }
    }

    @RequiresApi(33)
    private fun addTile() {
        val statusBar = getSystemService(StatusBarManager::class.java) ?: return
        try {
            statusBar.requestAddTileService(
                ComponentName(this, TileService::class.java),
                getString(R.string.app_name),
                Icon.createWithResource(this, R.drawable.ic_throne_tile),
                mainExecutor,
            ) { result ->
                if (result == StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ADDED ||
                    result == StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ALREADY_ADDED
                ) setup.tileAdded()
            }
        } catch (e: RuntimeException) {
            Logs.w(e)
        }
    }

    /** Not over the wizard: the new version would ask for a permission that it is still to explain. */
    private fun checkUpdateOnEntry() {
        if (!setup.state.value.open) UpdateManager.checkOnEntry()
    }

    private fun excludeFromRecents() {
        try {
            getSystemService(ActivityManager::class.java)?.appTasks?.firstOrNull()?.setExcludeFromRecents(true)
        } catch (e: Exception) {
            Logs.w("Failed to set excludeFromRecents: ${e.message}")
        }
    }

    companion object {
        /** The section to open ([SimpleSection] name): the end of a visit to a classic screen asks for settings. */
        const val EXTRA_SECTION = "io.nekohasekai.sagernet.simple.SECTION"

        private const val KEY_NOTIFICATIONS_ASKED = "notifications_asked"
        private const val STATE_CONNECT_AFTER = "connect_after"
        private const val STATE_IMPORT_HELD = "import_held"
        private const val STATE_HELD_IMPORT = "held_import"
        private const val STATE_LEFT_APP = "left_app"

        /** The clip last read in this process (ClipDescription.getTimestamp), see [clipboardText]. */
        @Volatile
        private var lastClipStamp = 0L
    }
}

/** What only the activity can do for the add flow: read the clipboard, open the scanner, pick a file. */
class AddLaunchers(val paste: () -> Unit, val scan: () -> Unit, val file: () -> Unit)

/** What only the activity can ask of Android for the wizard, the settings and the card on home. */
class PermissionLaunchers(
    val ask: (SetupPermission) -> Unit,
    val autostartAnswered: () -> Unit,
    val takeVpn: () -> Unit,
    /** null below Android 13. */
    val addTile: (() -> Unit)?,
)

enum class SimpleSection(@StringRes val label: Int, val icon: ImageVector) {
    HOME(R.string.simple_nav_home, Icons.Filled.Home),
    SERVERS(R.string.simple_nav_servers, Icons.AutoMirrored.Filled.List),
    SETTINGS(R.string.simple_nav_settings, Icons.Filled.Settings),
}

@OptIn(ExperimentalMaterial3AdaptiveNavigationSuiteApi::class, ExperimentalMaterial3AdaptiveApi::class)
@Composable
fun SimpleApp(
    home: HomeViewModel,
    modes: ModesViewModel,
    add: AddViewModel,
    servers: ServersViewModel,
    settings: SettingsViewModel,
    repair: RepairViewModel,
    notices: NoticesViewModel,
    setup: SetupViewModel,
    permissions: PermissionLaunchers,
    /** A question of the activity is over the interface: the hints wait. */
    questionOpen: Boolean,
    /** A system settings screen «Починка» leads to (only the user changes Android's settings). */
    openRepairTarget: (RepairAction) -> Unit,
    launchers: AddLaunchers,
    requestStart: () -> Unit,
    onOpenClassic: () -> Unit,
    openClassicScreen: (ClassicScreen) -> Unit,
    /** A classic editor of a server or a subscription ([SimpleActivity.editor]). */
    openEditor: (Intent) -> Unit,
    /** A section asked for from outside (the end of a classic visit); [onSectionShown] once it is shown. */
    requestedSection: SimpleSection? = null,
    onSectionShown: () -> Unit = {},
) {
    var section by rememberSaveable { mutableStateOf(requestedSection ?: SimpleSection.HOME) }
    var routing by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(requestedSection) {
        if (requestedSection != null) {
            routing = false
            section = requestedSection
            onSectionShown()
        }
    }
    var addSheet by rememberSaveable { mutableStateOf(false) }
    var linkDialog by rememberSaveable { mutableStateOf(false) }
    val addActions = remember(launchers) {
        AddActions(
            paste = {
                addSheet = false
                launchers.paste()
            },
            scan = {
                addSheet = false
                launchers.scan()
            },
            link = {
                addSheet = false
                linkDialog = true
            },
            file = {
                addSheet = false
                launchers.file()
            },
        )
    }
    // One snackbar for every section: the add flow reports from wherever it was started.
    val snackbar = remember { SnackbarHostState() }
    val context = LocalContext.current
    LaunchedEffect(modes) {
        modes.messages.collect { snackbar.showSnackbar(context.getString(it)) }
    }
    // The subscription messages (simple-ui "Сообщения подписки"): a page of the provider is checked again on return.
    val noticeActions = remember(notices, context) {
        NoticeActions(
            recheck = notices::recheck,
            later = notices::later,
            hide = notices::hide,
            more = { notices.openAnnouncement(it.groupId) },
            openProvider = { gid, url -> if (openLink(context, url)) notices.leavingFor(gid) },
        )
    }
    LaunchedEffect(add) {
        add.notices.collect { notice ->
            // The wizard's check says so in its first line.
            if (notice.plural == R.plurals.simple_add_servers_added && setup.state.value.adds) return@collect
            snackbar.showSnackbar(notice.resolve(context))
        }
    }

    // «Починка» (batch 7): from the settings' top button and the home banner; a run starts as it opens. Batch 8: it
    // starts the VPN for its checks through it (with the consent the activity asks for) and stops it like the button.
    val repairEnvironment = remember(home, repair) {
        RepairEnvironment(
            vpnConnected = { home.vpnConnected },
            serviceOff = { home.serviceOff },
            testConnection = { timeoutMs -> home.testConnection(timeoutMs) },
            requestConsent = { repair.requestConsent() },
            startVpn = { SagerNet.startService() },
            stopVpn = { home.stop(io.nekohasekai.sagernet.simple.telemetry.SessionEndReason.APP.key) }, // the telemetry's session_end: not the user's Stop
            connects = { home.connects },
            awaitConnected = { after, timeoutMs -> home.awaitConnected(after, timeoutMs) },
        )
    }
    val openRepair = remember(repair, repairEnvironment) { { repair.open(repairEnvironment) } }
    val repairState by repair.state.collectAsStateWithLifecycle()
    // The report archive (batch 9): the share sheet opens only for the user's own press of «Экспортировать отчёт».
    // The archive stays pending until the sheet comes back with a result. It is opened while the activity is resumed,
    // and again at every resume while still pending. Android silently blocks an activity start from the background (the
    // user pressed Home just as the archive got ready): such a sheet is finished, cancelled, when the user returns, and
    // RepairViewModel.shareResult tells it from a dismissed one by the app leaving right after the start (ShareGuard).
    // A sheet that did open keeps this activity paused until it returns, and its result comes before the next resume.
    val shareSheet = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        repair.shareResult(ok = result.resultCode == Activity.RESULT_OK)
    }
    val lifecycleOwner = LocalLifecycleOwner.current
    val lifecycle = lifecycleOwner.lifecycle
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            // A rotation stops the activity too, with the sheet still up over it: not the user leaving.
            if (event == Lifecycle.Event.ON_STOP && (context as? Activity)?.isChangingConfigurations != true) {
                repair.appStopped()
            }
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }
    LaunchedEffect(repair, lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            repair.state.map { it.pendingShare }.distinctUntilChanged().collect { file ->
                if (file == null) return@collect
                try {
                    shareSheet.launch(
                        RepairReportExport.shareIntent(
                            context, file, context.getString(R.string.simple_repair_export_share), repair.chosenTarget(),
                        )
                    )
                    repair.shareLaunched()
                } catch (_: ActivityNotFoundException) {
                    repair.shareDone()
                    Toast.makeText(context, R.string.simple_repair_export_no_target, Toast.LENGTH_SHORT).show()
                }
            }
        }
    }
    LaunchedEffect(repair) {
        repair.exportFailures.collect {
            Toast.makeText(context, R.string.simple_repair_export_failed, Toast.LENGTH_SHORT).show()
        }
    }
    val setupState by setup.state.collectAsStateWithLifecycle()
    // On the server step something was added: the wizard goes on to the check, which tells the summary in its first line.
    var added by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(add) { add.added.collect { if (setup.state.value.adds) added = true } }
    val adding by add.state.collectAsStateWithLifecycle()
    LaunchedEffect(added, adding.busy, adding.confirm, adding.dialog) {
        if (!added || adding.busy != null || adding.confirm != null) return@LaunchedEffect
        val dialog = adding.dialog
        if (dialog != null && dialog !is AddDialog.Summary) return@LaunchedEffect
        added = false
        // Left meanwhile: the summary shows as usual.
        if (!setupState.adds) return@LaunchedEffect
        if (dialog != null) add.dismissDialog()
        setup.checkAdded((dialog as? AddDialog.Summary)?.summary)
    }

    if (repairState.open) {
        val homeState by home.state.collectAsStateWithLifecycle()
        RepairScreen(
            state = repairState,
            detail = (homeState.problem as? HomeProblem.ConnectionLost)?.detail,
            actions = RepairActions(
                stop = repair::stop,
                again = { repair.start(repairEnvironment) },
                close = repair::close,
                export = repair::export,
                sendSupport = repair::sendSupport,
                open = { target ->
                    if (target == RepairAction.SERVERS) {
                        repair.close()
                        // In the wizard there is no such section yet: another subscription is what it can offer.
                        if (setupState.open) setup.addAnother()
                        if (setupState.finished) section = SimpleSection.SERVERS
                    } else {
                        // The user goes to change what the checks look at: the run stops, the screen stays for «Проверить снова».
                        repair.stop()
                        openRepairTarget(target)
                    }
                },
            ),
        )
        return
    }

    val addState by add.state.collectAsStateWithLifecycle()
    val homeState by home.state.collectAsStateWithLifecycle()
    val settingsState by settings.state.collectAsStateWithLifecycle()
    // The dialogs of the add flow, over any section and over the wizard.
    val addDialogs = @Composable {
        if (addSheet) AddSheet(addActions) { addSheet = false }
        if (linkDialog) {
            LinkDialog(onDismiss = { linkDialog = false }) { text ->
                linkDialog = false
                add.importText(text)
            }
        }
        val busy = addState.busy
        val dialog = addState.dialog
        val offer = addState.offer
        val confirm = addState.confirm
        when {
            busy != null -> AddBusyDialog(busy)
            confirm != null -> LinkConfirmDialog(confirm, onAccept = add::confirmLink, onCancel = add::cancelLink)
            // The wizard's check has it in its first line.
            dialog is AddDialog.Summary && setupState.adds -> Unit
            dialog != null -> AddResultDialog(
                dialog,
                canConnect = homeState.phase == ConnectionPhase.OFF && homeState.hasServers == true && !setupState.open,
                onConnect = {
                    add.dismissDialog()
                    section = SimpleSection.HOME
                    home.toggle(requestStart)
                },
                onDismiss = add::dismissDialog,
            )

            offer != null -> ClipboardOfferDialog(offer, onAccept = add::acceptOffer, onDecline = add::declineOffer)
        }
    }

    if (setupState.open) {
        LaunchedEffect(home) { home.messages.collect { snackbar.showSnackbar(context.getString(it)) } }
        SetupScreen(
            setup = setup,
            state = setupState,
            actions = SetupActions(
                ask = permissions.ask,
                autostartAnswered = permissions.autostartAnswered,
                add = addActions,
                checkShown = { setup.checkShown(repairEnvironment) },
                checkAgain = { setup.startCheck(repairEnvironment) },
                takeVpn = permissions.takeVpn,
                openRepair = {
                    setup.repairOpened()
                    openRepair()
                },
                addAnother = {
                    val wizard = !setupState.finished
                    setup.addAnother()
                    if (!wizard) {
                        section = SimpleSection.SERVERS
                        addSheet = true
                    }
                },
                setAutoConnect = settings::setAutostart,
                addTile = permissions.addTile,
            ),
            snackbar = snackbar,
            hasServers = homeState.hasServers == true,
            autoConnect = settingsState.autostart,
        )
        addDialogs()
        return
    }

    // Rail whenever the window is not narrow, by width only: the library default keeps the bottom bar on any window
    // of compact height, i.e. on every phone in landscape (simple-ui spec: bar on narrow, side panel on medium/wide)
    val adaptiveInfo = currentWindowAdaptiveInfo()
    val layoutType = if (adaptiveInfo.windowPosture.isTabletop ||
        adaptiveInfo.windowSizeClass.windowWidthSizeClass == WindowWidthSizeClass.COMPACT
    ) NavigationSuiteType.NavigationBar else NavigationSuiteType.NavigationRail
    // Home and the server list side by side (simple-ui "Планшет или развёрнутый складной телефон") on a wide window
    // that is not low: a tablet, an unfolded foldable, a TV. A phone in landscape is as wide but low; it keeps one
    // section at a time with the button beside the cards, as the two panes would leave the button no room.
    val twoPane = adaptiveInfo.windowSizeClass.windowWidthSizeClass == WindowWidthSizeClass.EXPANDED &&
        adaptiveInfo.windowSizeClass.windowHeightSizeClass != WindowHeightSizeClass.COMPACT
    // The hints over the real screens, once after the wizard and a first server, and again from the settings.
    val tour = setupState.tour
    val tourTargets = LocalTourTargets.current
    tourTargets.step = tour
    val showTour = {
        routing = false
        section = SimpleSection.HOME
        setup.showTour(TourStep.POWER)
    }
    val tourWaits = tour == TourStep.WAITING && homeState.hasServers == true && !SagerNet.isTv && !questionOpen &&
        !addSheet && !linkDialog && addState == AddUiState()
    LaunchedEffect(tourWaits) {
        if (!tourWaits) return@LaunchedEffect
        // The section is drawn first, and a dialog that follows the last one goes before the hints.
        delay(TOUR_DELAY_MS)
        showTour()
    }
    LaunchedEffect(tour, section) {
        if (tour == TourStep.SETTINGS && section == SimpleSection.SETTINGS) setup.showTour(TourStep.REPAIR)
        // The process ended on the last hint: its button is in the settings.
        if (tour == TourStep.REPAIR) section = SimpleSection.SETTINGS
    }
    val settingsTarget = Modifier.tourTarget(TourStep.SETTINGS)
    NavigationSuiteScaffold(
        layoutType = layoutType,
        navigationSuiteItems = {
            SimpleSection.entries.forEach { item ->
                item(
                    selected = item == section,
                    onClick = { section = item },
                    icon = { M3Icon(item.icon, contentDescription = null) },
                    label = { Text(stringResource(item.label)) },
                    modifier = (if (item == SimpleSection.SETTINGS) settingsTarget else Modifier)
                        .focusRing(FocusShapes.NavItem, outset = (-3).dp),
                )
            }
        },
    ) {
        // The bottom bar keeps the content clear of the navigation bar; the rail does not, so in rail mode the
        // content stays clear of the gesture handle (bottom) and of 3-button navigation on the end side itself.
        val contentInsets = if (layoutType == NavigationSuiteType.NavigationRail) {
            Modifier.windowInsetsPadding(WindowInsets.navigationBars.only(WindowInsetsSides.Bottom + WindowInsetsSides.End))
        } else {
            Modifier
        }
        Box(contentInsets) {
            val homeSection = @Composable { focus: Boolean, showSnackbar: Boolean ->
                HomeSection(
                    home,
                    modes,
                    HomeActions(
                        requestStart = requestStart,
                        openServers = { section = SimpleSection.SERVERS },
                        add = addActions,
                        openMode = { routing = true },
                        openRepair = openRepair,
                    ),
                    snackbar,
                    focus = focus,
                    showSnackbar = showSnackbar,
                    notices = notices,
                    noticeActions = noticeActions,
                    setupCards = { cardModifier ->
                        SetupCards(setupState, homeState.hasServers == true, permissions.ask, setup::openRecheck, cardModifier)
                    },
                )
            }
            val serversSection = @Composable { focus: Boolean, showSnackbar: Boolean ->
                ServersSection(
                    servers, onAdd = { addSheet = true }, snackbar, focus = focus, showSnackbar = showSnackbar,
                    openProvider = noticeActions.openProvider, announce = notices::openAnnouncement, openEditor = openEditor,
                )
            }
            when {
                // The section chosen gets the focus of a remote; the other pane keeps its place.
                twoPane && section != SimpleSection.SETTINGS -> HomeAndServers(
                    directive = calculatePaneScaffoldDirective(adaptiveInfo),
                    home = { homeSection(section == SimpleSection.HOME, false) },
                    servers = { serversSection(section == SimpleSection.SERVERS, false) },
                    snackbar = snackbar,
                )

                section == SimpleSection.HOME -> homeSection(true, true)
                section == SimpleSection.SERVERS -> serversSection(true, true)
                else -> SettingsSection(
                    modes,
                    { routing = true },
                    settings,
                    onOpenClassic,
                    openClassicScreen,
                    openRepair = {
                        if (tour == TourStep.REPAIR) setup.showTour(TourStep.SEEN)
                        openRepair()
                    },
                    snackbar,
                    setup,
                    permissions,
                    showHints = showTour.takeIf { homeState.hasServers == true && !SagerNet.isTv },
                )
            }
        }
    }

    if (routing) RoutingScreen(modes, snackbar) { routing = false }

    addDialogs()

    if (tour.shown) {
        val end = {
            setup.showTour(TourStep.SEEN)
            section = SimpleSection.HOME
        }
        Tour(
            tour,
            vpnOn = homeState.phase == ConnectionPhase.PROTECTED,
            onNext = { if (tour == TourStep.POWER) setup.showTour(TourStep.SETTINGS) else end() },
            onSkip = end,
        )
    }

    // The whole announcement, from the home card, the subscription card or the notification.
    val noticesState by notices.state.collectAsStateWithLifecycle()
    noticesState.sheet?.let { announcement ->
        AnnouncementSheet(
            announcement,
            onProvider = noticeActions.openProvider,
            onDismiss = notices::closeAnnouncement,
        )
    }
}

/** The home screen settles before the first hint covers it. */
private const val TOUR_DELAY_MS = 700L

private fun Notice.resolve(context: Context): String =
    if (plural != 0) context.resources.getQuantityString(plural, count, count) else context.getString(text)

@Composable
private fun HomeSection(
    home: HomeViewModel,
    modes: ModesViewModel,
    actions: HomeActions,
    snackbar: SnackbarHostState,
    /** A remote starts on the connect button as the section opens. */
    focus: Boolean,
    /** The section shows the snackbar itself (not when it shares the window with the server list). */
    showSnackbar: Boolean,
    notices: NoticesViewModel,
    noticeActions: NoticeActions,
    /** A permission that is gone, the check that was put off. */
    setupCards: @Composable (Modifier) -> Unit,
) {
    val state by home.state.collectAsStateWithLifecycle()
    val noticesState by notices.state.collectAsStateWithLifecycle()
    val modesState by modes.state.collectAsStateWithLifecycle()
    // A version the user skipped in the notification, or a pre-release once they are off, gets no card.
    val known by UpdateManager.known.collectAsStateWithLifecycle()
    val knownUpdate = remember(known) { known?.takeUnless(UpdateManager::unwanted) }
    val context = LocalContext.current
    LaunchedEffect(home) {
        home.messages.collect { snackbar.showSnackbar(context.getString(it)) }
    }
    // A mode applied while the service starts or reloads: read what is in effect once the state settles.
    LaunchedEffect(state.phase) { modes.refresh() }
    // A server card showing another selector may come with another mode in effect: the two cards never disagree for long.
    LaunchedEffect(state.server?.name, state.server?.localizedName) { modes.refresh() }
    // «Авто» follows the network by switching its rules in the running core, without a reload to announce it.
    LaunchedEffect(state.regimeReports) { if (state.regimeReports > 0) modes.refresh() }
    // A mode applied (also from Settings while the VPN is off) may have switched the managed auto-selector.
    LaunchedEffect(modesState.applied) { if (modesState.applied > 0) home.refreshServer() }
    SectionScaffold(SimpleSection.HOME, snackbar.takeIf { showSnackbar }) { modifier ->
        Column(modifier) {
            HomeScreen(
                state = state,
                modeCard = modesState.card,
                modeCoverage = modesState.coverage,
                actions = actions,
                onToggle = { home.toggle(actions.requestStart) },
                onDismissProblem = home::dismissProblem,
                onLeaveWhitelists = { mode ->
                    home.leaveWhitelists(mode) { done ->
                        modes.refresh()
                        // A server for whitelists with no «Авто» selector to take over: the user picks another one.
                        if (!done) actions.openServers()
                    }
                },
                modifier = Modifier.weight(1f),
                focus = focus,
                hint = setupCards,
                notice = noticesState.home?.let { notice ->
                    { noticeModifier -> NoticeCard(notice, noticeActions, noticeModifier) }
                },
                update = knownUpdate?.let { offer -> { cardModifier -> UpdateCard(offer, cardModifier) } },
            )
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SectionScaffold(
    section: SimpleSection,
    snackbar: SnackbarHostState? = null,
    actions: @Composable RowScope.() -> Unit = {},
    content: @Composable (Modifier) -> Unit,
) {
    // The navigation suite already keeps clear of the bottom/side system bars; the top bar takes the status bar.
    Scaffold(
        topBar = { TopAppBar(title = { Text(stringResource(section.label)) }, actions = actions) },
        snackbarHost = { snackbar?.let { SnackbarHost(it) } },
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
    ) { padding ->
        content(Modifier.padding(padding))
    }
}

@Composable
private fun ServersSection(
    servers: ServersViewModel,
    onAdd: () -> Unit,
    snackbar: SnackbarHostState,
    focus: Boolean,
    showSnackbar: Boolean,
    openProvider: (Long, String) -> Unit,
    announce: (Long) -> Unit,
    openEditor: (Intent) -> Unit,
) {
    val state by servers.state.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    LaunchedEffect(servers) {
        servers.messages.collect { message ->
            val text = message.arg?.let { context.getString(message.text, it) } ?: context.getString(message.text)
            val action = message.action
            if (action == null) {
                snackbar.showSnackbar(text)
            } else {
                // Its own coroutine: the next message waits for this one, but the list keeps collecting.
                launch {
                    val result = snackbar.showSnackbar(
                        text, actionLabel = context.getString(message.actionLabel), duration = SnackbarDuration.Long,
                    )
                    if (result == SnackbarResult.ActionPerformed) action()
                }
            }
        }
    }
    // Shown (composed while the activity is started), the section reads the list again and runs its background checks;
    // hidden, its own check stops after a few seconds (simple-ui "Фоновая проверка серверов"). A rotation hides and
    // shows it again at once.
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    DisposableEffect(servers, lifecycle) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_START -> servers.shown(true)
                Lifecycle.Event.ON_STOP -> servers.shown(false)
                else -> Unit
            }
        }
        // Brought up to the current state at once: ON_START comes now if the activity is started.
        lifecycle.addObserver(observer)
        onDispose {
            lifecycle.removeObserver(observer)
            servers.shown(false)
        }
    }
    SectionScaffold(
        SimpleSection.SERVERS,
        snackbar.takeIf { showSnackbar },
        actions = {
            IconButton(onClick = onAdd, modifier = Modifier.focusRing(FocusShapes.Pill, outset = (-3).dp)) {
                M3Icon(Icons.Filled.Add, contentDescription = stringResource(R.string.simple_add_server))
            }
        },
    ) { modifier ->
        ServersScreen(
            state = state,
            actions = ServersActions(
                chooseAuto = servers::chooseAuto,
                chooseCountry = servers::chooseCountry,
                chooseServer = servers::chooseServer,
                update = servers::update,
                updateAll = servers::updateAll,
                add = onAdd,
                manage = remember(servers, context) {
                    ManageActions(
                        update = servers::update,
                        openProvider = openProvider,
                        renameSubscription = servers::renameSubscription,
                        shareSubscription = servers::shareSubscription,
                        deleteSubscription = servers::deleteSubscription,
                        subscriptionSettings = { gid ->
                            openEditor(
                                Intent(context, GroupSettingsActivity::class.java).putExtra(GroupSettingsActivity.EXTRA_GROUP_ID, gid)
                            )
                        },
                        connect = servers::chooseServer,
                        testServer = servers::testServer,
                        renameServer = servers::renameServer,
                        shareServer = servers::shareServer,
                        deleteServer = servers::deleteServer,
                        editServer = { id -> scope.launch { openServerEditor(context, id, openEditor) } },
                        closeShare = servers::closeShare,
                    )
                },
                announce = announce,
                serverShown = servers::serverShown,
            ),
            modifier = modifier,
            focus = focus,
        )
    }
}

/**
 * The wide layout (simple-ui "Адаптивная навигация и раскладка"): home as the list pane and «Серверы» as the detail
 * pane of ListDetailPaneScaffold, both shown; one snackbar for the two, over the whole width.
 */
@OptIn(ExperimentalMaterial3AdaptiveApi::class)
@Composable
private fun HomeAndServers(
    directive: PaneScaffoldDirective,
    home: @Composable () -> Unit,
    servers: @Composable () -> Unit,
    snackbar: SnackbarHostState,
) {
    val navigator = rememberListDetailPaneScaffoldNavigator<Any>(scaffoldDirective = directive)
    Box {
        ListDetailPaneScaffold(
            directive = navigator.scaffoldDirective,
            value = navigator.scaffoldValue,
            listPane = { AnimatedPane { home() } },
            detailPane = { AnimatedPane { servers() } },
        )
        SnackbarHost(snackbar, Modifier.align(Alignment.BottomCenter))
    }
}

@Composable
private fun SettingsSection(
    modes: ModesViewModel,
    openRouting: () -> Unit,
    settings: SettingsViewModel,
    onOpenClassic: () -> Unit,
    openClassicScreen: (ClassicScreen) -> Unit,
    openRepair: () -> Unit,
    snackbar: SnackbarHostState,
    setup: SetupViewModel,
    permissions: PermissionLaunchers,
    /** «Показать подсказки»; null where there is nothing to show them on. */
    showHints: (() -> Unit)?,
) {
    val state by modes.state.collectAsStateWithLifecycle()
    val settingsState by settings.state.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    // «Телеметрия» (add-proactive-telemetry C6): a screen over the section, kept across recreation; its row shows in the
    // advanced mode while an own subscription or a farewell is there.
    var telemetryOpen by rememberSaveable { mutableStateOf(false) }
    // «Изменения администратора» (C7): from «Телеметрия» or from the notification (RemoteHistoryRequest).
    var historyOpen by rememberSaveable { mutableStateOf(false) }
    var proxyOpen by rememberSaveable { mutableStateOf(false) }
    var permissionsOpen by rememberSaveable { mutableStateOf(false) }
    val setupState by setup.state.collectAsStateWithLifecycle()
    val historyRequested by RemoteHistoryRequest.pending
    LaunchedEffect(historyRequested) {
        if (historyRequested) {
            historyOpen = true
            RemoteHistoryRequest.pending.value = false
        }
    }
    LaunchedEffect(settings) {
        settings.reconnectOffers.collect {
            val result = snackbar.showSnackbar(
                context.getString(R.string.simple_next_connection), actionLabel = context.getString(R.string.simple_reconnect),
                duration = SnackbarDuration.Long,
            )
            if (result == SnackbarResult.ActionPerformed) settings.reconnect()
        }
    }
    LaunchedEffect(settings) { settings.messages.collect { snackbar.showSnackbar(it) } }
    val telemetry by rememberTelemetryStatus(active = settingsState.advanced || telemetryOpen)
    if (historyOpen) {
        RemoteHistoryScreen(onBack = { historyOpen = false })
        return
    }
    if (telemetryOpen) {
        TelemetryStatusScreen(telemetry, onBack = { telemetryOpen = false }, onOpenHistory = { historyOpen = true })
        return
    }
    if (proxyOpen) {
        LocalProxyScreen(
            settingsState.localProxy,
            settingsState.advanced,
            LocalProxyActions(settings::setLocalProxy, settings::setLocalProxyPassword, settings::newLocalProxyPassword),
            snackbar,
            onBack = { proxyOpen = false },
        )
        return
    }
    if (permissionsOpen) {
        PermissionsScreen(
            setupState, permissions.ask, permissions.autostartAnswered, setup::autostartQuestionClosed, snackbar,
            onBack = { permissionsOpen = false },
        )
        return
    }
    SectionScaffold(SimpleSection.SETTINGS, snackbar) { modifier ->
        SettingsScreen(
            state = state,
            settings = settingsState,
            telemetry = telemetry,
            permissions = permissionsSummary(setupState),
            permissionsMissing = setupState.missing.isNotEmpty(),
            actions = SettingsActions(
                openRouting = openRouting,
                dismissFallback = modes::dismissFallback,
                setAutostart = settings::setAutostart,
                setAutoUpdate = settings::setAutoUpdate,
                setAutoLearning = settings::setAutoLearning,
                setNightMode = settings::setNightMode,
                setAdvanced = settings::setAdvanced,
                setUpdateCheck = settings::setUpdateCheck,
                setUpdateWifi = settings::setUpdateWifi,
                setBetaUpdates = settings::setBetaUpdates,
                setExternalControl = settings::setExternalControl,
                openClassicScreen = openClassicScreen,
                openClassic = onOpenClassic,
                openRepair = openRepair,
                openTelemetry = { telemetryOpen = true },
                openLocalProxy = { proxyOpen = true },
                openPermissions = { permissionsOpen = true }.takeIf { setupState.needed.isNotEmpty() },
                showHints = showHints,
                openVpnSettings = {
                    if (!AlwaysOnVpn.openSettings(context)) {
                        scope.launch { snackbar.showSnackbar(context.getString(R.string.vpn_settings_missing)) }
                    }
                },
                checkUpdates = if (BuildConfig.IN_APP_UPDATER) {
                    // A release found opens in the update sheet (UpdatePrompt), as on entry.
                    { UpdateActivity.start(context, handoff = true) }
                } else {
                    null
                },
            ),
            modifier = modifier,
        )
    }
}

/** A crash of the app closed it last time: send the log (CrashReport). */
@Composable
private fun CrashPromptDialog(prompt: CrashReport.Prompt, onSend: () -> Unit, onDismiss: () -> Unit) {
    val button = Modifier.focusRing(FocusShapes.Pill)
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(prompt.title)) },
        text = { Text(stringResource(prompt.text)) },
        confirmButton = {
            TextButton(onClick = onSend, modifier = button.focusWhenShown()) {
                Text(stringResource(R.string.simple_crash_send))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, modifier = button) { Text(stringResource(R.string.simple_crash_dismiss)) }
        },
    )
}

/** The classic editor of an own server («Изменить параметры», advanced mode); back returns to the list. */
private suspend fun openServerEditor(context: Context, id: Long, launch: (Intent) -> Unit) {
    val profile = withContext(Dispatchers.IO) { ProfileManager.getProfile(id) } ?: return
    try {
        launch(profile.profileSettingsIntent(context, false))
    } catch (e: ActivityNotFoundException) {
        Logs.w(e)
    }
}
