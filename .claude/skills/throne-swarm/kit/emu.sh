#!/bin/bash
# usage: emu.sh status | serial <avd> | start <avd> | restart <avd>
# Each AVD has its own fixed port, so a serial means the same emulator after every restart. An emulator that
# device_open boots by itself takes the first free port, and that moved verifiers onto each other's devices.
# Restart only an emulator whose lock your swarm holds.
set -uo pipefail
KIT="$(cd "$(dirname "$0")" && pwd)"
. "$KIT/lib.sh"
ADB=$(adb_bin); EMU="${EMULATOR:-$LOCALAPPDATA/Android/Sdk/emulator/emulator.exe}"
MAX_RUNNING=${MAX_EMULATORS:-3}     # all sessions together: each takes 4-5 GB of RAM

port_of() { case "$1" in
  Medium_Phone_2) echo 5554;; Medium_Phone_3) echo 5556;; Medium_Phone_API_37.0) echo 5558;;
  *) echo "";; esac; }

running() { "$ADB" devices | tr -d '\r' | awk '$1 ~ /^emulator-/ {print $1}'; }
avd_of() { "$ADB" -s "$1" emu avd name 2>/dev/null | tr -d '\r' | head -1; }
serial_of() { local s; for s in $(running); do [ "$(avd_of "$s")" = "$1" ] && { echo "$s"; return 0; }; done; return 1; }
booted() { [ "$("$ADB" -s "$1" shell getprop sys.boot_completed 2>/dev/null | tr -d '\r')" = 1 ]; }

case "${1:-}" in
  status)
    TS=$(swarm_home) || exit 1
    for s in $(running); do
      t0=$(date +%s%N); b=$("$ADB" -s "$s" shell getprop sys.boot_completed 2>/dev/null | tr -d '\r'); t1=$(date +%s%N)
      a=$(avd_of "$s"); l=""; [ -d "$TS/shared/devices/$a.lock" ] && l="  held by: $(cat "$TS/shared/devices/$a.lock/owner" 2>/dev/null)"
      echo "$s  $a  booted=${b:-0}  adb=$(( (t1 - t0) / 1000000 ))ms$l"
    done ;;
  serial) serial_of "${2:?avd}" ;;
  start)
    AVD=${2:?avd}
    if s=$(serial_of "$AVD"); then echo "$s"; exit 0; fi
    P=$(port_of "$AVD"); [ -n "$P" ] || { echo "no fixed port for $AVD: add it to port_of in emu.sh" >&2; exit 2; }
    if running | grep -Fxq "emulator-$P"; then
      echo "port $P is taken by another emulator ($(avd_of "emulator-$P")): not starting $AVD" >&2; exit 3; fi
    [ "$(running | wc -l)" -lt "$MAX_RUNNING" ] || { echo "$MAX_RUNNING emulators already run on this host (some may belong to other sessions): not starting one more" >&2; exit 3; }
    nohup "$EMU" -avd "$AVD" -port "$P" -no-window -no-audio -no-boot-anim -no-snapshot-load >/dev/null 2>&1 &
    PID=$!; disown
    for _ in $(seq 1 90); do
      if booted "emulator-$P"; then
        [ "$(avd_of "emulator-$P")" = "$AVD" ] || { echo "emulator-$P booted, but it is not $AVD" >&2; exit 1; }
        sleep 15; echo "emulator-$P"; exit 0
      fi
      kill -0 "$PID" 2>/dev/null || { echo "the emulator process for $AVD exited before it booted" >&2; exit 1; }
      sleep 4
    done
    echo "emulator-$P did not boot in 6 minutes: the host is overloaded, or the AVD is broken" >&2; exit 1 ;;
  restart)
    AVD=${2:?avd}
    if s=$(serial_of "$AVD"); then
      "$ADB" -s "$s" emu kill >/dev/null 2>&1
      for _ in $(seq 1 30); do running | grep -Fxq "$s" || break; sleep 2; done
      if running | grep -Fxq "$s"; then echo "$s ($AVD) did not stop in 60 s: not starting a second copy" >&2; exit 1; fi
      sleep 3
    fi
    exec "$0" start "$AVD" ;;
  *) sed -n 2,5p "$0" >&2; exit 2 ;;
esac
