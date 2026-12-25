# Proxy Connection Specification

## Purpose

Defines the lifecycle and system integration of the VPN/proxy connection service: state machine, foreground notification, IPC binding from the UI process, and system entry points (quick settings tile, boot receiver, broadcast actions).

## Requirements

### Requirement: Connection state machine
The connection service SHALL expose exactly the states Connecting, Connected, Stopping, Stopped, and SHALL transition through them in order when starting or stopping a profile. The service SHALL never report Idle; Idle is a UI-only state shown before any service is bound.

#### Scenario: Start a profile
- **WHEN** the user starts a profile from the UI
- **THEN** the service reports Connecting, and on success reports Connected; failures surface as an error state with a user-visible message

#### Scenario: Start while a test session runs
- **WHEN** the user starts a profile while another test session (a manual test, a test after a subscription
  update) holds the test engine
- **THEN** the service does not stay in Connecting until that session ends; it waits for the engine at most 5 s
  (auto-selector, «Ranking before a start does not wait on another test»)

#### Scenario: Stop a running connection
- **WHEN** the user stops a connected service
- **THEN** the service reports Stopping and then Stopped, and the VPN interface is torn down

#### Scenario: Service process crashed
- **WHEN** an uncaught exception is thrown in the service process
- **THEN** the process ends (diagnostics-logging, «Crash and error reporting path») instead of living on with its core and tunnel out of control; the UI, the notification, the tile and the widgets show the connection stopped, or connected again once the restore below brings it back

### Requirement: Network changes do not hold the state machine
A default-network change MUST NOT delay the Connecting or Stopping transition by more than the core's own wait for its network: a core start SHALL wait only for its own first network update, at most 3 s, and a core stop SHALL wait for no network listener. Network listeners SHALL run off the service's main thread, each in event order, and a slow one MUST NOT delay another.

#### Scenario: Stop right after a network switch
- **WHEN** the user stops the VPN while the device is switching between Wi-Fi and mobile data
- **THEN** the service reaches Stopped as fast as after a stop on a stable network, and the notification stays responsive

### Requirement: In-place restart keeps traffic inside the tunnel
Switching the profile of a running service or reloading it (from the UI, the notification, a widget, the auto-selector, the network regime watcher or a subscription refresh) MUST NOT let traffic leave around the tunnel while the VPN interface configuration stays the same, and SHALL keep any gap to what Android imposes when it changes. The service SHALL build the next core while the running one still carries traffic, and SHALL close the running core only once the next one is built. The VPN interface of the running core MUST stay the VPN network until the next core takes it over: when the next core asks for an interface with the same configuration (addresses, routes, DNS, MTU, app lists with the uids their packages have at that moment, so a listed app installed or removed since counts as a change, HTTP proxy, bypass and metered flags), it SHALL get the same interface without a new `VpnService.Builder.establish()`, so the interface never changes; otherwise `establish()` replaces it. The kept interface MUST be closed when the restart does not end in a running core: the next core fails to start, a stop arrives during the restart, or the service stops. When the next core cannot be built, the restart SHALL fall back to closing the tunnel first and starting as a plain start. The app SHALL own the file descriptor of each VPN interface it establishes; the core works on its own duplicate and never takes the app's one down. A changed interface configuration is only as seamless as Android makes it: `establish()` resets the old interface before the network has the new one's routes, and a change of the allowed or disallowed apps or of the bypass flag makes Android disconnect the old VPN network before the new one connects (AOSP `Vpn.updateLinkPropertiesInPlaceIfPossible`), and a change of the metered flag, or of the uids of unchanged app lists (a listed app installed, removed or reinstalled since), MUST close the old interface before the next `establish()`, as a plain restart, because Android sets that flag and the uids only when it creates the network and hands the network over whenever the package names are the same (AOSP `Vpn.agentConnect`, `Vpn.updateLinkPropertiesInPlaceIfPossible`); the app cannot close those gaps, and «Always-on VPN» with «Block connections without VPN» is the protection there.

#### Scenario: Server switch while connected
- **WHEN** the user selects another server while the VPN is connected
- **THEN** no connection leaves the device outside the VPN during the switch, the VPN network stays in the system's network list, and the new core runs on the same VPN interface

