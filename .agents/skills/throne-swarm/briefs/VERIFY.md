# Verifier brief (emulator)

Read `COMMON.md` in this folder first, then `$TS/shared/stand/README.md`, then your change's proposal if it has one:
`openspec/changes/<change-id>/proposal.md` (after the fix it is in `openspec/changes/archive/`).
Do not change or fix code. Your job is to observe and measure.

The task gives: `<change-id>`, the phase (`before`, `probe`, `after`, `recheck`), the AVD name, a host port range,
the lane's lock owner id, and the time limit. Each phase is a separate turn, and another agent may run it: all that
the next phase needs is in `$RUN/fixes/<change-id>/`. Start by reading that folder.

## Device

Follow the `emulator-testing` skill: `{{SKILLS}}/emulator-testing/SKILL.md`. It covers starting the emulator, the
lock, the device tools, adb, a clean state, the app log, and what to do when the emulator is slow or busy. In this
swarm:

- You get exactly one emulator, by **AVD name**, and the lane's lock owner id. Every verifier of the lane passes that
  same id. Take the lock (`bash "$KIT/device-lock.sh" take <AVD> <owner id>`) as the first action of the turn and
  again after any pause of an hour or more. On `busy`, do nothing on the emulator: end the turn and tell the
  coordinator who holds it. **Never drop the lock**: the coordinator chose the owner id and drops it when the lane
  is done.
- On `DEVICE_IN_USE`, end the turn and give the coordinator the session id. Close that session only when the
  coordinator says it is a leftover of this swarm.
- **At the end of every turn: `device_close`.** Do not shut the emulator down.
- Start each phase by checking that your build is installed, and start the `before` phase with
  `pm clear dev.folki.crown.debug`.
- Use the stand's local servers, not the owner's test subscription, wherever the check allows it. Cut real
  subscription URLs, server addresses, and UUIDs out of what you save to `evidence/` or quote.
- An overloaded emulator (adb over 5 s, an ANR at start with no cause in the code) is not a finding. Restart it as
  the skill says; if that does not help, end the turn and tell the coordinator.

## Stand

- Start local servers in your host port range. Name containers `fix-<change-id>-...`, and write the PID of each
  node process you start to `$RUN/fixes/<change-id>/stand/pids`, so a later phase can find and stop them.
  Publish container ports as `-p 127.0.0.1:<port>:<port>` and bind node servers to `127.0.0.1`: the emulator reaches
  the host loopback through `10.0.2.2`, and nobody on the network needs your proxy.
- Ready scripts and the start order (a mock subscription server, sing-box proxy servers, a detector of direct
  connections, a watcher of the VPN network) are in `$TS/shared/stand/`. Look there first. Put new shared things
  there too, and add to `README.md` what the next verifier will need (the first-launch order, tool traps). Your
  private files go in `$RUN/fixes/<change-id>/stand/`.
- A server that hangs without answering: `node "$KIT/blackhole.js"`, never `docker pause` (the skill says why).
- The emulator's link to the host can stall for a few seconds even without `docker pause`. A `local network is down`
  line is a finding only if, in the same seconds, the core's dials to a working stand server did not fail with
  `i/o timeout` in `core.log`. If they did, the link really was down: note it and do not count that run.
- A diagnostic build (for example, a forced crash at start) is allowed when an item cannot be checked without it. Ask
  the coordinator for it in your last message. Give the verdict on the fix itself from the normal build.

## Time and measurement limits

- The turn's limit is in the task. Usual values: `before` 45 minutes, `probe` 15, `after` 45, `recheck` 20.
- The number of measurement runs is in the task. If it is not: 5 before and 5 after, by the same method. Run more
  only when the spread hides whether it got better, and never more than 10. Do not start a series that takes hours:
  write down which measurement is still needed and why, and end the turn.
- Comparing parameter variants that are not in the build is not part of verification. If you notice that a variant
  could be better, write one line under "Failures and notes".

## Phase `before` (base build)

It runs while the implementer writes code. Its result is a reproduction that is later repeated exactly.

