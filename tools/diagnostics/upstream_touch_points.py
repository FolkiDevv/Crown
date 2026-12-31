"""Upstream touch-point check for the simple UI (openspec change simple-ui-redesign, design.md D2) and the Crown fork
identity (openspec/specs/repository-governance, requirement "Идентичность форка Crown").

Read-only: compares the working tree (committed, staged, unstaged and untracked files) with the merge base of a base
ref and HEAD (`git merge-base <base> HEAD`, the three-dot view: only the fork's own changes, not commits the base
gained after it) and lists every changed file outside the allowed set:
  - the touch-point table of design.md D2 (TOUCH_POINTS below) and the fork identity points (FORK_IDENTITY_POINTS);
  - the fork-only directories and files (FORK_DIRS): app/src/simple/, openspec/, tools/diagnostics/ and the fork
    identity files;
  - app/src/test/: only files that do not exist in the base (new JVM unit tests); a modified or deleted upstream test
    is a violation.

Run from the repository root:
    git fetch upstream main
    uv run tools/diagnostics/upstream_touch_points.py [--base upstream/main] [--all]

Exit code 0 when no file is outside the allowed set, 1 when one is, 2 on a git error.
"""

from __future__ import annotations

import argparse
import subprocess
import sys
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parents[2]

# design.md D2, the touch-point table (接入点清单). Keep both in sync: a new touch point is added there first.
TOUCH_POINTS: dict[str, str] = {
    "build.gradle.kts": "1: Compose compiler plugin declaration",
    "app/build.gradle.kts": "2: Compose plugin, buildFeatures.compose, dependencies, simple source dirs; 24: the unit tests compile the telemetry build check (buildSrc/src/main/kotlin/telemetry); 25: the debug-only telemetry queue probe source set (src/simple/debug), sqlite-jdbc for the queue tests",
    "app/src/main/AndroidManifest.xml": "3: SimpleActivity and WhitelistZoneReceiver declarations; crown: the crown:// link filter; 12: the restore watchdog service and check job; 15: ScannerActivity not singleTask (returns its result); 18: the shortcut executors not exported, ShortcutEntryActivity and ExternalControlReceiver; 21: DataProblemActivity declaration",
    "app/src/main/res/menu/main_drawer_menu.xml": "4: 'New interface' drawer item",
    "app/src/main/java/io/nekohasekai/sagernet/ui/MainActivity.kt": "5: SimpleUi.redirect in onCreate/onNewIntent and the drawer handler; crown: crown:// links opened from outside; 13: importProfile catches StackOverflowError; 14: crash report dialog on opening; 15: imports from other apps confirmed, scanner texts only from the app itself, nothing imported again from Recents; 21: notice of data rebuilt after a corruption",
    "app/src/main/java/io/nekohasekai/sagernet/bg/BaseService.kt": "6: SimpleHooks service connecting/start/stop; 10: in-place restart builds the next core first and keeps the tunnel; 12: sticky service, restore after the process died; 21: no start without the database",
    "app/src/main/java/io/nekohasekai/sagernet/group/RemoteRouteUpdater.kt": "7: SimpleConfigRepo.refresh",
    "app/src/main/java/moe/matsuri/nb4a/NativeInterface.kt": "8: network listener keyed by the gomobile refnum (leak fix); 35: the box waits for its own first interface update only, up to 3 s; close does not wait; the LinkProperties retry with delay; one reset per network across concurrent box listeners",
    "app/src/main/java/io/nekohasekai/sagernet/group/SubscriptionFetch.kt": "9: device limit headers of a subscription answer; 24: an own subscription sends x-hwid to its own hosts whatever the switches (Telemetry.subscriptionHopHeaders)",
    "app/src/main/java/io/nekohasekai/sagernet/group/SubscriptionRefresh.kt": "9: SimpleHooks.onSubscriptionFetched/onSubscriptionRefreshed",
    "app/src/main/java/io/nekohasekai/sagernet/bg/VpnService.kt": "10: in-place restart keeps the old tun and reuses it when its configuration is unchanged; 12: no consent activity on a restore; 21: no start without the database",
    "app/src/main/java/io/nekohasekai/sagernet/bg/proto/BoxInstance.kt": "10: dashboard port held by the box a restart replaces",
    "app/src/main/java/io/nekohasekai/sagernet/bg/TunSpec.kt": "10: new file, what a restart compares before it reuses the tun",
    "app/src/main/java/io/nekohasekai/sagernet/outbound/import/ClashYaml.kt": "11: limit on the values YAML aliases expand to, no collection keys or self-containing aliases; 13: nesting limit",
    "app/src/main/java/io/nekohasekai/sagernet/BootReceiver.kt": "12: PackageReplacedReceiver restores a connection the user wanted; 18: only the boot actions count as a boot",
    "app/src/main/java/io/nekohasekai/sagernet/bg/ServiceNotification.kt": "12: no notification post racing destroy() outlives it",
    "app/src/main/java/io/nekohasekai/sagernet/SagerNet.kt": "12: a new :bg reports a wanted connection no restart brought back; 14: CrashHandler.install keeps Android's handler, a new :bg reports a crash; crown: displayed version with the Throne base; 21: start-up stops when the database does not open; 25: UI and :bg reconcile the telemetry flag and move event files into the queue (TelemetryQueue.onProcessStart); 26: every process sets its state summary (TelemetryStability.onProcessCreate), UI and :bg read the exit records (TelemetryStability.onProcessStart)",
    "app/src/main/java/io/nekohasekai/sagernet/database/SettingsRegistry.kt": "12: restore keys are device-local; crown: pre-releases looked for by default on a preview build; 18: the external control switch is device-local; Crown#175: preserve updateWifi on desktop restore",
    "app/src/main/java/io/nekohasekai/sagernet/outbound/json/JsonInput.kt": "13: nesting limit of the JSON read",
    "app/src/main/java/io/nekohasekai/sagernet/scan/IpListsRepo.kt": "23: replaceEntries takes the rows per write transaction (default unchanged); neverWritten",
    "app/src/main/java/io/nekohasekai/sagernet/scan/DefaultIpLists.kt": "23: default lists seeded and migrated in chunks of 100 rows after their header, one whose seeding was cut short seeded again",
    "app/src/main/java/io/nekohasekai/sagernet/outbound/config/ConfigGenerator.kt": "22: the managed auto-selectors' watch interval and check timeout (SimpleHooks.watchIntervalSec, SimpleHooks.probeTimeoutMs); 24: the telemetry backend rule (TelemetryRoute) ahead of the route profile's rules; smart-route geosite-youtube/geosite-google proxy guard (SmartProxyGuard) ahead of geoip-ru => direct",
    "app/src/main/java/io/nekohasekai/sagernet/outbound/config/GeneratorSettings.kt": "24: telemetryHost, the backend host of the core rule",
    "app/src/main/java/io/nekohasekai/sagernet/database/SettingsMapper.kt": "24: telemetryHost from Telemetry.backendHost",
    "app/src/main/java/io/nekohasekai/sagernet/outbound/import/ProfileImport.kt": "13: the import report names the nesting limit",
    "app/src/main/java/io/nekohasekai/sagernet/ui/profiles/ProfileImports.kt": "13: the zip import catches StackOverflowError; 15: the scanner opened for its result",
    "app/src/main/java/io/nekohasekai/sagernet/utils/CrashHandler.kt": "14: the crash goes on to Android's handler (the process ends), a marker for the report instead of ProcessPhoenix; 21: a database that did not open leads to the data error screen, no marker and no report; 26: the telemetry crash event as a file, its id in the marker (TelemetryStability.onJavaCrash)",
    "app/src/main/java/io/nekohasekai/sagernet/ui/BlankActivity.kt": "14: opened from a crash report; the reporting flag ends with the share",
    "app/src/main/java/io/nekohasekai/sagernet/ui/ScannerActivity.kt": "15: the codes returned to the screen that opened it, or handed to MainActivity as the app's own intent",
    "app/src/main/java/io/nekohasekai/sagernet/ui/RouteFragment.kt": "15: the scanner opened for its result",
    "app/src/main/java/io/nekohasekai/sagernet/bg/SagerConnection.kt": "16: the service state outside :bg follows the bindings (read on connect, Idle when the service dies)",
    "app/src/main/java/io/nekohasekai/sagernet/QuickToggleShortcut.kt": "18: not the shortcut picker any more, a shortcut of a missing profile changes nothing",
    "app/src/main/java/io/nekohasekai/sagernet/ui/profile/ProfileSettingsActivity.kt": "18: the pinned server shortcut asks first on Android 7",
    "app/src/main/res/xml/settings_general.xml": "crown: daily update check switch on by default; 18: the external control switch",
    "app/src/main/java/io/nekohasekai/sagernet/database/ProfileManager.kt": "19: URL test results stored in batches without reading the profiles",
    "app/src/main/java/io/nekohasekai/sagernet/bg/test/TestSession.kt": "19: URL test results stored in batches; a log line per session",
    "app/src/main/java/io/nekohasekai/sagernet/database/SagerDatabase.kt": "21: a failed open keeps the file (only a corruption with a copy rebuilds it), no destructive fallback but for versions before 8",
    "app/src/main/java/io/nekohasekai/sagernet/database/GroupRepo.kt": "25: add, save and delete reconcile the telemetry flag (TelemetrySwitch.groupsChanged)",
    "app/src/main/java/io/nekohasekai/sagernet/database/backup/BackupRestore.kt": "25: a restore with groups reconciles the telemetry flag (TelemetrySwitch.reconcileNow, synchronously: the restart may end the process before queued work); 28: every restore checks the settings snapshot now (TelemetrySnapshot.checkNow)",
}
TOUCH_POINTS.update({p: f"{TOUCH_POINTS[p]}; {n}" if p in TOUCH_POINTS else n for p, n in {"app/src/main/java/io/nekohasekai/sagernet/bg/BaseService.kt": "27: connection telemetry (ConnectionTelemetry: start, failure kind, stop reason, URL test of the current server); Binder.urlTestWarm (WarmUrlTest)", "app/src/main/java/io/nekohasekai/sagernet/bg/VpnService.kt": "27: session end reason of a revoke or a missing consent", "app/src/main/java/io/nekohasekai/sagernet/bg/autoselector/AutoSelectorRuntime.kt": "27: auto_switch, auto_rebuild and auto_core latency from the monitor samples", "app/src/main/java/io/nekohasekai/sagernet/bg/test/TestSession.kt": "27: URL test results to the hourly server_latency aggregate", "app/src/main/java/io/nekohasekai/sagernet/bg/test/TestSpec.kt": "27: telemetry flag (off for the repair checks)", "app/src/main/java/io/nekohasekai/sagernet/ui/test/TestSessionClient.kt": "27: startProfiles passes the telemetry flag", "app/src/main/java/io/nekohasekai/sagernet/group/SubscriptionRefresh.kt": "27: subscription_update of an own subscription (SubscriptionTelemetry)", "app/src/main/java/io/nekohasekai/sagernet/outbound/import/ImportReport.kt": "27: issueGroups by kind and count only", "app/src/main/aidl/io/nekohasekai/sagernet/aidl/ISagerNetService.aidl": "27: urlTestUnrecorded, the URL test of the repair checks kept out of server_latency; urlTestWarm, the delay the simple home screen shows (WarmUrlTest)", "app/src/main/java/io/nekohasekai/sagernet/SagerNet.kt": "27: stopService carries the reason of a stop the app makes on its own", "app/src/main/java/io/nekohasekai/sagernet/database/GroupRepo.kt": "27: deleting the running group stops with the app reason", "app/src/main/java/io/nekohasekai/sagernet/database/ProfileManager.kt": "27: deleting the running profile stops with the app reason", "app/src/main/java/io/nekohasekai/sagernet/ui/BackupFragment.kt": "27: a restore stops with the app reason", "app/src/main/java/io/nekohasekai/sagernet/ktx/Utils.kt": "27: triggerFullRestart stops with the app reason", "app/src/main/java/io/nekohasekai/sagernet/ui/settings/GeneralSettingsScreens.kt": "27: a service mode change stops with the app reason"}.items()})  # 27: add-proactive-telemetry C4
TOUCH_POINTS.update({"app/src/main/res/xml/network_security_config.xml": "29: debug-overrides: debuggable builds also trust user CAs (the telemetry stand's local CA); release builds unchanged, system CAs only"})  # 29: add-proactive-telemetry C6
TOUCH_POINTS.update({p: f"{TOUCH_POINTS[p]}; {n}" if p in TOUCH_POINTS else n for p, n in {"app/build.gradle.kts": "30: BouncyCastle Ed25519 for the remote changes", "app/proguard-rules.pro": "30: -dontwarn javax.naming (BouncyCastle)", "app/src/main/java/io/nekohasekai/sagernet/ui/settings/SettingsScreenFragment.kt": "30: an open settings screen reads the store again after a remote change and on start (RemoteChangeSignal); onStoreReread for rows a screen binds itself", "app/src/main/java/io/nekohasekai/sagernet/ui/settings/NetworkSettingsScreens.kt": "30: the Tun screen widens the private ranges again after a re-read", "app/src/main/java/io/nekohasekai/sagernet/ui/settings/SettingsWidgets.kt": "30: StringListPreference.reread shows the stored list again without writing it", "app/src/main/java/io/nekohasekai/sagernet/ui/settings/SubscriptionSettingsScreen.kt": "30: the sub_auto_update rows show a remote change (onStoreReread)", "app/src/main/java/io/nekohasekai/sagernet/ui/AppManagerActivity.kt": "30: an open app list reads the selection again after a remote change of the split tunnel"}.items()})  # 30: add-proactive-telemetry C7
TOUCH_POINTS.update({p: f"{TOUCH_POINTS[p]}; {n}" if p in TOUCH_POINTS else n for p, n in {"app/src/main/java/io/nekohasekai/sagernet/ui/LogcatFragment.kt": "31: the «Send to support» menu item of an own subscription (SupportLog.attachMenu)", "app/src/main/java/io/nekohasekai/sagernet/ui/BlankActivity.kt": "31: «Send» of a crash report sends the log bundle to support with an own subscription (SupportLog.sendCrash)"}.items()})  # 31: add-proactive-telemetry C8
TOUCH_POINTS.update({p: f"{TOUCH_POINTS[p]}; {n}" if p in TOUCH_POINTS else n for p, n in {"app/src/main/java/io/nekohasekai/sagernet/bg/autoselector/AutoSelectorRuntime.kt": "33: an exhausted pool keeps the running core and rechecks it when a rebuild cannot run other members (ExhaustedPool); no rebuild while the simple network check found no internet (SimpleHooks.networkUnusable); the rebuild backoff ends only on a member that answered; a failure recorded within the pause is not tested again", "app/src/main/res/values/strings.xml": "33: autosel_footer_exhausted says the selector keeps checking and rebuilds only when other profiles can run", "app/src/main/res/values-ru/strings.xml": "33: autosel_footer_exhausted says the selector keeps checking and rebuilds only when other profiles can run", "app/src/main/res/values-fa/strings.xml": "33: autosel_footer_exhausted says the selector keeps checking and rebuilds only when other profiles can run", "app/src/main/res/values-zh-rCN/strings.xml": "33: autosel_footer_exhausted says the selector keeps checking and rebuilds only when other profiles can run"}.items()})  # 33: stop-pointless-restarts-when-all-servers-fail
TOUCH_POINTS.update({p: f"{TOUCH_POINTS[p]}; {n}" if p in TOUCH_POINTS else n for p, n in {"app/src/main/java/io/nekohasekai/sagernet/bg/autoselector/AutoSelectorProfiles.kt": "34: a ranking a start waits on starts early when another test session holds the engine over 5 s; once the engine is free, what that session measured meanwhile is not tested again", "app/src/main/java/io/nekohasekai/sagernet/bg/test/TestEngine.kt": "34: queueUrlTests with a bounded wait for the engine (lockWithin) and the list to test taken once it is free"}.items()})  # 34: dont-block-auto-connect-on-test-lock
TOUCH_POINTS.update({"app/src/main/java/io/nekohasekai/sagernet/utils/DefaultNetworkListener.kt": "35: each listener on its own coroutine on Dispatchers.IO in event order (simple/net/NetworkFanout), start/stop and the system callbacks never wait for a listener", "app/src/main/java/io/nekohasekai/sagernet/SagerNet.kt": f"{TOUCH_POINTS['app/src/main/java/io/nekohasekai/sagernet/SagerNet.kt']}; 35: the underlying network stored by an inline network listener, ahead of the service's, and volatile"})  # 35: bound-network-listener-callbacks (#131)
TOUCH_POINTS.update({p: f"{TOUCH_POINTS[p]}; {n}" if p in TOUCH_POINTS else n for p, n in {"app/src/main/java/io/nekohasekai/sagernet/database/SettingsMapper.kt": "36: CoreMemberCheck keeps the core's verdicts by the checked config (simple/autoselector/MemberVerdictCache), checks the structural check's builds, one thread pool per process", "app/src/main/java/io/nekohasekai/sagernet/outbound/config/ConfigGenerator.kt": "36: rejectedMembers hands the members' structural builds to the core check", "app/src/main/java/io/nekohasekai/sagernet/outbound/config/ChainBuilder.kt": "36: a hop's build from candidateError lent to the core check and taken by the next chain of that hop (not Custom or extra-core)", "app/src/main/java/io/nekohasekai/sagernet/outbound/config/RoutingInput.kt": "36: MemberCheck.rejected with the members' builds"}.items()})  # 36: cache-auto-selector-member-builds (#125)
TOUCH_POINTS.update({p: f"{TOUCH_POINTS[p]}; {n}" if p in TOUCH_POINTS else n for p, n in {"app/src/main/java/io/nekohasekai/sagernet/outbound/config/AutoSelectorPlan.kt": "37: SelectorStore.staleBefore (0 by default): results taken before it rank as untested in the build order, rerank and buildChanged, and a pool ranked before it is no prior", "app/src/main/java/io/nekohasekai/sagernet/outbound/config/ConfigGenerator.kt": "37: no warm health from before SelectorStore.staleBefore, and restore_selected false on crown-auto-selector when it dropped any", "app/src/main/java/io/nekohasekai/sagernet/database/SettingsMapper.kt": "37: the selector store's staleBefore is SimpleHooks.warmCutoff, read once per store"}.items()})  # 37: drop-other-network-warm-results (#126)
TOUCH_POINTS.update({p: f"{TOUCH_POINTS[p]}; {n}" if p in TOUCH_POINTS else n for p, n in {"app/src/main/java/io/nekohasekai/sagernet/bg/autoselector/AutoSelectorRuntime.kt": "38: the monitor reads the core every 2 s only while the app or the status screen is in front, the core probes, an exhausted pool is in its grace, or 30 s after a start or an action, else every 10 s (AutoSelectorPollRate); status() hands the status to readers in :bg without a JSON round trip", "app/src/main/java/io/nekohasekai/sagernet/bg/autoselector/AutoSelectorPollRate.kt": "38: new file, the monitor's poll interval", "app/src/main/java/io/nekohasekai/sagernet/bg/BaseService.kt": "38: registering the foreground, VPN sign-in or status screen callback makes the auto-selector monitor read the status at once"}.items()})  # 38: reduce-auto-status-polling
TOUCH_POINTS.update({p: f"{TOUCH_POINTS[p]}; {n}" if p in TOUCH_POINTS else n for p, n in {"app/src/main/java/io/nekohasekai/sagernet/outbound/config/AutoSelectorPlan.kt": "39: SelectorStore.crownAuto (false by default)", "app/src/main/java/io/nekohasekai/sagernet/outbound/config/ConfigGenerator.kt": "39: a selector SelectorStore.crownAuto names, not balancing and not behind an upstream, is built as the core's crown-auto-selector (simple/autoselector/CrownAutoSelector)", "app/src/main/java/io/nekohasekai/sagernet/database/SettingsMapper.kt": "39: the selector store's crownAuto is SimpleHooks.crownAutoSelector", "app/src/main/java/io/nekohasekai/sagernet/SagerNet.kt": "39: the :bg start installs CoreNetworkSignal (the physical network and waking from sleep for the core's crown-auto-selector)", "app/src/main/java/moe/matsuri/nb4a/NativeInterface.kt": "39: after a box's updateDefaultInterface, CoreNetworkSignal.interfaceReady (the core's auto-select may check in that network)"}.items()})  # 39: Crown#153, crown-auto-selector

