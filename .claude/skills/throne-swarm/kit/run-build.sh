#!/bin/bash
# usage: run-build.sh <out-dir> <ref> <name> [gradle tasks...]
# Builds a COMMITTED ref of the Crown repo in the throne-builder Docker image. Run it in the foreground from inside
# the worktree that holds the commit (Bash timeout 600000). If the tool call times out, the build goes on: read
# <out-dir>/<name>.log for "BUILD SUCCESSFUL|FAILED" and call it done only then.
#   APK:  <out-dir>/<name>/apk/oss/debug/Crown-*-x86_64-debug.apk     tests: <out-dir>/<name>/tests/
#   log:  <out-dir>/<name>.log                                        built commit: <out-dir>/<name>/SHA
# Default tasks: app:testOssDebugUnitTest app:assembleOssDebug. Never put a debug and a release assemble in one call
# (both KSP tasks write app/schemas). Release: a separate call with app:assembleOssRelease.
set -euo pipefail
KIT="$(cd "$(dirname "$0")" && pwd)"
. "$KIT/lib.sh"
[ $# -ge 3 ] || { sed -n 2,9p "$0" >&2; exit 2; }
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
LOCK="$TS/shared/build.lock"
while ! mkdir "$LOCK" 2>/dev/null; do
  # A docker error is not "no build runs". Two waiters must not both remove the lock: only the one whose mv wins does.
  if B=$(docker ps --filter name=throne-build- --format '{{.Names}}') && [ -z "$B" ] && [ "$(age_min "$LOCK")" -ge 2 ] \
     && mv "$LOCK" "$LOCK.stale.$$" 2>/dev/null; then
    echo "removed a stale build lock ($(cat "$LOCK.stale.$$/owner" 2>/dev/null))"; rm -rf "$LOCK.stale.$$"; continue
  fi
  echo "waiting for the build lock ($(cat "$LOCK/owner" 2>/dev/null))"; sleep 20
done
echo "$NAME $SHA $(date +%H:%M)" > "$LOCK/owner"
trap 'rm -rf "$LOCK"' EXIT

# The signing key goes only into a release build: a debug build and its tests have no use for it.
SIGN=()
case " $TASKS " in *Release*)
  if [ -s "$TS/shared/signing/keystore.b64" ] && [ -s "$TS/shared/signing/pass" ]; then
    SIGN=(-e "SIGNING_KEYSTORE_B64=$(cat "$TS/shared/signing/keystore.b64")"
          -e "SIGNING_STORE_PASSWORD=$(cat "$TS/shared/signing/pass")" -e "SIGNING_KEY_ALIAS=swarm")
  fi ;;
esac

# The 45-minute limit runs INSIDE the container. A watchdog process on the host kept the tool call open after the
# build had ended, and a cleanup command that does not exist here left the lock behind.
set +e
MSYS_NO_PATHCONV=1 docker run --rm --name "throne-build-$NAME-$$" \
  -v "$(winpath "$REPO"):/src:ro" -v "$(winpath "$OUT"):/out" -v "$(winpath "$KIT/build.sh"):/build.sh:ro" \
  -v throne-cache:/cache -v throne-gradle:/root/.gradle -v throne-gomod:/root/go/pkg/mod -v throne-android:/root/.android \
  -e TASKS="$TASKS" -e GRADLE_OPTS="-Dorg.gradle.workers.max=8" "${SIGN[@]}" \
  --entrypoint timeout throne-builder -k 30 2700 bash /build.sh "$SHA" "$NAME" 2>&1 | tee "$OUT/$NAME.log"
RC=${PIPESTATUS[0]}
set -e
[ "$RC" = 124 ] && echo "BUILD TIMEOUT: stopped after 45 minutes (a hung test?)" | tee -a "$OUT/$NAME.log"

if [ "$RC" = 0 ]; then
  echo "$SHA" > "$OUT/$NAME/SHA"
  # Disk: the emulators use only the x86_64 APK, and of the numbered builds <id>-<n> only the two newest stay.
  find "$OUT/$NAME" \( -name "*arm64-v8a*.apk" -o -name "*armeabi-v7a*.apk" \) -delete 2>/dev/null || true
  case "$NAME" in
    *-[0-9]*) PFX="${NAME%-*}"
      for d in "$OUT/$PFX"-[0-9]*; do
        [ -d "$d" ] || continue; n="${d##*-}"; case "$n" in *[!0-9]*) continue;; esac; echo "$n $d"
      done | sort -n | head -n -2 | cut -d" " -f2- | while read -r d; do rm -rf "$d" "$d.log"; done ;;
  esac
  echo "BUILT $SHA -> $OUT/$NAME"
fi
exit "$RC"
