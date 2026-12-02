#!/bin/bash
# usage: run-build.sh <out-dir> <ref> <name> [gradle tasks...]
# Builds a COMMITTED ref of the Crown repo in the throne-builder Docker image. Run it in the foreground from inside
# the worktree that holds the commit (Bash timeout 600000). The container owns the result: if the tool call times
# out or is killed after the build started, the build goes on and still writes its log and SHA file. Then read
# <out-dir>/<name>.log for "BUILD SUCCESSFUL|FAILED" and call it done only when <out-dir>/<name>/SHA exists. If the
# log still says QUEUED and no throne-build-<name>- container runs, the build never started: run it again.
#   APK:  <out-dir>/<name>/apk/oss/debug/Crown-*-x86_64-debug.apk     tests: <out-dir>/<name>/tests/
#   log:  <out-dir>/<name>.log                                        built commit: <out-dir>/<name>/SHA
# Default tasks: app:testOssDebugUnitTest app:assembleOssDebug. Never put a debug and a release assemble in one call
# (both KSP tasks write app/schemas). Release: a separate call with app:assembleOssRelease.
set -euo pipefail
KIT="$(cd "$(dirname "$0")" && pwd)"
. "$KIT/lib.sh"
[ $# -ge 3 ] || { sed -n 2,10p "$0" >&2; exit 2; }
OUT=$1; REF=$2; NAME=$3; shift 3
valid_name "$NAME" || exit 2
TASKS="${*:-app:testOssDebugUnitTest app:assembleOssDebug}"
REPO=$(crown_repo); TS=$(swarm_home)
mkdir -p "$OUT" "$TS/shared"
OUT=$(cd "$OUT" && pwd)

# Resolve the ref HERE, in the caller's worktree. "HEAD" or a branch name means something else inside the container's
# clone of the main checkout, and that built the wrong commit before.
SHA=$(git rev-parse --verify --quiet --end-of-options "$REF^{commit}") || { echo "not a commit in this worktree: $REF" >&2; exit 2; }
if [ "$(git rev-parse HEAD)" = "$SHA" ] && [ -n "$(git status --porcelain --untracked-files=no)" ]; then
  echo "warning: uncommitted changes in this worktree are NOT in the build (only commit $SHA is)" >&2
fi

# One build at a time on this machine, for every session: builds share the Gradle cache volume.
# The lock is stale when no build container runs and it is older than 2 minutes (its owner died before starting one).
# Until the container starts, the log says QUEUED. If this script is killed while it waits for the lock, nothing was
# started, and the QUEUED log is how the caller can tell.
rm -f "$OUT/$NAME/SHA"; echo "QUEUED: waiting for the build lock, the build has not started" > "$OUT/$NAME.log"
# A docker error is not "no build runs".
stale_build_lock() { local b; b=$(docker ps --filter name=throne-build- --format '{{.Names}}') && [ -z "$b" ] && [ "$(age_min "$LOCK")" -ge 2 ]; }
LOCK="$TS/shared/build.lock"; CNAME="throne-build-$NAME-$$"; TOKEN="$NAME $SHA $$ $(date +%H:%M:%S)"
while ! mkdir "$LOCK" 2>/dev/null; do
  if reclaim "$LOCK" stale_build_lock; then echo "removed a stale build lock"; continue; fi
  echo "waiting for the build lock ($(cat "$LOCK/owner" 2>/dev/null))"; sleep 20
done
echo "$TOKEN" > "$LOCK/owner"
# Release the lock only if it is still ours and our container is gone. If this script dies while the container
# builds, the lock stays, and the stale check above removes it after the container ends.
# The check and the removal run inside `reclaim`, like a stale-lock takeover, so this cannot remove a lock that a
# waiter took after ours was reclaimed.
ours_and_done() {
  [ "$(cat "$LOCK/owner" 2>/dev/null)" = "$TOKEN" ] || return 1
  local q; q=$(docker ps -q --filter "name=$CNAME" 2>/dev/null) || return 1     # docker did not answer: keep the lock
  [ -z "$q" ]
}
unlock() {
  local i
  for i in 1 2 3 4 5 6 7 8 9 10; do
    ours_and_done || return 0
    reclaim "$LOCK" ours_and_done && return 0
    sleep 0.3
  done
  return 0
}
trap unlock EXIT
docker ps -aq --filter name=throne-build- --filter status=exited | xargs -r docker rm >/dev/null 2>&1 || true

# The signing key goes only into a release build: a debug build and its tests have no use for it.
SIGN=()
case " $TASKS " in *Release*)
  if [ -s "$TS/shared/signing/keystore.b64" ] && [ -s "$TS/shared/signing/pass" ]; then
    SIGN=(-e "SIGNING_KEYSTORE_B64=$(cat "$TS/shared/signing/keystore.b64")"
          -e "SIGNING_STORE_PASSWORD=$(cat "$TS/shared/signing/pass")" -e "SIGNING_KEY_ALIAS=swarm")
  fi ;;