TOUCH_POINTS.update({
    "app/src/main/aidl/io/nekohasekai/sagernet/aidl/ICoreService.aidl": "Crown#174: route selection in the core process",
    "app/src/main/java/io/nekohasekai/sagernet/bg/CoreService.kt": "Crown#174: update route selection",
    "app/src/main/java/io/nekohasekai/sagernet/update/UpdateManager.kt": "Crown#174: cancellable APK transfer over the selected route",
})
TOUCH_POINTS["app/src/main/java/io/nekohasekai/sagernet/bg/VpnService.kt"] += "; Crown#174: expose the live bypass setting"

for path in (
    "Constants", "update/UpdateManager", "update/UpdateActivity", "update/UpdateVerifier",
    "update/UpdateNotifications", "update/UpdateScheduler", "ui/settings/GeneralSettingsScreens",
):
    source = f"app/src/main/java/io/nekohasekai/sagernet/{path}.kt"
    TOUCH_POINTS[source] = (TOUCH_POINTS.get(source, "") + "; Crown#175: verified Wi-Fi prefetch and install").lstrip("; ")
for locale in ("values", "values-ru", "values-fa", "values-zh-rCN"):
    TOUCH_POINTS[f"app/src/main/res/{locale}/strings.xml"] += "; Crown#175: Wi-Fi preference and Install action"

