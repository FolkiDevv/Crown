# Spec Delta

## MODIFIED Requirements

### Requirement: Log export and sharing
The user SHALL be able to export the full log to a file and share it via the system share sheet, including core logs from the current and previous sessions as available.

When the build sets a telemetry backend address and the device has an own subscription (`telemetry` capability), the log viewer SHALL also offer «Send to support», which sends the log as one log package to the telemetry backend over the telemetry route and shows the short log number it returns, or «Will send when online» when it cannot be sent now. Without an own subscription or without a backend address the log viewer SHALL offer no such action. «Share» and «Save» SHALL remain in both cases; a pprof snapshot SHALL only ever be shared.

#### Scenario: Export a log file
- **WHEN** the user taps export in the log viewer
- **THEN** a log file is created and offered for sharing

#### Scenario: Send a log to support
- **GIVEN** the build sets a telemetry backend address and the device has an own subscription
- **WHEN** the user picks «Send to support» in the log viewer
- **THEN** the redacted log package is sent to the telemetry backend and the user sees its short number

#### Scenario: No own subscription
- **WHEN** the device has only foreign subscriptions
- **THEN** the log viewer offers only «Share» and «Save», and nothing is sent to the telemetry backend

### Requirement: Crash and error reporting path
Unexpected service errors SHALL be captured with stack traces in the log so the user can include them in exported diagnostics. No data SHALL be sent off-device automatically, except telemetry: when the build sets a telemetry backend address and the device has an own subscription, structured events (crashes without exception messages, process deaths, connection health, settings snapshot and the other events of the `telemetry` capability) are sent automatically and without a toggle (`docs/adr/0001-telemetry-without-toggle-for-own-subscription.md`). Raw logs SHALL still leave the device only by an explicit user action or by a remote change «send log».

An uncaught exception in any process of the app (the app's process, the service processes `:bg` and `:watch`) MUST end that process: after logging it and writing a small marker file (process, time, exception class, the `id` of the telemetry `crash` event; no database access), the handler SHALL pass the exception to Android's own handler, which records the crash and kills the process. A crashed process MUST NOT start an activity and the user's task MUST NOT be cleared. The report SHALL be offered later: a crash of a service process (`:bg`, the restore watchdog `:watch`) by a notification («VPN service stopped because of an error» for `:bg`) whose tap shares the redacted log, posted by the next `:bg` or the next opening of either interface; a crash of the app's process by a dialog «Send log» when either interface opens next (it stays until answered, also across a recreated activity). With an own subscription and a backend address, «Send» in that dialog and notification SHALL send the log package to the telemetry backend with the reason `crash` and the crash `id` instead of opening the share sheet. The process that reads the system's exit records SHALL also offer the report after a `crash` of `:bg` that happened while the VPN was on. A crash of the app's process within 60 seconds of the previous one MUST NOT open the dialog; it gets the notification instead, so a report that crashes cannot loop. When the connection restore reports the lost connection while the crash notification is shown or a service process's crash is not reported yet, one notification SHALL carry both actions. A crash while the log is being shared leaves no marker. A report MUST NOT be taken unseen: while notifications are off for the app (the Android 13+ permission not granted, or the warnings channel off) no notification takes the marker, and the next opening of either interface asks about the crash instead — about a repeated crash of the app only once its 60 seconds have passed.

#### Scenario: Service error captured
- **WHEN** the connection service hits an unexpected error on a device without an own subscription
- **THEN** the error and stack trace appear in the log and no data is transmitted automatically

#### Scenario: Crash event with an own subscription
- **GIVEN** the build sets a telemetry backend address and the device has an own subscription
- **WHEN** the app's process crashes with an exception whose message contains a URL
- **THEN** a `crash` event with the exception class and frames, but without the message, is queued for the telemetry backend; the log itself is not sent until the user taps «Send»

#### Scenario: Crash of the service process in the background
- **WHEN** the main thread of `:bg` throws an uncaught exception while no window of the app is visible
- **THEN** the process ends, no activity is started, and the next service process posts the notification «VPN service stopped because of an error», whose tap opens the log share (or, with an own subscription, sends the log package)

#### Scenario: Crash of the app process
- **WHEN** the app's process crashes and the user opens either interface afterwards
- **THEN** the interface works and asks whether to send the log; the question is not shown again once answered

#### Scenario: Crash on every opening
- **WHEN** the app's process crashes again within 60 seconds of its previous crash
- **THEN** the app is not restarted by itself and the next opening shows no dialog, only the notification
