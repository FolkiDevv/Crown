#!/bin/bash
# usage: device-lock.sh take <avd> <owner> | drop <avd> <owner> | show
# The owner record of an emulator, for every session on this machine. The owner is the lane, not one agent: every
# verifier of a lane passes the same owner. Take it at the start of each turn (that renews it). The coordinator
# drops it when the lane is done. A lock that nobody renewed for 90 minutes is abandoned and can be taken.
set -uo pipefail
KIT="$(cd "$(dirname "$0")" && pwd)"
. "$KIT/lib.sh"
TS=$(swarm_home) || exit 1
D="$TS/shared/devices"; mkdir -p "$D" || exit 1
claim() { mkdir "$1" 2>/dev/null && echo "$2" > "$1/owner"; }
case "${1:-}" in
  take)
    valid_name "${2:-}" && valid_name "${3:-}" || exit 2
    L="$D/$2.lock"; O=$3
    if claim "$L" "$O"; then echo "taken"; exit 0; fi
    if [ "$(cat "$L/owner" 2>/dev/null)" = "$O" ]; then touch "$L/owner"; echo "renewed"; exit 0; fi
    # No owner file yet means someone is taking it right now: then the folder's own age counts.
    abandoned() { local r="$L/owner"; [ -e "$r" ] || r="$L"; [ "$(age_min "$r")" -ge 90 ]; }
    if reclaim "$L" abandoned && claim "$L" "$O"; then echo "taken (was abandoned)"; exit 0; fi
    REF="$L/owner"; [ -e "$REF" ] || REF="$L"
    echo "busy: held by $(cat "$L/owner" 2>/dev/null), renewed $(age_min "$REF") min ago" >&2; exit 1 ;;
  drop)
    valid_name "${2:-}" && valid_name "${3:-}" || exit 2
    L="$D/$2.lock"; O=$3
    [ -d "$L" ] || exit 0
    [ "$(cat "$L/owner" 2>/dev/null)" = "$O" ] || { echo "not yours: held by $(cat "$L/owner" 2>/dev/null)" >&2; exit 1; }
    rm -rf "$L"; echo "dropped" ;;
  show) for L in "$D"/*.lock; do [ -d "$L" ] && echo "$(basename "$L" .lock): $(cat "$L/owner" 2>/dev/null), renewed $(age_min "$L/owner") min ago"; done; exit 0 ;;
  *) sed -n 2,5p "$0" >&2; exit 2 ;;
esac
