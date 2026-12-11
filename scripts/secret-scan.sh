#!/usr/bin/env bash
# Fails (exit 1) if the app source or a built APK contains private keys, signing passwords or personal details.
# Usage: scripts/secret-scan.sh [apk]   – scans app/helper/src, the Gradle files, and the APK's code/resources if given.
set -uo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
PAT='gsk_[A-Za-z0-9]{20,}|GOCSPX-[A-Za-z0-9_-]{10,}|AIza[0-9A-Za-z_-]{30,}|sk-[A-Za-z0-9]{20,}|[0-9]+-[a-z0-9]{20,}\.apps\.googleusercontent\.com|-----BEGIN [A-Z ]*PRIVATE KEY|storePassword *= *"|keyPassword *= *"|/Users/[a-z]+/|eyJ[A-Za-z0-9_-]{30,}\.[A-Za-z0-9_-]{20,}'
# Your own words to catch (email, home IP range, PC name, real keys) live OUTSIDE the project, so they never go
# public: one regex in ~/.lanterna-release/scan-extra, and/or LANTERNA_SCAN_EXTRA='abc123|me@x.com'.
EXTRA="${LANTERNA_SCAN_EXTRA:-}"
[ -f "$HOME/.lanterna-release/scan-extra" ] && EXTRA="${EXTRA:+$EXTRA|}$(cat "$HOME/.lanterna-release/scan-extra")"
[ -n "$EXTRA" ] && PAT="$PAT|$EXTRA"
hits=0
echo "Scanning source…"
if grep -rnIE "$PAT" "$ROOT/app/helper/src" "$ROOT/app/helper/build.gradle.kts" "$ROOT/app/build.gradle.kts" "$ROOT/app/gradle.properties" 2>/dev/null; then hits=1; fi
if [ -n "${1:-}" ]; then
  echo "Scanning $1…"
  TMP="$(mktemp -d)"; unzip -q -o "$1" -x 'lib/*' 'assets/canary/*' -d "$TMP"
  if LC_ALL=C grep -rnaoE "$PAT" "$TMP" | head -20 | grep .; then hits=1; fi
  rm -rf "$TMP"
fi
if [ $hits = 1 ]; then echo "FOUND possible secrets/personal data above – fix before releasing."; exit 1; fi
echo "Clean: no keys, signing passwords or personal details found."