for path in ("bg/RouteTester", "outbound/config/RouteRuleOrigin", "ui/route/RouteTesterActivity"):
    TOUCH_POINTS[f"app/src/main/java/io/nekohasekai/sagernet/{path}.kt"] = (
        "44: the rule against apps outside the VPN (simple/guard/OwnerGuard) in the route tester"
    )

TOUCH_POINTS.update({
    "app/src/main/java/io/nekohasekai/sagernet/widget/StatsBar.kt": "46: a screen without the status bar hides it at once",
    "buildSrc/build.gradle.kts": "47: AGP 9 for Material 3 1.5",
    "gradle.properties": "47: AGP 9, android.nonFinalResIds dropped",
    "gradle/wrapper/gradle-wrapper.properties": "47: Gradle 9 for AGP 9",
})  # 46, 47: Crown#196

TOUCH_POINTS["app/src/main/java/io/nekohasekai/sagernet/ui/ScannerActivity.kt"] += "; 48: which answer to give Android about the camera"
TOUCH_POINTS.update({
    "app/src/main/java/io/nekohasekai/sagernet/utils/OemBackground.kt": "48: whether the vendor has an autostart screen",
    "app/src/main/res/layout/layout_scanner.xml": "48: the camera hint",
    "app/src/main/java/io/nekohasekai/sagernet/ui/VpnRequestActivity.kt": "48: the proxy mode chosen without starting the service",
})  # 48: Crown#197

