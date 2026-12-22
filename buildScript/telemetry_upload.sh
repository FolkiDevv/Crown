#!/usr/bin/env bash
# Crown: uploads what the telemetry backend needs to read the crashes of one release build (openspec change
# add-proactive-telemetry, design.md D12; openapi.yaml, tag ci): the R8 mapping (PUT /v1/upload/mapping/{versionCode}
# with Crown-Build-Ids, the GNU build-ids of libthrone.so), then the function index of libthrone.so of each ABI
# (tools/gosymindex, PUT /v1/upload/symbols/{build_id} after a HEAD says it is not there yet). release.yml runs it
# after the release is published: a mapping uploaded for a build that then failed to publish would hold its
# versionCode on the backend (another mapping for it is a 409).
#
# Usage: telemetry_upload.sh <dist-dir> <mapping.txt.gz> <gosymindex binary>
#   <dist-dir>    release_assets.py output: throne-update.json and the APKs it names
#   environment   CROWN_TELEMETRY_URL (https://host[:port]) and TELEMETRY_UPLOAD_TOKEN
#
# Every problem is an ::error:: line and a line of the job summary, the rest still uploads, and the exit code is then 1:
# the job turns red, but the release is already published, and "Re-run failed jobs" repeats only the upload. It never prints the backend
# address or the token (curl runs silent, the token goes in a header file), only paths, codes and build-ids.

set -uo pipefail

FAILED=0
fail() {
  FAILED=1
  echo "::error::Telemetry upload: $*"
  [ -z "${GITHUB_STEP_SUMMARY:-}" ] || echo "- Telemetry upload: $*" >> "$GITHUB_STEP_SUMMARY"
}

DIST=${1:-}
MAPPING=${2:-}
GOSYMINDEX=${3:-}
BASE=${CROWN_TELEMETRY_URL:-}
TOKEN=${TELEMETRY_UPLOAD_TOKEN:-}
BASE=${BASE%/}

TMP=$(mktemp -d)
trap 'rm -rf -- "$TMP"' EXIT
AUTH=$TMP/auth
BODY=$TMP/body

# request <method> <path> [curl arguments...]: prints the HTTP status, 000 when there was no answer.
request() {
  local method=$1 path=$2 code
  shift 2
  local how=(-X "$method")
  [ "$method" = HEAD ] && how=(--head)
  : > "$BODY"
  # -q first: a ~/.curlrc left by an earlier step cannot change where the token goes. At most ~6 min per request.
  code=$(curl -q -s -o "$BODY" -w '%{http_code}' "${how[@]}" -H "@$AUTH" --proto =https \
    --connect-timeout 20 --max-time 180 --retry 2 --retry-delay 5 --retry-max-time 360 "$@" "$BASE$path" \
    2> /dev/null) || true
  case "$code" in
    [0-9][0-9][0-9]) echo "$code" ;;
    *) echo 000 ;;
  esac
}

# The backend's error code ({"error": "conflict"}) when the body has one, for the warning.
error_code() {
  local e
  e=$(jq -r 'if type == "object" then .error // empty else empty end' "$BODY" 2> /dev/null | head -c 40) || true
  [[ "$e" =~ ^[a-z_]+$ ]] && echo " ($e)"
}

ok() { [[ "$1" == 2[0-9][0-9] ]]; }

# gosymindex <abi> <stdout file> <arguments...>: runs the tool; on failure reports it. Its stderr may quote text of the
# library (section or function names), so it is printed only behind a prefix: no line of it reaches the runner as a
# workflow command.
gosymindex() {
  local abi=$1 out=$2
  shift 2
  if [ -n "$GOSYMINDEX" ] && "$GOSYMINDEX" "$@" > "$out" 2> "$TMP/err"; then
    return 0
  fi
  fail "$abi: gosymindex failed, no symbols for it"
  [ -f "$TMP/err" ] && tr -d '\r' < "$TMP/err" | head -n 5 | sed 's/^/  gosymindex: /'
  rm -f "$TMP/err"
  return 1
}

