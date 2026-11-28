#!/bin/bash
# usage: health.sh <run-dir>
# One screen for the coordinator, at every wake: who is silent, what holds the build queue, how loaded the host is.
# Lines that need an action start with "!!".
set -uo pipefail
KIT="$(cd "$(dirname "$0")" && pwd)"
. "$KIT/lib.sh"
RUN=${1:?run-dir}; TS=$(swarm_home) || exit 1
STALL=${STALL_MIN:-40}
echo "now $(date +%H:%M)"

echo "-- fixes (last file written)"
for d in "$RUN"/fixes/*/; do
  [ -d "$d" ] || continue
  f=$(find "$d" -type f -printf '%T@ %P\n' 2>/dev/null | sort -n | tail -1 | cut -d' ' -f2-)
  [ -n "$f" ] || { echo "   $(basename "$d"): nothing written yet"; continue; }
  a=$(age_min "$d$f"); m="  "; [ "$a" -ge "$STALL" ] && m="!!"
  echo "$m $(basename "$d"): $a min ago  $f"
done

echo "-- builds"
if B=$(docker ps --filter name=throne-build- --format '{{.Names}} {{.Status}}' 2>/dev/null); then DOCKER_OK=1; else DOCKER_OK=0; B=""; echo "!! docker does not answer: build state unknown"; fi
[ -n "$B" ] && echo "   $B"
if [ -d "$TS/shared/build.lock" ]; then
  o=$(cat "$TS/shared/build.lock/owner" 2>/dev/null)
  if [ "$DOCKER_OK" = 1 ] && [ -z "$B" ] && [ "$(age_min "$TS/shared/build.lock")" -ge 2 ]; then echo "!! build lock without a build container ($o): the next build removes it by itself"
  else echo "   lock: $o"; fi
fi
ls -t "$RUN"/out/*.log 2>/dev/null | head -4 | while read -r l; do
  echo "   $(age_min "$l") min ago  $(basename "$l")  $(grep -oE 'BUILD (SUCCESSFUL|FAILED|TIMEOUT)' "$l" | tail -1)"
done

echo "-- emulators"
E=$(bash "$KIT/emu.sh" status); [ -n "$E" ] && echo "$E" | sed 's/^/   /'
echo "$E" | awk '{ for (i = 1; i <= NF; i++) if ($i ~ /^adb=/) { v = $i; gsub(/[^0-9]/, "", v); if ($i == "adb=timeout" || v + 0 > 5000) print "!! " $1 " answers adb in " (v == "" ? "over 10000" : v) " ms: degraded. If your swarm holds it, cold restart it (emu.sh restart). If not, tell its session" } }'
n=$(echo "$E" | grep -c '^emulator-'); [ "$n" -gt 3 ] && echo "!! $n emulators run on this host: more than 3 starve each other and Docker"

echo "-- host"
ram=$(powershell.exe -NoProfile -Command "[math]::Round((Get-CimInstance Win32_OperatingSystem).FreePhysicalMemory/1MB,1)" 2>/dev/null | tr -d '\r')
m="  "; [ "${ram%%[.,]*}" -lt 4 ] 2>/dev/null && m="!!"
echo "$m free RAM: ${ram:-?} GB (under 4: stop an emulator before starting anything)"
for p in "$TS" "${TEMP:-/tmp}"; do
  g=$(df -BG --output=avail "$p" 2>/dev/null | tail -1 | tr -dc 0-9); m="  "; [ "${g:-99}" -lt 20 ] && m="!!"
  echo "$m free disk at $(winpath "$p"): ${g:-?} GB (under 20: delete old builds; a full disk hangs adb and the emulators)"
done
echo "   run folder: $(du -sh "$RUN" 2>/dev/null | cut -f1)"
