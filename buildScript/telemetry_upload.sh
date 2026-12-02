#!/usr/bin/env bash
# Crown: uploads what the telemetry backend needs to read the crashes of one release build (openspec change
# add-proactive-telemetry, design.md D12; openapi.yaml, tag ci): the function index of libthrone.so of each ABI
# (tools/gosymindex, PUT /v1/upload/symbols/{build_id} after a HEAD says it is not there yet), then the R8 mapping
# (PUT /v1/upload/mapping/{versionCode} with Crown-Build-Ids).
#
# Usage: telemetry_upload.sh <dist-dir> <mapping.txt.gz> <gosymindex binary>
#   <dist-dir>    release_assets.py output: throne-update.json and the APKs it names
#   environment   CROWN_TELEMETRY_URL (https://host[:port]) and TELEMETRY_UPLOAD_TOKEN
#
# It never fails the release: every problem is a ::warning:: line and the exit code is 0. It never prints the backend
# address or the token (curl runs silent, the token goes in a header file), only paths, codes and build-ids.

set -uo pipefail

warn() { echo "::warning::Telemetry upload: $*"; }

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
  code=$(curl -s -o "$BODY" -w '%{http_code}' "${how[@]}" -H "@$AUTH" --proto =https \
    --connect-timeout 20 --max-time 600 --retry 2 --retry-delay 5 "$@" "$BASE$path" 2> /dev/null) || true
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

main() {
  if [ -z "$BASE" ]; then
    warn "no CROWN_TELEMETRY_URL, nothing uploaded"
    return
  fi
  if [ -z "$TOKEN" ]; then
    warn "no TELEMETRY_UPLOAD_TOKEN, nothing uploaded"
    return
  fi
  if [[ "$BASE" != https://* ]]; then
    warn "CROWN_TELEMETRY_URL is not https://, nothing uploaded"
    return
  fi
  if [[ "$TOKEN" =~ [[:space:][:cntrl:]] ]]; then
    warn "TELEMETRY_UPLOAD_TOKEN contains whitespace, nothing uploaded"
    return
  fi
  (umask 077 && printf 'Authorization: Bearer %s\n' "$TOKEN" > "$AUTH")

  local manifest=$DIST/throne-update.json vc abis
  vc=$(jq -r '.versionCode' "$manifest" 2> /dev/null) || vc=
  abis=$(jq -r '.assets | keys[]' "$manifest" 2> /dev/null) || abis=
  if ! [[ "$vc" =~ ^[1-9][0-9]*$ ]] || [ -z "$abis" ]; then
    warn "cannot read versionCode and assets of $manifest, nothing uploaded"
    return
  fi

  local abi apk so index id code ids=()
  for abi in $abis; do
    if ! [[ "$abi" =~ ^[a-z0-9_-]+$ ]]; then
      warn "unexpected ABI name in $manifest, skipped"
      continue
    fi
    apk=$DIST/$(jq -r --arg abi "$abi" '.assets[$abi].name' "$manifest")
    so=$TMP/$abi.so
    index=$TMP/$abi.idx
    if ! unzip -p "$apk" "lib/$abi/libthrone.so" > "$so" 2> /dev/null || [ ! -s "$so" ]; then
      warn "$abi: no lib/$abi/libthrone.so in $(basename "$apk"), no symbols for it"
      continue
    fi
    # stderr may quote text of the library (section or function names): print it only behind a prefix, so that no
    # line of it reaches the runner as a workflow command
    : > "$TMP/err"
    if [ -z "$GOSYMINDEX" ] || ! "$GOSYMINDEX" -abi "$abi" -o "$index" "$so" 2> "$TMP/err"; then
      warn "$abi: gosymindex failed, no symbols for it"
      tr -d '\r' < "$TMP/err" | head -n 5 | sed 's/^/  gosymindex: /'
      continue
    fi
    id=$(head -n 1 "$index" | sed -n 's/^gosymindex 1 build-id=\([0-9a-f]*\) .*/\1/p')
    if ! [[ "$id" =~ ^[0-9a-f]{16,64}$ ]]; then
      warn "$abi: the index has no build-id, no symbols for it"
      continue
    fi
    ids+=("$abi=$id")
    gzip -9n < "$index" > "$index.gz"

    code=$(request HEAD "/v1/upload/symbols/$id")
    case "$code" in
      200)
        echo "symbols $abi $id: already on the backend"
        continue
        ;;
      404) ;;
      *)
        warn "symbols $abi $id: HEAD answered $code, not uploaded"
        continue
        ;;
    esac
    code=$(request PUT "/v1/upload/symbols/$id" -H 'Content-Type: text/plain' -H 'Content-Encoding: gzip' \
      --data-binary "@$index.gz")
    if ok "$code"; then
      echo "symbols $abi $id: $code"
    else
      warn "symbols $abi $id: PUT answered $code$(error_code)"
    fi
  done

  if [ ${#ids[@]} -eq 0 ]; then
    warn "no libthrone.so build-id, the mapping of versionCode $vc is not uploaded (Crown-Build-Ids is required)"
    return
  fi
  if [ ! -s "$MAPPING" ]; then
    warn "no mapping file, the mapping of versionCode $vc is not uploaded"
    return
  fi
  local header
  header=$(IFS=,; echo "${ids[*]}")
  code=$(request PUT "/v1/upload/mapping/$vc" -H 'Content-Type: text/plain' -H 'Content-Encoding: gzip' \
    -H "Crown-Build-Ids: $header" --data-binary "@$MAPPING")
  if ok "$code"; then
    echo "mapping $vc ($header): $code"
  else
    warn "mapping $vc: PUT answered $code$(error_code)"
  fi
}

main
exit 0