main() {
  if [ -z "$BASE" ]; then
    fail "no CROWN_TELEMETRY_URL, nothing uploaded"
    return
  fi
  if [ -z "$TOKEN" ]; then
    fail "no TELEMETRY_UPLOAD_TOKEN, nothing uploaded"
    return
  fi
  if [[ "$BASE" != https://* ]]; then
    fail "CROWN_TELEMETRY_URL is not https://, nothing uploaded"
    return
  fi
  if [[ "$TOKEN" =~ [[:space:][:cntrl:]] ]]; then
    fail "TELEMETRY_UPLOAD_TOKEN contains whitespace, nothing uploaded"
    return
  fi
  (umask 077 && printf 'Authorization: Bearer %s\n' "$TOKEN" > "$AUTH")

  local manifest=$DIST/throne-update.json vc abis
  vc=$(jq -r '.versionCode' "$manifest" 2> /dev/null) || vc=
  abis=$(jq -r '.assets | keys[]' "$manifest" 2> /dev/null) || abis=
  if ! [[ "$vc" =~ ^[1-9][0-9]*$ ]] || [ -z "$abis" ]; then
    fail "cannot read versionCode and assets of $manifest, nothing uploaded"
    return
  fi

  # 1. The build-id of each ABI's libthrone.so, from its GNU note only (no pclntab needed).
  local abi apk so id code ids=() abis_ok=()
  declare -A idof
  for abi in $abis; do
    if ! [[ "$abi" =~ ^[a-z0-9_-]+$ ]]; then
      fail "unexpected ABI name in $manifest, skipped"
      continue
    fi
    apk=$DIST/$(jq -r --arg abi "$abi" '.assets[$abi].name' "$manifest")
    so=$TMP/$abi.so
    if ! unzip -p "$apk" "lib/$abi/libthrone.so" > "$so" 2> /dev/null || [ ! -s "$so" ]; then
      fail "$abi: no lib/$abi/libthrone.so in $(basename "$apk"), no symbols for it"
      continue
    fi
    gosymindex "$abi" "$TMP/$abi.id" -build-id -abi "$abi" "$so" || continue
    id=$(head -n 1 "$TMP/$abi.id")
    if ! [[ "$id" =~ ^[0-9a-f]{16,64}$ ]]; then
      fail "$abi: no build-id, no symbols for it"
      continue
    fi
    idof[$abi]=$id
    ids+=("$abi=$id")
    abis_ok+=("$abi")
  done

  # 2. The R8 mapping first: Java frames are most of the crashes, and it must not wait for the symbol indexes.
  if [ ${#ids[@]} -eq 0 ]; then
    fail "no libthrone.so build-id, the mapping of versionCode $vc is not uploaded (Crown-Build-Ids is required)"
  elif [ ! -s "$MAPPING" ]; then
    fail "no mapping file, the mapping of versionCode $vc is not uploaded"
  else
    local header
    header=$(IFS=,; echo "${ids[*]}")
    code=$(request PUT "/v1/upload/mapping/$vc" -H 'Content-Type: text/plain' -H 'Content-Encoding: gzip' \
      -H "Crown-Build-Ids: $header" --data-binary "@$MAPPING")
    if ok "$code"; then
      echo "mapping $vc ($header): $code"
    else
      fail "mapping $vc: PUT answered $code$(error_code)"
    fi
  fi

  # 3. The symbol index of each build-id the backend does not have yet.
  local index
  for abi in "${abis_ok[@]}"; do
    id=${idof[$abi]}
    code=$(request HEAD "/v1/upload/symbols/$id")
    case "$code" in
      200)
        echo "symbols $abi $id: already on the backend"
        continue
        ;;
      404) ;;
      *)
        fail "symbols $abi $id: HEAD answered $code, not uploaded"
        continue
        ;;
    esac
    index=$TMP/$abi.idx
    gosymindex "$abi" /dev/null -abi "$abi" -o "$index" "$TMP/$abi.so" || continue
    if [ "$(head -n 1 "$index" | sed -n 's/^gosymindex 1 build-id=\([0-9a-f]*\) .*/\1/p')" != "$id" ]; then
      fail "$abi: the index does not carry build-id $id, not uploaded"
      continue
    fi
    gzip -9n < "$index" > "$index.gz"
    code=$(request PUT "/v1/upload/symbols/$id" -H 'Content-Type: text/plain' -H 'Content-Encoding: gzip' \
      --data-binary "@$index.gz")
    if ok "$code"; then
      echo "symbols $abi $id: $code"
    else
      fail "symbols $abi $id: PUT answered $code$(error_code)"
    fi
  done
}

main
exit "$FAILED"