#### Scenario: Restart that changes the app lists, the bypass or the metered flag
- **WHEN** a restart changes the allowed or disallowed apps of the VPN (also by a listed app installed or removed since), its bypass flag or its metered flag
- **THEN** the VPN network is replaced and carries the new setting, a short gap is possible, and with «Block connections without VPN» on no connection leaves outside the VPN

#### Scenario: New core fails to start
- **WHEN** a restart's next core fails to start
- **THEN** the service stops with the error, and no VPN interface without a core is left behind

#### Scenario: Stop during a restart
- **WHEN** the user stops the service while a restart builds or starts the next core
- **THEN** the build is cancelled, the service ends Stopped and the kept VPN interface is closed

### Requirement: Restore after the service process died
The app SHALL keep a device-local mark, in the shared settings, that the user wants the connection running: set when the user or an autostart (boot, the package-replaced receiver, always-on VPN) starts the service, and removed by every stop — the main button of either interface, the notification, the quick settings tile, a widget, a shortcut, a failed start, the user turning the VPN off in the system or another VPN app taking over (`onRevoke`). A mark from an earlier boot MUST count as absent. While the mark stands the service SHALL be sticky (`START_STICKY`), and a restart after the service process died SHALL start the selected profile again; with no mark it SHALL stop at once. Because Android may postpone or skip the restart of a sticky service when no other process of the app is alive or not cached, the app MUST NOT depend on it: while the mark stands the service SHALL keep a binding to a watchdog service in a process of its own, and the death of the service process SHALL make the watchdog start the service again at once, also when the UI process is dead or cached. When every process of the app dies at once, a periodic check scheduled with the system (at most every 15 min while the mark stands) SHALL find the mark without a running service and start the restore the same way. The connection SHOULD be back within 15 s of the death; when Android itself delays the start of the service (a restart it already scheduled), it MAY take longer, and it MUST come back without the user once Android starts the service. A restore that does not start MUST leave the foreground, so that no notification reads as connected while the VPN is off; the reason it gave up is the message of the Stopped state. Restores MUST be limited to 3 within 10 minutes and to 3 in a row that never reach Connected (the periodic check starts them further apart than that window), counted in the shared settings before each start; a start by the user or an autostart begins the count anew; past the limit the mark is removed and the user gets a notification «VPN stopped after a failure» with a Connect action. A restore MUST NOT start an activity: without the VPN consent, or when Android refuses the foreground start in the background, the mark is removed and a notification with a Connect action is shown instead; a restore whose start fails reports the error in a notification too. A new service process that finds the mark but no running service (no restart came) SHALL post the notification «VPN disconnected unexpectedly». Each of these reports ends the restore: the mark is removed and the reason is kept as the last start error, which both interfaces show until the user dismisses it or starts again. An update installed from outside the app SHALL bring back a connection that ran before the install.

#### Scenario: Service process killed while connected
- **WHEN** the service process dies while the VPN is connected and the user did not stop it
- **THEN** the service starts again and the selected profile connects again without the user's action

#### Scenario: Service process killed while the UI process is dead
- **WHEN** the UI process is dead or cached and the service process dies while the VPN is connected
- **THEN** the watchdog starts the service again and the selected profile connects without the user opening the app; if Android refuses the start, the notification «VPN disconnected unexpectedly» is shown at once

#### Scenario: Every process of the app killed at once
- **WHEN** the service process, the watchdog and the UI die together while the VPN is connected and the user did not stop it
- **THEN** the periodic check starts the service again within its period (or the user is notified when Android refuses), and no notification of the dead service stays after that

#### Scenario: User connects after a restore gave up
- **WHEN** the user connects again after a restore gave up and the service process then dies
- **THEN** the restore starts again: the count of restores began anew with the user's start

#### Scenario: Restore gives up
- **WHEN** a restore does not start (the limit is reached or the VPN consent is gone)
- **THEN** no notification of the service reads as connected or connecting, and the home screen shows the reason

#### Scenario: Stopped by the user before the process died
- **WHEN** the user stops the connection and the service process is killed afterwards
- **THEN** no connection is started again and no notification is shown

#### Scenario: Profile that kills the process on every start
- **WHEN** every start of the selected profile kills the service process
- **THEN** the service is started again at most 3 times within 10 minutes, then it stays stopped and the notification «VPN stopped after a failure» is shown