esac

# Extra build values for a local stand (KEY=VALUE lines, e.g. the telemetry address): BUILD_ENV_FILE=<file>.
# Without it the build gets none of them, like a CI build with no secrets set.
EXTRA=()
if [ -n "${BUILD_ENV_FILE:-}" ]; then
  [ -s "$BUILD_ENV_FILE" ] || { echo "BUILD_ENV_FILE is missing or empty: $BUILD_ENV_FILE" >&2; exit 2; }
  EXTRA=(--env-file "$(winpath "$BUILD_ENV_FILE")")
fi

# Inside the container: a 45-minute limit, the log, and the SHA file. Nothing here depends on the host script.
INNER='timeout -k 30 2700 bash /build.sh "$1" "$2" > "/out/$2.log" 2>&1; rc=$?
[ "$rc" = 124 ] && echo "BUILD TIMEOUT: stopped after 45 minutes (a hung test?)" >> "/out/$2.log"
if [ "$rc" = 0 ]; then { echo "$1" > "/out/$2/SHA"; } 2>> "/out/$2.log" || { rm -f "/out/$2/SHA"; rc=1; }; fi; exit "$rc"'
MSYS_NO_PATHCONV=1 docker run -d --name "$CNAME" \
  -v "$(winpath "$REPO"):/src:ro" -v "$(winpath "$OUT"):/out" -v "$(winpath "$KIT/build.sh"):/build.sh:ro" \
  -v throne-cache:/cache -v throne-gradle:/root/.gradle -v throne-gomod:/root/go/pkg/mod -v throne-android:/root/.android \
  -e TASKS="$TASKS" -e GRADLE_OPTS="-Dorg.gradle.workers.max=8" "${SIGN[@]}" "${EXTRA[@]}" \
  --entrypoint bash throne-builder -c "$INNER" build "$SHA" "$NAME" >/dev/null
RC=$(docker wait "$CNAME" | tr -d '\r')
docker rm "$CNAME" >/dev/null 2>&1 || true
tail -n 25 "$OUT/$NAME.log" 2>/dev/null || true

if [ "$RC" = 0 ]; then
  # Disk: the emulators use only the x86_64 APK, and of a change's numbered builds <id>-<n> only the two newest stay.
  find "$OUT/$NAME" \( -name "*arm64-v8a*.apk" -o -name "*armeabi-v7a*.apk" \) -delete 2>/dev/null || true
  case "$NAME" in
    develop-*) ;;                                   # base builds are kept
    *-[0-9]*) PFX="${NAME%-*}"
      for d in "$OUT/$PFX"-*; do
        [ -d "$d" ] || continue; n="${d##*/}"; n="${n#"$PFX"-}"
        case "$n" in ""|*[!0-9]*) continue;; esac     # only <PFX>-<digits>, not <PFX>-2-1 of another change
        echo "$n $d"
      done | sort -n | head -n -2 | cut -d" " -f2- | while read -r d; do
        [ "$d" = "$OUT/$NAME" ] || rm -rf "$d" "$d.log"
      done ;;
  esac
  echo "BUILT $SHA -> $OUT/$NAME"
fi
exit "$RC"
