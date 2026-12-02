#!/bin/bash
# Throwaway probe for FolkiDevv/Crown#76. Runs INSIDE the throne-builder image (the throne-swarm kit's builder):
#   docker run --rm -v throne-cache:/cache -v throne-gomod:/root/go/pkg/mod -v <this dir>:/probe:ro \
#     throne-builder:latest bash /probe/build-core.sh <THRONE_CORE_REF> <cache name>
# Builds ThroneCore.aar like throneproj/Throne script/build_android.sh (same tags and ldflags, -s -w), plus
# probe_panic.go in core/mobile, for android/amd64 only (the emulator ABI), into /cache/core-<cache name>/.
# The app build (kit build.sh) then picks it up when nb4a.properties says THRONE_CORE_REF=<cache name>.
set -euo pipefail
REF=$1; NAME=$2
T=/work/Throne; rm -rf $T; git init -q $T; git -C $T remote add origin https://github.com/throneproj/Throne
git -C $T fetch -q --depth 1 origin "$REF"; git -C $T checkout -q --detach FETCH_HEAD
cp /probe/probe_panic.go $T/core/mobile/
TAGS=$(sed -n 's/^TAGS="\(.*\)"$/\1/p' $T/script/build_android.sh)
LDFLAGS_EXTRA=$(sed -n 's/.*-ldflags "\(-s -w[^"]*\)".*/\1/p' $T/script/build_android.sh)
test -n "$TAGS" && test -n "$LDFLAGS_EXTRA"
OUT=/cache/core-$NAME; mkdir -p $OUT
cd $T/core
VERSION_SINGBOX=$(go list -m -f '{{.Version}}' github.com/sagernet/sing-box)
LDFLAGS=${LDFLAGS_EXTRA//'${VERSION_SINGBOX}'/$VERSION_SINGBOX}
echo "ldflags: $LDFLAGS"
gomobile bind -v -o "$OUT/ThroneCore.aar" -target android/amd64 -androidapi 24 -javapkg=io.throneproj -libname=throne \
  -trimpath -ldflags "$LDFLAGS" -tags "$TAGS" ./mobile
cp /cache/core-$REF/sing-box.json $OUT/
ls -l $OUT