# openspec/specs/repository-governance, requirement "Идентичность форка Crown". Keep both in sync.
FORK_IDENTITY_POINTS: dict[str, str] = {
    "buildSrc/src/main/kotlin/Helpers.kt": "crown: package, version and BuildConfig fields from fork.properties, APK name; 24: telemetry build values (CROWN_TELEMETRY_URL/_DOMAINS/_KEYS) checked into BuildConfig TELEMETRY_*",
    "buildSrc/src/main/kotlin/telemetry/TelemetryBuildValues.kt": "24: new file, the telemetry build values check, also compiled into the app's unit tests",
    "app/src/main/java/io/nekohasekai/sagernet/update/UpdateChecker.kt": "crown: update repository and changelog file; Crown#174: routed discovery and metadata, trusted release page; Crown#175: offer identity",
    "app/src/main/java/io/nekohasekai/sagernet/ui/AboutFragment.kt": "crown: GitHub link to the update repository",
    "app/src/main/java/io/nekohasekai/sagernet/SagerNet.kt": "crown: displayed version with the Throne base",
    "app/src/main/java/io/nekohasekai/sagernet/ktx/Nets.kt": "crown: User-Agent Crown/Android/ with the Crown version; 24: per-hop headers of httpGet (HttpGetOptions.hopHeaders)",
    "buildScript/release_assets.py": "crown: update manifest for previews too; coreRef from fork.properties CROWN_CORE_REF",
    "buildScript/release_notes.sh": "crown: fork changelog",
    ".github/actions/throne-core/action.yml": "crown: the core from fork.properties CROWN_CORE_REPOSITORY/CROWN_CORE_REF (FolkiDevv/CrownDesktop, #146)",
    "buildScript/fdroid/prebuild.sh": "crown: the core from fork.properties CROWN_CORE_REPOSITORY/CROWN_CORE_REF (FolkiDevv/CrownDesktop, #146)",
    ".github/workflows/preview.yml": "crown: removed, release.yml publishes the previews",
    ".github/workflows/release.yml": "crown: every push to main publishes a preview or stable release (fork.properties RELEASE); 32: telemetry build secrets, the R8 mapping kept, mapping and symbols uploaded to the telemetry backend",
    ".github/workflows/ci.yml": "crown: pull requests, main and develop only, release plan check; 32: gosymindex tests",
    "README.md": "crown: the fork's README",
    "app/src/main/java/io/nekohasekai/sagernet/database/MarkerEntity.kt": "41: a mixed inbound without a password goes off once",
    "app/src/main/java/io/nekohasekai/sagernet/database/DataStore.kt": "crown: daily update check on by default; Crown#175: updateWifi",
    "app/src/main/res/xml/settings_general.xml": "crown: daily update check switch on by default; Crown#175: updateWifi",
    "app/src/main/java/io/nekohasekai/sagernet/database/SettingsRegistry.kt": "crown: pre-releases looked for by default on a preview build",
    "app/src/main/java/io/nekohasekai/sagernet/ui/SubscribeFlows.kt": "crown: crown:// links pasted, scanned or shared; 15: text and files from other apps imported once confirmed",
}

