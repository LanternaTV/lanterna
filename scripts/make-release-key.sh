#!/usr/bin/env bash
# Create the PRIVATE key that signs public releases. Run once; keep the folder backed up offline.
# Losing it means users can never install an update over their copy.
# Usage: scripts/make-release-key.sh [folder]   (default ~/.lanterna-release, outside the project)
# Then build a release with:  LANTERNA_SIGNING=~/.lanterna-release/release.properties scripts/app-build.sh
set -euo pipefail
source "$(dirname "$0")/lib.sh"
DIR="${1:-$HOME/.lanterna-release}"
[ -e "$DIR/release.jks" ] && { echo "$DIR/release.jks already exists – not overwriting."; exit 1; }
mkdir -p "$DIR"; chmod 700 "$DIR"
PASS="$(openssl rand -hex 24)"
"$JAVA_HOME/bin/keytool" -genkeypair -keystore "$DIR/release.jks" -alias lanterna -keyalg RSA -keysize 4096 \
  -validity 18250 -storepass "$PASS" -keypass "$PASS" -dname "CN=Lanterna" >/dev/null
printf 'storeFile=release.jks\nstorePassword=%s\nkeyAlias=lanterna\nkeyPassword=%s\n' "$PASS" "$PASS" > "$DIR/release.properties"
chmod 600 "$DIR/release.jks" "$DIR/release.properties"
echo "Release key: $DIR/release.jks (password in release.properties). Back up this folder; never put it in the project."