#### Scenario: VPN consent revoked
- **WHEN** the system restarts the service after its process died and the VPN consent is gone
- **THEN** no consent screen opens; the notification «VPN not restored» offers to connect

#### Scenario: Installed from a store or adb while connected
- **WHEN** a new version of the app is installed from outside the app while the connection runs
- **THEN** the connection starts again after the install, with or without auto-connect

### Requirement: Foreground service notification
While the service runs it SHALL present a foreground notification showing the current profile and traffic statistics, and SHALL offer quick actions including stop and switch to next/previous profile.

#### Scenario: Statistics visible in notification
- **WHEN** a connection is established and traffic flows
- **THEN** the notification shows updated uplink/downlink totals

### Requirement: UI process binding
The UI process SHALL communicate with the running service over an AIDL connection, receiving state changes, traffic updates, and test results, and SHALL degrade gracefully (show Idle) when no service is running.

Outside the service process the stored service state MUST follow the bindings: a binding that connects to a running service MUST store the state the service reports at that moment, unless a state change reached the process after the binding registered its callback; the death of the service process MUST store Idle. A process without a live binding (for example one started only for a notification action) MUST NOT decide from the stored state whether to reload the running service: it MUST first bind and read the service's state, and MUST send a reload only to a service confirmed Connected. The service process MUST compare a connected core with the stored server and routing after each network check and when the UI process asks for it, and MUST reload on a difference at most once per choice; it MUST NOT reload when they match.

#### Scenario: UI reconnects to a running service
- **WHEN** the UI process starts while a service is already running
- **THEN** it binds, receives the current state, and reflects it without restarting the service

#### Scenario: New UI process knows the running state before any change
- **GIVEN** the VPN is connected and Android ended the UI process
- **WHEN** the app is opened again and binds to the service
- **THEN** the stored state in the UI process is Connected before the service reports any change, and a server chosen now reloads the running service at once

#### Scenario: Service process died
- **WHEN** the service process dies while the UI process is bound
- **THEN** the stored state in the UI process is Idle, and app requests made "through the proxy" report that no profile is running instead of trying the closed local port

#### Scenario: Choice made without a live binding
- **GIVEN** the UI process has no binding to the service
- **WHEN** it applies a server or traffic mode
- **THEN** it binds, reads the service state, reloads the service only if it is Connected, and otherwise leaves the reload to the watch that waits for Connected and to the check in the service process

#### Scenario: A reload that cannot bring the choice
- **WHEN** the service process found the connected core different from the choice and reloaded it, and the new core still differs from the same choice
- **THEN** it does not reload again and logs the difference

### Requirement: Apps outside the VPN cannot use its tunnel
On Android 10 and later, when a per-app list is set or the user has another profile, the core SHALL refuse TCP, UDP and DNS traffic from the tunnel whose owner Android does not name: such an app is outside the VPN and sends from the tunnel's interface to learn the exit address. Pings have no owner, so the tunnel SHALL answer them itself instead of passing them to a WireGuard server. The system's own DNS SHALL keep working in a VPN of chosen apps only, with Private DNS set to a host name too.

#### Scenario: Excluded app sends from the tunnel interface
- **WHEN** an app excluded from the VPN binds a socket to the tunnel's interface and connects or sends a DNS query
- **THEN** the connection is refused and the query gets no address, while apps in the VPN and the excluded app's own direct traffic are not affected

#### Scenario: Android 10 sends every system query as its own user
- **WHEN** only chosen apps use the VPN on Android 10 and one of them asks the tunnel's DNS with a resolver of its own, as Chrome does
- **THEN** the system's DNS for the chosen apps keeps working, now and after a reconnect

### Requirement: External control actions
The app SHALL support broadcast/Intent actions to stop the service, reload the running configuration, switch to the next or previous profile, and switch to a profile by id, invokable from the notification, widgets, the quick settings tile and the app's own launcher shortcuts (dynamic, and pinned ones the system starts on the app's behalf).

