#!/bin/bash
# usage: init.sh <run-slug>          (run inside a Crown worktree)
# Creates the durable swarm folders and one run folder with the briefs filled in. Safe to run again.
set -euo pipefail
KIT="$(cd "$(dirname "$0")" && pwd)"
. "$KIT/lib.sh"
[ $# -eq 1 ] || { echo "usage: init.sh <run-slug>" >&2; exit 2; }
valid_name "$1" || exit 2
TS=$(swarm_home); RUN="$TS/runs/$1"
mkdir -p "$TS/shared/base" "$TS/shared/stand" "$TS/shared/devices" "$TS/shared/signing" "$RUN/out" "$RUN/fixes" "$RUN/brief"

# A throwaway key for local release (R8) builds. Debug builds use the keystore kept in the throne-android volume.
# Never put the real release key here: the build runs the code of the commit it builds.
# One init at a time makes the key: two at once would publish one call's password with the other's keystore.
SIGN_OK() { [ -s "$TS/shared/signing/keystore.b64" ] && [ -s "$TS/shared/signing/pass" ]; }
KL="$TS/shared/signing.lock"; old_keygen() { [ "$(age_min "$KL")" -ge 15 ]; }     # keytool takes seconds; 15 minutes means its holder died
HAVE_KL=0
until SIGN_OK; do
  if mkdir "$KL" 2>/dev/null; then HAVE_KL=1; trap 'rmdir "$KL" 2>/dev/null || true' EXIT; break; fi
  reclaim "$KL" old_keygen || sleep 2
done
if [ "$HAVE_KL" = 1 ] && ! SIGN_OK; then
  P=$(head -c 12 /dev/urandom | base64 | tr -dc 'A-Za-z0-9'); KS="$TS/shared/signing/swarm.keystore"
  rm -f "$KS" "$TS/shared/signing/keystore.b64" "$TS/shared/signing/pass"     # leftovers of an interrupted run
  if keytool -genkeypair -keystore "$(winpath "$KS")" -storepass "$P" -keypass "$P" -alias swarm -keyalg RSA \
       -keysize 2048 -validity 3650 -dname "CN=crown-swarm-local" >/dev/null 2>&1; then
    echo "$P" > "$TS/shared/signing/pass"
    base64 -w0 "$KS" > "$TS/shared/signing/keystore.b64.tmp" && mv "$TS/shared/signing/keystore.b64.tmp" "$TS/shared/signing/keystore.b64"
  else
    echo "note: keytool failed or is missing, so local release builds are not possible" >&2
  fi
fi
if [ "$HAVE_KL" = 1 ]; then rmdir "$KL" 2>/dev/null || true; trap - EXIT; fi

[ -f "$TS/shared/stand/README.md" ] || cat > "$TS/shared/stand/README.md" <<'EOF'
# Shared stand notes

Verifiers add here what the next one will need: the first-launch order that works, ready server configurations,
tool traps. No secrets. Shared scripts go in this folder too.
EOF

BRIEFS="$KIT/../briefs"; SKILLS="$(cd "$KIT/../.." && pwd)"
for f in COMMON.md IMPLEMENT.md VERIFY.md; do
  sed -e "s|{{RUN}}|$(winpath "$RUN")|g" -e "s|{{TS}}|$(winpath "$TS")|g" -e "s|{{KIT}}|$(winpath "$KIT")|g" \
      -e "s|{{SKILLS}}|$(winpath "$SKILLS")|g" \
      -e "s|{{REPO}}|$(winpath "$(crown_repo)")|g" "$BRIEFS/$f" > "$RUN/brief/$f"
done

[ -f "$RUN/STATE.md" ] || cat > "$RUN/STATE.md" <<'EOF'
# Swarm state

One row per change, rewritten in place. No history here: it goes to journal.md, which nobody reads back.

Owner's decisions: <scope, who approves, may merge, agent limit>
Base: develop <sha>, base build: <path>

| id | change-id | lane / emulator | touch point # | branch, head | build | state | PR | next step |
|---|---|---|---|---|---|---|---|---|
EOF
touch "$RUN/journal.md"

echo "TS=$(winpath "$TS")"
echo "RUN=$(winpath "$RUN")"
echo "KIT=$(winpath "$KIT")"
