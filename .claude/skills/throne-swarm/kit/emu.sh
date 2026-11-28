#!/bin/bash
# usage: emu.sh status | serial <avd> | start <avd> | restart <avd>
# Each AVD has its own fixed port, so a serial means the same emulator after every restart. An emulator that
# device_open boots by itself takes the first free port, and that moved verifiers onto each other's devices.
# Restart only an emulator whose lock your swarm holds. `start` and `restart` can take 6 minutes: Bash timeout 400000.
set -uo pipefail
KIT="$(cd "$(dirname "$0")" && pwd)"
. "$KIT/lib.sh"
ADB=$(adb_bin); EMU="${EMULATOR:-$LOCALAPPDATA/Android/Sdk/emulator/emulator.exe}"
MAX_RUNNING=${MAX_EMULATORS:-3}     # all sessions together: each takes 4-5 GB of RAM
A() { timeout 10 "$ADB" "$@"; }     # a frozen emulator keeps adb waiting forever

port_of() { case "$1" in
  Medium_Phone_2) echo 5554;; Medium_Phone_3) echo 5556;; Medium_Phone_API_37.0) echo 5558;;
  *) echo "";; esac; }

running() { A devices | tr -d '\r' | awk '$1 ~ /^emulator-/ {print $1}'; }
avd_of() { A -s "$1" emu avd name 2>/dev/null | tr -d '\r' | head -1; }
serial_of() { local s; for s in $(running); do [ "$(avd_of "$s")" = "$1" ] && { echo "$s"; return 0; }; done; return 1; }
booted() { [ "$(A -s "$1" shell getprop sys.boot_completed 2>/dev/null | tr -d '\r')" = 1 ]; }
wait_boot() { # <serial> <avd> [pid of a just-started emulator]
  local end=$((SECONDS + 360))
  while [ "$SECONDS" -lt "$end" ]; do
    if booted "$1"; then
      [ "$(avd_of "$1")" = "$2" ] || { echo "$1 booted, but it is not $2" >&2; return 1; }
      return 0
    fi
    [ -z "${3:-}" ] || kill -0 "$3" 2>/dev/null || { echo "the emulator process for $2 exited before it booted" >&2; return 1; }
    sleep 4
  done
  echo "$1 did not boot in 6 minutes: the host is overloaded, or the AVD is broken" >&2; return 1
}

case "${1:-}" in
  status)
    TS=$(swarm_home) || exit 1
    for s in $(running); do
      t0=$(date +%s%N)
      b=$(A -s "$s" shell getprop sys.boot_completed 2>/dev/null); rc=$?
      # 124 is the 10 s limit: a frozen emulator. Any other failure is an emulator that is offline, still booting.
      case "$rc" in 0) ms="$(( ($(date +%s%N) - t0) / 1000000 ))ms";; 124) ms=timeout;; *) ms=offline;; esac
      b=${b//$'\r'/}; a=$(avd_of "$s"); l=""
      [ -n "$a" ] && [ -d "$TS/shared/devices/$a.lock" ] && l="  held by: $(cat "$TS/shared/devices/$a.lock/owner" 2>/dev/null)"
      echo "$s  ${a:-?}  booted=${b:-0}  adb=$ms$l"
    done ;;
  serial) serial_of "${2:?avd}" ;;
  start)
    AVD=${2:?avd}
    if s=$(serial_of "$AVD"); then wait_boot "$s" "$AVD" || exit 1; echo "$s"; exit 0; fi
    P=$(port_of "$AVD"); [ -n "$P" ] || { echo "no fixed port for $AVD: add it to port_of in emu.sh" >&2; exit 2; }
    if running | grep -Fxq "emulator-$P"; then
      echo "port $P is taken by another emulator ($(avd_of "emulator-$P")): not starting $AVD" >&2; exit 3; fi
    # The count check and the launch are one step for the whole host, or two parallel starts both pass the check.
    TS=$(swarm_home) || exit 1; SL="$TS/shared/emu-start.lock"; mkdir -p "$TS/shared"
    old_start() { [ "$(age_min "$SL")" -ge 10 ]; }
    until mkdir "$SL" 2>/dev/null; do reclaim "$SL" old_start || sleep 5; done
    trap 'rmdir "$SL" 2>/dev/null' EXIT; trap 'exit 1' INT TERM
    # Another start of the same AVD may have finished while this one waited for the lock.
    if s=$(serial_of "$AVD"); then wait_boot "$s" "$AVD" || exit 1; echo "$s"; exit 0; fi
    if running | grep -Fxq "emulator-$P"; then echo "port $P is taken by another emulator: not starting $AVD" >&2; exit 3; fi
    [ "$(running | wc -l)" -lt "$MAX_RUNNING" ] || { echo "$MAX_RUNNING emulators already run on this host (some may belong to other sessions): not starting one more" >&2; exit 3; }
    nohup "$EMU" -avd "$AVD" -port "$P" -no-window -no-audio -no-boot-anim -no-snapshot-load >/dev/null 2>&1 &
    PID=$!; disown
    wait_boot "emulator-$P" "$AVD" "$PID" || exit 1
    sleep 15; echo "emulator-$P" ;;
  restart)
    AVD=${2:?avd}; P=$(port_of "$AVD")
    s=$(serial_of "$AVD") || s=""
    # An emulator on this AVD's port that does not answer with its name may be someone else's: never kill it.
    if [ -z "$s" ] && [ -n "$P" ] && running | grep -Fxq "emulator-$P"; then
      echo "emulator-$P is not known to be $AVD (it says: '$(avd_of "emulator-$P")'): not touching it. If it is yours and frozen, tell the user" >&2; exit 3
    fi
    if [ -n "$s" ]; then
      A -s "$s" emu kill >/dev/null 2>&1
      for _ in $(seq 1 30); do running | grep -Fxq "$s" || break; sleep 2; done
      if running | grep -Fxq "$s"; then echo "$s ($AVD) did not stop in 60 s: not starting a second copy" >&2; exit 1; fi
      sleep 3
    fi
    exec "$0" start "$AVD" ;;
  *) sed -n 2,5p "$0" >&2; exit 2 ;;
esac
