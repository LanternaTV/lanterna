#!/usr/bin/env bash
# Build a public release: signed with your PRIVATE release key, scanned for secrets, packed with the setup guide.
# Usage: LANTERNA_SIGNING=~/.lanterna-release/release.properties scripts/release.sh
# Output: release/Lanterna-<version>/ (APK, SETUP.md, NOTICE.md, SHA256SUMS.txt).
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
source "$ROOT/scripts/lib.sh"
[ -n "${LANTERNA_SIGNING:-}" ] && [ -f "$LANTERNA_SIGNING" ] || { echo "Set LANTERNA_SIGNING to your release.properties (scripts/make-release-key.sh makes one)."; exit 1; }
"$ROOT/scripts/app-build.sh"
BT="$(ls -d /opt/homebrew/share/android-commandlinetools/build-tools/* | tail -1)"
# Must be signed by the release key itself (compared by certificate fingerprint).
KS_DIR="$(dirname "$LANTERNA_SIGNING")"; prop() { sed -n "s/^$1=//p" "$LANTERNA_SIGNING"; }
WANT="$("$JAVA_HOME/bin/keytool" -list -v -keystore "$KS_DIR/$(prop storeFile)" -storepass "$(prop storePassword)" -alias "$(prop keyAlias)" 2>/dev/null | sed -n 's/.*SHA256: //p' | tr -d ':' | tr 'A-F' 'a-f')"
GOT="$("$BT/apksigner" verify --print-certs "$APK" | sed -n 's/.*certificate SHA-256 digest: //p' | head -1)"
if [ -z "$WANT" ] || [ "$WANT" != "$GOT" ]; then echo "APK is not signed with the release key in $LANTERNA_SIGNING."; exit 1; fi
"$ROOT/scripts/secret-scan.sh" "$APK"
VER="$("$BT/aapt2" dump badging "$APK" | sed -n "s/.*versionName='\([^']*\)'.*/\1/p")"
OUT="$ROOT/release/Lanterna-$VER"; rm -rf "$OUT"; mkdir -p "$OUT"
cp "$APK" "$OUT/Lanterna-$VER.apk"; cp "$ROOT/docs/SETUP.md" "$ROOT/docs/NOTICE.md" "$OUT/"
(cd "$OUT" && shasum -a 256 "Lanterna-$VER.apk" > SHA256SUMS.txt)
echo "Release ready: $OUT"
