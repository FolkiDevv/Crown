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
    if [ "$(cat "$L/owner" 2>/dev/null)" = "$O" ]; then
      # Renew inside the reclaim folder: a takeover checks and removes the lock there, so it cannot run in between.
      got=0; for _ in $(seq 1 50); do
        mkdir "$L.reclaim" 2>/dev/null && { got=1; break; }
        [ "$(age_min "$L.reclaim")" -ge 1 ] && rmdir "$L.reclaim" 2>/dev/null      # its holder died inside
        sleep 0.2
      done
      [ "$got" = 1 ] || { echo "busy: a takeover of this lock is in progress, try again" >&2; exit 1; }
      if [ "$(cat "$L/owner" 2>/dev/null)" = "$O" ]; then touch "$L/owner"; rmdir "$L.reclaim" 2>/dev/null; echo "renewed"; exit 0; fi
      rmdir "$L.reclaim" 2>/dev/null
    fi
    # No owner file yet means someone is taking it right now: then the folder's own age counts.
    abandoned() { local r="$L/owner"; [ -e "$r" ] || r="$L"; [ "$(age_min "$r")" -ge 90 ]; }
    if reclaim "$L" abandoned && claim "$L" "$O"; then echo "taken (was abandoned)"; exit 0; fi
    REF="$L/owner"; [ -e "$REF" ] || REF="$L"
    echo "busy: held by $(cat "$L/owner" 2>/dev/null), renewed $(age_min "$REF") min ago" >&2; exit 1 ;;
  drop)
    valid_name "${2:-}" && valid_name "${3:-}" || exit 2
    L="$D/$2.lock"; O=$3
    [ -d "$L" ] || exit 0
    # The owner check and the removal run inside the reclaim folder, like a takeover, so a drop cannot remove a lock
    # that another lane took a moment ago.
    mine() { [ "$(cat "$L/owner" 2>/dev/null)" = "$O" ]; }
    for _ in $(seq 1 50); do
      [ -d "$L" ] || exit 0          # someone removed it while this call waited
      H=$(cat "$L/owner" 2>/dev/null)    # empty: the lock is being removed or taken right now, look again
      if [ -n "$H" ] && [ "$H" != "$O" ]; then echo "not yours: held by $H" >&2; exit 1; fi
      if reclaim "$L" mine; then echo "dropped"; exit 0; fi
      sleep 0.2
    done
    [ -d "$L" ] || exit 0
    echo "busy: a takeover of this lock is in progress, try again" >&2; exit 1 ;;
  show) for L in "$D"/*.lock; do [ -d "$L" ] && echo "$(basename "$L" .lock): $(cat "$L/owner" 2>/dev/null), renewed $(age_min "$L/owner") min ago"; done; exit 0 ;;
  *) sed -n 2,5p "$0" >&2; exit 2 ;;
esac