Another app MUST NOT be able to start, stop or switch the connection unless the user allowed it: the activities that carry out a shortcut (toggle, enable, disable) MUST NOT be exported, and the only exported shortcut entry MUST only hand the toggle shortcut to the launcher's shortcut picker (`ACTION_CREATE_SHORTCUT`) or, for a pinned shortcut the launcher starts itself (Android 7.0–7.1), ask the user before it toggles and then carry out exactly the action it asked about, or nothing when the connection state or the selected profile changed meanwhile; it MUST NOT change the connection by itself on Android 8 and later. A shortcut, widget or tile start SHALL stay an explicit start by the user (it marks the connection as wanted and starts the restore count over), and a stop from them SHALL clear the mark. A profile id from a shortcut or another app MUST be acted on only when that profile exists; an unknown id MUST change nothing (no stop, no selection). The boot receiver MUST act only on `BOOT_COMPLETED`/`LOCKED_BOOT_COMPLETED`, which only the system can send, and ignore any other action.

The setting «Allow other apps to control the VPN» (classic Settings › General, simple settings in the advanced mode) SHALL be off by default and device-local (never exported to or restored from a backup). While it is on, an exported receiver in the service process SHALL accept `<applicationId>.action.CONNECT`, `.action.DISCONNECT` and `.action.TOGGLE` with an optional extra `profile` (the id of an existing profile, as a long, an int or text; any other value makes the request change nothing); it reads the setting on every broadcast, so a change acts from the next broadcast on. It MUST NOT start the VPN without a VPN consent the user already gave, and MUST NOT change any other setting or data. While the setting is off the receiver MUST change nothing.

#### Scenario: Quick settings tile toggle
- **WHEN** the user taps the quick settings tile with no active connection
- **THEN** the app starts the currently selected profile; tapping again stops it

#### Scenario: Another app starts a shortcut activity
- **WHEN** another app (or `adb shell am start`) starts the toggle, enable or disable shortcut activity by name, with or without a `profile` extra
- **THEN** Android refuses the start (the activity is not exported) and the connection does not change

#### Scenario: Shortcut of a deleted server
- **WHEN** the user taps a pinned shortcut of a server that no longer exists
- **THEN** the app says the server no longer exists and the connection, running or not, stays as it was

#### Scenario: Forged boot broadcast
- **WHEN** another app sends an explicit broadcast with any action other than the boot ones to the boot receiver while auto connect is on
- **THEN** the receiver ignores it and the VPN does not start

#### Scenario: Automation app while external control is off
- **WHEN** the setting «Allow other apps to control the VPN» is off and an app sends `<applicationId>.action.DISCONNECT` or `.action.TOGGLE` to the receiver
- **THEN** the connection does not change

#### Scenario: Automation app while external control is on
- **WHEN** the user turned the setting on and an app sends `<applicationId>.action.CONNECT` with the id of an existing profile while the VPN is off and consent was given
- **THEN** the app selects that profile and connects, as an explicit start; the same broadcast with an unknown id changes nothing

### Requirement: No local DNS port in a VPN
The core SHALL open its local DNS server port only in the proxy-only mode. In VPN mode apps use the tunnel's own DNS server, and a port on loopback would answer any app on the phone, including one kept outside the VPN.

#### Scenario: Another app asks the DNS port
- **WHEN** the VPN runs and an app sends a DNS query to `core_dns_in_port` on 127.0.0.1
- **THEN** nothing answers, and apps inside the VPN still resolve names through the tunnel

### Requirement: VPN and proxy modes
The service SHALL support VPN mode (TUN device capturing device traffic, with per-app allow/bypass lists) and proxy-only mode, selected by the user's service mode setting.

#### Scenario: VPN mode with per-app proxy
- **WHEN** the user enables per-app proxy with an allow list and starts the VPN
- **THEN** only traffic of the listed apps is routed through the tunnel

#### Scenario: No open proxy port in VPN mode
- **WHEN** the VPN starts and the user has not turned the mixed inbound on
- **THEN** the core SHALL NOT listen on a local proxy port, since any app on the phone, including one kept outside the VPN, could connect to it and learn the exit address; the app's own requests go through the tunnel
- **AND** the proxy-only mode SHALL keep the mixed inbound, and an upgrade SHALL turn a mixed inbound without a password off once and keep one with a login and a password on; a backup SHALL NOT carry or change the switch, the login, the password or the service mode