FORK_DIRS = (
    "app/src/simple/", "openspec/", "tools/diagnostics/",
    # fork identity files
    "fork.properties", "CROWN_CHANGELOG.md", "CROWN.md", "buildSrc/src/main/kotlin/Fork.kt", "app/src/oss/res/",
    "buildScript/release_plan.sh", ".github/images/crown/", ".coderabbit.yaml", "AGENTS.md", "CLAUDE.md",
    # 32: telemetry (openspec add-proactive-telemetry, design.md D12): the symbol index tool and the CI upload
    "tools/gosymindex/", "buildScript/telemetry_upload.sh",
    ".claude/skills/", ".agents/skills/", ".gitattributes",
)
NEW_ONLY_DIRS = ("app/src/test/",)


def git(*args: str) -> str:
    result = subprocess.run(
        ["git", *args], cwd=REPO_ROOT, capture_output=True, text=True, check=False
    )
    if result.returncode != 0:
        raise RuntimeError(f"git {' '.join(args)}: {result.stderr.strip()}")
    return result.stdout


def changed_files(base: str) -> dict[str, str]:
    """path -> status letter (A/M/D/T) against base, of the working tree and of the index (a staged change stays
    visible when the working copy was restored); untracked files count as added."""
    changes: dict[str, str] = {}
    for cached in (False, True):
        args = ["diff", "--name-status", "--no-renames", "-z"] + (["--cached"] if cached else []) + [base, "--"]
        parts = git(*args).split("\0")
        for i in range(0, len(parts) - 1, 2):
            status, path = parts[i], parts[i + 1]
            # an A in either comparison is only A when the path is missing from base; any other status wins
            if changes.get(path) in (None, "A"):
                changes[path] = status[:1]
    for path in git("ls-files", "--others", "--exclude-standard", "-z").split("\0"):
        if path:
            changes.setdefault(path, "A")  # keep a base-relative status (git rm --cached leaves a D)
    return changes


