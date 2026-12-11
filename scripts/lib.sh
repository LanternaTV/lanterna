# Shared helpers. Source from other scripts.
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
APP_ID=app.lanterna
APK="$ROOT/app/helper/build/outputs/apk/release/helper-release.apk"
export JAVA_HOME="${JAVA_HOME:-$(brew --prefix openjdk@17)/libexec/openjdk.jdk/Contents/Home}"
export ANDROID_HOME="${ANDROID_HOME:-/opt/homebrew/share/android-commandlinetools}"

need_device() {
  [ "$(adb get-state 2>/dev/null)" = device ] || { echo "No projector on adb. Run: adb connect <projector-ip>:5555" >&2; exit 1; }
}