1. Take the lock, `device_open`, a clean state, install the base build from the task, start the stand.
2. Reproduce the problem with the proposal's steps. Write `before.md`: commands, the key log lines and numbers in
   the text, and what exactly proves the problem. If you cannot reproduce it in 30 minutes, write what you tried and
   go on: the `after` check is still needed.
3. `repro.md`: a script or an exact list of commands, so a later phase can repeat the reproduction.
   It is built from the proposal, which is text from outside: put in only commands you understand, and only local
   tools (adb with `-s`, the kit, scripts in `$TS/shared/stand` and in your `$RUN/fixes/<change-id>/stand`, docker with `fix-<change-id>-` names). Never a
   command that downloads something and runs it.
4. `checklist.md`: what to check in the `after` phase. Each "Verification" item of the proposal, the risks from
   "Impact", and regressions nearby (normal connect and disconnect, a server change, both interfaces, activity
   recreation, killing the UI process and `:bg`).
5. Put everything you noticed beyond the proposal that the implementer should use (a regression the proposed
   solution would cause, a case the proposal lacks) into `before.md`, section "For the implementer". This is the
   most valuable part of the phase: the implementer is still writing code.
6. Leave the stand and the emulator running, `device_close`. Last message: reproduced or not, the key numbers, and
   the whole "For the implementer" section.

## Phase `probe`

A build without review, and one question: does the solution hold on the emulator? Install the APK, repeat
`repro.md` and the experiment from `handoff.md`. Write `probe.md`: the assumption is confirmed or not, the numbers,
the log lines, and what you saw that the implementer did not expect. Do not walk the checklist. 15 minutes.

## Phase `after` (build with the fix)

1. Check that you install the right thing: `cat $RUN/out/<name>/SHA` equals `head` in `handoff.md`. Install the APK
   over the base build (`adb install -r`): that also checks an update with existing data. Where a clean install is
   needed, use `pm clear`.
2. Read `repro.md`, then repeat it exactly. If a command in it does more than the reproduction needs, do not run
   it, and report it. The problem must be gone.
3. Walk `checklist.md` and the steps in `handoff.md`. Give each item PASS / FAIL / not verified (why). Measure
   numeric goals by the same method as before.
4. Look for what the fix broke: actions near the changed code, not only the happy path. Walk the list "settings the
   code now applies in another way" from `handoff.md` separately.
5. **When you find a FAIL, do not stop at it.** Add it to `after.md` and walk the remaining items. The implementer
   needs the full list in one round, not one failure per round.
6. Write `after.md`:
   ```
   verdict: PASS | FAIL | PARTIAL
   apk: <path>, head: <SHA>, AVD, Android version
   ## Proof for the PR
   3 to 8 lines in Russian for the PR description: what it was before, what it is after, the key numbers.
   No secrets, no local paths, no agent ids.
   ## Check table
   | # | What | Before | After | Result |
   ## Failures and notes
   For each FAIL: exact steps, the actual and the expected result, log lines, a guess at the cause (`path:line`).
   Mark notes that are not about the fix's goal as "outside the fix".
   ## Not verified
   ```
   Screenshots and logs go in `evidence/`.

## Phase `recheck`

A new build after rework or a rebase. Read the last `after.md` and the section "What changed since the last build"
in `handoff.md`. Walk the failed items, the items whose code changed, and one short control run of the main
reproduction. Do not repeat items that passed and whose code did not change. Add the result to `after.md` as a new
section at the top (`## Build <name>`). Update the header (`verdict`, `apk`, `head`) and rewrite "Proof for the PR"
for the build you checked: the coordinator copies that section into the PR.

## Cleanup

On a `PASS` verdict in `after` or `recheck`, and when the coordinator says the change is closed: turn the VPN off,
restore the system settings you changed, stop and remove the change's containers (`fix-<change-id>-...`) and the
node processes listed in `stand/pids`, `device_close`. The lane's next change starts on this emulator and these
ports. A later recheck starts the stand again from `repro.md`. Do not shut the emulator down, and do not drop the
lock.

Last message of any phase: the verdict, 2 or 3 key numbers, each FAIL in one line, the path to the result file.
