#!/bin/bash
# Shared helpers for the throne-swarm kit. Source it: . "$(dirname "$0")/lib.sh"

# Main checkout of the Crown repo. Worktrees share its objects, so a commit made in any worktree is visible there.
crown_repo() {
  if [ -n "${CROWN_REPO:-}" ]; then echo "$CROWN_REPO"; return 0; fi
  local c
  c=$(git rev-parse --path-format=absolute --git-common-dir 2>/dev/null) || {
    echo "run this inside a Crown worktree, or set CROWN_REPO to the main checkout" >&2; return 1; }
  dirname "$c"
}

# Durable folder shared by every swarm and every session on this machine: locks, base builds, stand notes, runs.
# It is not a scratchpad: a reboot must not clear it. Default: next to the main checkout.
swarm_home() {
  if [ -n "${THRONE_SWARM_HOME:-}" ]; then echo "$THRONE_SWARM_HOME"; return 0; fi
  local r; r=$(crown_repo) || return 1
  echo "$(dirname "$r")/.crown-swarm"
}

adb_bin() { echo "${ADB:-$LOCALAPPDATA/Android/Sdk/platform-tools/adb.exe}"; }

# Path form Docker Desktop and Windows tools accept (D:/...), also when given /d/...
winpath() { cygpath -m "$1" 2>/dev/null || echo "$1"; }

# Age of a file or folder in whole minutes.
# A missing path is 0 minutes old: "not there" must never read as "very old".
age_min() { local t; t=$(stat -c %Y "$1" 2>/dev/null) || { echo 0; return 0; }; echo $(( ( $(date +%s) - t ) / 60 )); }

# Names become file and folder names: letters, digits, dot, dash, underscore only.
valid_name() {
  case "$1" in ""|.|..|*[!A-Za-z0-9._-]*) echo "bad name: '$1' (allowed: letters, digits, . _ -)" >&2; return 1;; esac
}

# Remove a lock folder that its owner left behind. Reclaimers go one at a time through a second folder, and the
# check runs again inside it, so two of them cannot both remove the lock, and a lock taken a moment ago is never
# removed. usage: reclaim <lock dir> <command that succeeds when the lock is stale>. Succeeds when it removed it.
reclaim() {
  local L=$1 M="$1.reclaim" rc=1; shift
  if ! mkdir "$M" 2>/dev/null; then
    [ "$(age_min "$M")" -ge 1 ] && rmdir "$M" 2>/dev/null      # its holder died inside: let the next call in
    return 1
  fi
  if [ -d "$L" ] && "$@"; then rm -rf "$L" && rc=0; fi
  rmdir "$M" 2>/dev/null
  return $rc
}
