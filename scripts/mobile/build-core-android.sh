#!/usr/bin/env bash
# build-core-android.sh — Builds apps/client/mobile into apps/client-android/app/libs/calabicore.aar
# on macOS using gomobile bind in a throwaway module (never touches apps/client/go.mod).

set -euo pipefail

EDGE_CA="${EDGE_CA:-}"
TARGETS="android/arm64"
ANDROID_HOME="${ANDROID_HOME:-$HOME/Library/Android/sdk}"

while [[ $# -gt 0 ]]; do
  case "$1" in
    --edge-ca) EDGE_CA="$2"; shift 2 ;;
    --targets) TARGETS="$2"; shift 2 ;;
    --android-home) ANDROID_HOME="$2"; shift 2 ;;
    *) echo "unknown arg: $1" >&2; exit 2 ;;
  esac
done

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
CLIENT="$ROOT/apps/client"
TOOLCHAIN_FILE="$ROOT/apps/client-android/mobile-toolchain.json"
OUT_DIR="$ROOT/apps/client-android/app/libs"
OUT="$OUT_DIR/calabicore.aar"

PINNED_GOMOBILE="$(python3 -c 'import json,sys; print(json.load(open(sys.argv[1]))["gomobile"])' "$TOOLCHAIN_FILE")"
PINNED_NDK="$(python3 -c 'import json,sys; print(json.load(open(sys.argv[1]))["ndk"])' "$TOOLCHAIN_FILE")"

if [[ ! -d "$ANDROID_HOME" ]]; then
  echo "error: Android SDK not found at $ANDROID_HOME (set ANDROID_HOME)" >&2
  exit 1
fi
NDK_PATH="$ANDROID_HOME/ndk/$PINNED_NDK"
if [[ ! -d "$NDK_PATH" ]]; then
  echo "error: pinned NDK not found: $NDK_PATH" >&2
  exit 1
fi

GOBIN="$(go env GOPATH)/bin"
GOMOBILE="$GOBIN/gomobile"
GOBIND="$GOBIN/gobind"
if [[ ! -x "$GOMOBILE" || ! -x "$GOBIND" ]]; then
  echo "error: gomobile/gobind not found in $GOBIN" >&2
  exit 1
fi

MOBILE_VER="$(go version -m "$GOMOBILE" | awk '$1 == "mod" && $2 == "golang.org/x/mobile" { print $3; exit }')"
if [[ "$MOBILE_VER" != "$PINNED_GOMOBILE" ]]; then
  echo "error: gomobile version $MOBILE_VER does not match pinned $PINNED_GOMOBILE" >&2
  exit 1
fi

CORE_VERSION="$(tr -d '[:space:]' < "$ROOT/VERSION")"
CORE_COMMIT="$(git -C "$ROOT" rev-parse HEAD 2>/dev/null || echo dev)"
MODULE_PATH="$(awk '$1 == "module" { print $2; exit }' "$CLIENT/go.mod")"

EMBED_CA="$CLIENT/internal/transport/certs/edge-ca.pem"
CA_BACKUP=""
WORK_DIR="$(mktemp -d "${TMPDIR:-/tmp}/calabi-mobile-bind-android.XXXXXX")"

cleanup() {
  if [[ -n "$CA_BACKUP" && -f "$CA_BACKUP" ]]; then
    cp "$CA_BACKUP" "$EMBED_CA"
    rm -f "$CA_BACKUP"
  fi
  rm -rf "$WORK_DIR"
}
trap cleanup EXIT

if [[ -n "$EDGE_CA" ]]; then
  if [[ ! -f "$EDGE_CA" ]]; then
    echo "error: EDGE_CA not found: $EDGE_CA" >&2
    exit 1
  fi
  if ! grep -q "BEGIN CERTIFICATE" "$EDGE_CA"; then
    echo "error: EDGE_CA is not a PEM certificate: $EDGE_CA" >&2
    exit 1
  fi
  if grep -q "PRIVATE KEY" "$EDGE_CA"; then
    echo "error: refusing EDGE_CA containing a PRIVATE KEY" >&2
    exit 1
  fi
  if cmp -s "$EDGE_CA" "$EMBED_CA"; then
    echo "error: refusing EDGE_CA byte-identical to committed DEV CA" >&2
    exit 1
  fi
  CA_BACKUP="$WORK_DIR/edge-ca.pem.bak"
  cp "$EMBED_CA" "$CA_BACKUP"
  cp "$EDGE_CA" "$EMBED_CA"
  echo "embedding edge CA: $EDGE_CA"
else
  echo "warning: no EDGE_CA provided — embedding DEV edge CA" >&2
fi

REPLACES="replace $MODULE_PATH => \"$CLIENT\""
while IFS= read -r line; do
  if [[ "$line" =~ ^[[:space:]]*(replace[[:space:]]+)?([^[:space:]]+)[[:space:]]+=\>[[:space:]]+(\.\.?/[^[:space:]]+)[[:space:]]*$ ]]; then
    mod="${BASH_REMATCH[2]}"
    rel="${BASH_REMATCH[3]}"
    abs="$(cd "$CLIENT" && cd "$rel" && pwd)"
    REPLACES="$REPLACES"$'\n'"replace $mod => \"$abs\""
  fi
done < "$CLIENT/go.mod"

cat > "$WORK_DIR/go.mod" <<EOF
module calabi.local/mobilebind

go 1.25.0

require (
	$MODULE_PATH v0.0.0
	golang.org/x/mobile $MOBILE_VER
)

$REPLACES
EOF

cat > "$WORK_DIR/tools.go" <<EOF
//go:build tools

package tools

import (
	_ "$MODULE_PATH/mobile"
	_ "golang.org/x/mobile/bind"
)
EOF

mkdir -p "$OUT_DIR"
export ANDROID_HOME
export ANDROID_NDK_HOME="$NDK_PATH"
export GOWORK=off
export GOFLAGS=""
export JAVA_TOOL_OPTIONS="-Dfile.encoding=UTF-8"
export PATH="$GOBIN:$PATH"

cd "$WORK_DIR"
echo "resolving modules (x/mobile $MOBILE_VER)..."
go mod tidy
echo "gomobile bind -target=$TARGETS (NDK $PINNED_NDK)..."
"$GOMOBILE" bind \
  -target="$TARGETS" \
  -androidapi 26 \
  -javapkg=net.calabi.core \
  -trimpath \
  -ldflags="-s -w -extldflags=-Wl,-z,max-page-size=16384 -X $MODULE_PATH/mobile.CoreVersion=$CORE_VERSION -X $MODULE_PATH/mobile.CoreCommit=$CORE_COMMIT" \
  -o "$OUT" \
  "$MODULE_PATH/mobile"

ls -lh "$OUT"
