#!/bin/bash
# usage: device-lock.sh take <avd> <owner> | drop <avd> <owner> | show
# The owner record of an emulator, for every session on this machine. Take it before the first action on the device,
# take it again at the start of each turn (that renews it), drop it when the fix is closed or handed back.
# A lock that nobody renewed for 90 minutes is abandoned and can be taken.
set -uo pipefail
KIT="$(cd "$(dirname "$0")" && pwd)"
. "$KIT/lib.sh"
D="$(swarm_home)/shared/devices"; mkdir -p "$D"
case "${1:-}" in
  take)
    L="$D/${2:?avd}.lock"; O=${3:?owner}
    if mkdir "$L" 2>/dev/null; then echo "$O" > "$L/owner"; echo "taken"; exit 0; fi
    if [ "$(cat "$L/owner" 2>/dev/null)" = "$O" ]; then touch "$L" "$L/owner"; echo "renewed"; exit 0; fi
    if [ "$(age_min "$L/owner")" -ge 90 ]; then echo "$O" > "$L/owner"; touch "$L"; echo "taken (was abandoned)"; exit 0; fi
    echo "busy: held by $(cat "$L/owner" 2>/dev/null), renewed $(age_min "$L/owner") min ago" >&2; exit 1 ;;
  drop)
    L="$D/${2:?avd}.lock"; O=${3:?owner}
    [ -d "$L" ] || exit 0
    [ "$(cat "$L/owner" 2>/dev/null)" = "$O" ] || { echo "not yours: held by $(cat "$L/owner" 2>/dev/null)" >&2; exit 1; }
    rm -rf "$L"; echo "dropped" ;;
  show) for L in "$D"/*.lock; do [ -d "$L" ] && echo "$(basename "$L" .lock): $(cat "$L/owner" 2>/dev/null), renewed $(age_min "$L/owner") min ago"; done; exit 0 ;;
  *) sed -n 2,5p "$0" >&2; exit 2 ;;
esac
