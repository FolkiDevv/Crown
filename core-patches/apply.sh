#!/bin/bash
# Applies Crown's core patches to a Throne checkout (see README.md): throne/*.patch to Throne itself; sing-box/*.patch
# to a copy of the throneproj/sing-box version Throne's core/go.mod replaces sing-box with, which then replaces it.
# usage: core-patches/apply.sh <Throne checkout>   (Go on PATH)
set -euo pipefail
HERE=$(cd "$(dirname "$0")" && pwd)
THRONE=$(cd "$1" && pwd)
shopt -s nullglob

fail() { echo "::error::$1" >&2; exit 1; }

for patch in "$HERE"/throne/*.patch; do
  git -C "$THRONE" apply "$patch" || fail "core patch does not apply: core-patches/throne/$(basename "$patch")"
  echo "applied core-patches/throne/$(basename "$patch")"
done

patches=("$HERE"/sing-box/*.patch)
[ ${#patches[@]} -gt 0 ] || exit 0
# replace github.com/sagernet/sing-box => github.com/throneproj/sing-box <version>
REPLACE=$(tr -d '\r' < "$THRONE/core/go.mod" | sed -n 's|^replace github.com/sagernet/sing-box => \([^ ]*\) \([^ ]*\)$|\1@\2|p')
case "$REPLACE" in
  *@v*) ;;
  *) fail "core/go.mod of Throne has no versioned replace of github.com/sagernet/sing-box" ;;
esac
SOURCE=$(cd "$THRONE/core" && go mod download -json "$REPLACE" | sed -n 's/^[[:space:]]*"Dir": "\(.*\)",*$/\1/p') || true
[ -n "$SOURCE" ] && [ -d "$SOURCE" ] || fail "could not download $REPLACE"
# Next to the Throne checkout, not in it: Throne's own git would take the patch paths as its own.
SING_BOX="$(dirname "$THRONE")/$(basename "$THRONE")-sing-box"
rm -rf "$SING_BOX"
cp -R "$SOURCE" "$SING_BOX"
chmod -R u+w "$SING_BOX"
git init -q "$SING_BOX"
for patch in "${patches[@]}"; do
  git -C "$SING_BOX" apply "$patch" || fail "core patch does not apply to $REPLACE: core-patches/sing-box/$(basename "$patch")"
  echo "applied core-patches/sing-box/$(basename "$patch") to $REPLACE"
done
(cd "$THRONE/core" && go mod edit -replace "github.com/sagernet/sing-box=$SING_BOX")
