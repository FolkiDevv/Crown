#!/bin/bash
# usage: build.sh <git-ref> <out-name>   (repo mounted read-only at /src, output at /out)
set -euo pipefail
REF=$1; NAME=$2
rm -rf /work/$NAME && git clone -q /src /work/$NAME && cd /work/$NAME && git checkout -q "$REF"
CORE_REPO=$(sed -n 's/^CROWN_CORE_REPOSITORY=//p' fork.properties | tr -d '\r[:space:]')
CORE_REF=$(sed -n 's/^CROWN_CORE_REF=//p' fork.properties | tr -d '\r[:space:]')
# The core build is cached per core commit, which also pins its build script and sing-box patches. Older commits of
# this repo (before FolkiDevv/Crown#146) built throneproj/Throne at nb4a.properties THRONE_CORE_REF with core-patches/.
if [ -n "$CORE_REF" ]; then
  [[ "$CORE_REPO" =~ ^[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+$ && "$CORE_REF" =~ ^[0-9a-f]{40}$ ]] \
    || { echo "fork.properties: CROWN_CORE_REPOSITORY must be owner/name, CROWN_CORE_REF a full commit hash" >&2; exit 1; }
  CORE=crown-core-$CORE_REF; CORE_URL=https://github.com/$CORE_REPO; PATCH=
else
  CORE_REF=$(sed -n 's/^THRONE_CORE_REF=//p' nb4a.properties | tr -d '\r[:space:]')
  CORE=core-$CORE_REF; CORE_URL=https://github.com/throneproj/Throne; PATCH=
  if [ -f core-patches/apply.sh ]; then CORE=$CORE-$(git ls-files -s core-patches | sha256sum | cut -c1-12); PATCH=1; fi
fi
# Both files: a build cut off between them left the AAR alone, and every retry then failed at the copy below.
if [ ! -s /cache/$CORE/ThroneCore.aar ] || [ ! -s /cache/$CORE/sing-box.json ]; then
  T=/work/core-$CORE_REF; rm -rf $T; git init -q $T; git -C $T remote add origin "$CORE_URL"
  git -C $T fetch -q --depth 1 origin "$CORE_REF"; git -C $T checkout -q --detach FETCH_HEAD
  if [ -n "$PATCH" ]; then bash core-patches/apply.sh $T; fi
  mkdir -p /cache/$CORE
  (cd $T && DEST=/cache/$CORE bash script/build_android.sh)
  TAGS=$(sed -n 's/^TAGS="\(.*\)"$/\1/p' $T/script/build_android.sh)
  # the CrownDesktop core: the schema from the same patched sing-box as the AAR (go.work of core-patches/apply.sh)
  if [ -f $T/core-patches/apply.sh ]; then (cd $T/core && bash ../core-patches/apply.sh); fi
  (cd $T/core && CGO_ENABLED=0 go run -trimpath -ldflags=-checklinkname=0 -tags "$TAGS,with_purego" ./cmd/schemagen -o /cache/$CORE/sing-box.json)
fi
mkdir -p app/libs app/src/main/assets/schema
cp /cache/$CORE/ThroneCore.aar app/libs/; cp /cache/$CORE/sing-box.json app/src/main/assets/schema/
# routeprofiles + dashboard (same as .github/actions)
D=app/src/main/assets/routeprofiles; mkdir -p $D/profile
curl -fsSL --retry 3 -o $D/srslist.h https://raw.githubusercontent.com/throneproj/routeprofiles/rule-set/srslist.h
curl -fsSL --retry 3 https://codeload.github.com/throneproj/routeprofiles/tar.gz/refs/heads/profile | tar -xz --strip-components=1 -C $D/profile
D=app/src/main/assets/sb-dashboard; mkdir -p $D
curl -fsSL --retry 3 https://codeload.github.com/SagerNet/sing-box-dashboard/tar.gz/refs/heads/gh-pages | tar -xz --strip-components=1 -C $D
find $D -type f -name '.*' -delete; python3 buildScript/dashboard_css.py $D
./gradlew --no-daemon --stacktrace ${TASKS:-app:testOssDebugUnitTest app:assembleOssDebug}
rm -rf /out/$NAME; mkdir -p /out/$NAME && cp -r app/build/outputs/apk /out/$NAME/ && (cp -r app/build/reports/tests /out/$NAME/ 2>/dev/null || true)
ls -l /out/$NAME/apk/oss/*/
