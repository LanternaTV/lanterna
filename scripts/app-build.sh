#!/usr/bin/env bash
# Build the release APK. Signed with the local development key (app/keystore, created on first run),
# or with your private release key when LANTERNA_SIGNING=/path/to/release.properties is set.
set -euo pipefail
source "$(dirname "$0")/lib.sh"
cd "$ROOT/app"
# Local development key (never used for public releases): created on first run with a random password,
# kept in keystore/keystore.properties next to it. Release builds use LANTERNA_SIGNING instead.
if [ ! -f keystore/lanterna-dev.jks ]; then
  mkdir -p keystore
  PASS="$(openssl rand -hex 16)"
  "$JAVA_HOME/bin/keytool" -genkeypair -keystore keystore/lanterna-dev.jks -alias lanterna-dev -keyalg RSA -keysize 2048 \
    -validity 10000 -storepass "$PASS" -keypass "$PASS" -dname "CN=Lanterna (development)" >/dev/null
  printf 'storeFile=lanterna-dev.jks\nstorePassword=%s\nkeyAlias=lanterna-dev\nkeyPassword=%s\n' "$PASS" "$PASS" > keystore/keystore.properties
  echo "Created app/keystore/lanterna-dev.jks – keep it: updates must be signed with the same key."
fi
[ -x ./gradlew ] || gradle wrapper --gradle-version 8.10.2 -q
./gradlew -q assembleRelease
echo "APK: $APK"