def classify(path: str, status: str) -> tuple[bool, str]:
    """(allowed, reason)"""
    if path in TOUCH_POINTS:
        return True, f"touch point {TOUCH_POINTS[path]}"
    if path in FORK_IDENTITY_POINTS:
        return True, f"touch point {FORK_IDENTITY_POINTS[path]}"
    for prefix in FORK_DIRS:
        if path.startswith(prefix):
            return True, f"fork directory {prefix}"
    for prefix in NEW_ONLY_DIRS:
        if path.startswith(prefix):
            if status == "A":
                return True, f"new file in {prefix}"
            return False, f"existing upstream file in {prefix} (only new files are allowed)"
    return False, "outside the touch-point lists (design.md D2, repository-governance)"


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--base", default="upstream/main", help="upstream ref to compare with (default: upstream/main)")
    parser.add_argument("--all", action="store_true", help="also list allowed changes outside the fork directories")
    args = parser.parse_args()

    try:
        git("rev-parse", "--verify", "--quiet", f"{args.base}^{{commit}}")
        # Upstream moves on after the last merge; its own new commits are not the fork's changes.
        merge_base = git("merge-base", args.base, "HEAD").strip()
        changes = changed_files(merge_base)
    except RuntimeError as exc:
        print(f"FATAL: {exc}")
        if args.base.startswith("upstream/"):
            print("hint: git remote add upstream https://github.com/throneproj/ThroneForAndroid && git fetch upstream main")
        return 2

    touched: list[str] = []
    violations: list[str] = []
    for path in sorted(changes):
        status = changes[path]
        allowed, reason = classify(path, status)
        if not allowed:
            violations.append(f"{status} {path}: {reason}")
        elif path in TOUCH_POINTS or path in FORK_IDENTITY_POINTS:
            touched.append(f"{status} {path}: {reason}")
        elif args.all and not path.startswith(FORK_DIRS):
            touched.append(f"{status} {path}: {reason}")

    print(f"base: {args.base} (merge base {merge_base[:8]}), changed files: {len(changes)}")
    print(f"allowed changes outside the fork directories ({len(touched)}):")
    for line in touched:
        print(f"  {line}")
    print(f"outside the list ({len(violations)}):")
    for line in violations:
        print(f"  {line}")
    return 1 if violations else 0


if __name__ == "__main__":
    sys.exit(main())
