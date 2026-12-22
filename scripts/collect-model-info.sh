#!/usr/bin/env bash
# Collects what Lanterna needs to support another XGIMI model, into one folder and a .zip you can attach to a
# "New model" issue. Read-only: it changes nothing on the projector.
#
# Needs: a computer with adb (Android platform-tools), and the projector on the same Wi-Fi with network
# debugging on (or plugged in by USB). Works on macOS and Linux; on Windows use Git Bash or WSL.
#
#   bash collect-model-info.sh 192.168.1.50      # the projector's IP address
#   bash collect-model-info.sh                   # if it's the only adb device (USB)
#
# Left out on purpose: serial numbers, MAC/Bluetooth addresses, IP addresses, Wi-Fi names, account names.
# Still, look through the folder before you post it, especially the settings-page screenshots.
set -uo pipefail

ADB=(adb)
if [ -n "${1:-}" ]; then
  T="$1"; [[ "$T" == *:* ]] || T="$T:5555"
  adb connect "$T" >/dev/null 2>&1
  ADB=(adb -s "$T")
fi
a() { "${ADB[@]}" "$@" 2>/dev/null </dev/null; }   # </dev/null: adb shell would otherwise eat your answers to the prompts
sh_() { a shell "$@" | tr -d '\r'; }

if [ "$(sh_ echo ok)" != "ok" ]; then
  echo "Can't reach the projector over adb. Check network debugging is on and accept the prompt on screen."; exit 1
fi

MODEL=$(sh_ getprop ro.xgimi.modelname); [ -z "$MODEL" ] && MODEL=$(sh_ getprop ro.product.model)
SAFE=$(echo "$MODEL" | tr -c 'A-Za-z0-9._-' '_' | sed 's/_*$//')
OUT="lanterna-model-${SAFE:-unknown}-$(date +%Y%m%d-%H%M)"
mkdir -p "$OUT/pages"
echo "Collecting from: $MODEL  →  $OUT/"

# Anything that identifies one particular projector or your home network is dropped.
PRIVATE='serial|serialno|mac|addr|bssid|ssid|ipaddr|\.ip\]|hostname|uuid|imei|meid|iccid|device_?id|android_id|wifi.*(name|interface)|bt\.name|bluetooth.*name|dhcp|net\.dns|gsm\.|ril\.|wlan|ethaddr|boot\.cpuid|\.hw_id|chipid|ro\.boot\.ethmac|ro\.boot\.wifimac|ro\.boot\.btmac'

{
  echo "# Model";            sh_ getprop ro.xgimi.modelname
  echo "# Product";          sh_ getprop ro.product.model; sh_ getprop ro.product.device; sh_ getprop ro.product.board
  echo "# Android";          sh_ getprop ro.build.version.release; sh_ getprop ro.build.version.sdk
  echo "# XGIMI UI version"; sh_ getprop ro.xgimi.gmui.version
  echo "# Firmware";         sh_ getprop ro.build.display.id
  echo "# Region/locale";    sh_ getprop persist.sys.locale; sh_ getprop ro.product.locale
  echo "# ABI";              sh_ getprop ro.product.cpu.abilist
} > "$OUT/summary.txt"

sh_ getprop | grep -viE "$PRIVATE" > "$OUT/props.txt"

# Packages and the screens XGIMI's apps expose (lets us open settings pages directly).
sh_ pm list packages -s -f | sed 's/^package://' | sort > "$OUT/packages-system.txt"
sh_ pm list packages -3 | sed 's/^package://' | sort > "$OUT/packages-user.txt"
sh_ cmd package resolve-activity --brief -c android.intent.category.HOME -a android.intent.action.MAIN > "$OUT/home.txt"
: > "$OUT/xgimi-activities.txt"
for p in $(sh_ pm list packages | sed 's/^package://' | grep -iE 'xgimi|settings|tvinput|hdmi|source|keystone|projector|voice|assistant' | sort); do
  echo "== $p" >> "$OUT/xgimi-activities.txt"
  sh_ dumpsys package "$p" | grep -E "^\s+[0-9a-f]+ $p/|Action: \"|Category: \"" | sed 's/^ *//' | sort -u >> "$OUT/xgimi-activities.txt"
done

# Remote control: devices, their key layouts, and which keys each one can send.
sh_ getevent -lp > "$OUT/input-devices.txt"
sh_ dumpsys input | grep -E "Identifier|KeyLayoutFile|KeyCharacterMapFile|Name:" > "$OUT/input-layouts.txt"
mkdir -p "$OUT/keylayouts"
for kl in $(sh_ dumpsys input | grep -oE 'KeyLayoutFile: [^ ]+' | awk '{print $2}' | sort -u); do
  sh_ cat "$kl" > "$OUT/keylayouts/$(basename "$kl")"
done

# HDMI inputs, displays, video decoders.
sh_ dumpsys tv_input > "$OUT/tv-inputs.txt"
sh_ dumpsys display | grep -iE "mode|DisplayDeviceInfo|refresh|hdr" | grep -viE "$PRIVATE" | head -200 > "$OUT/display.txt"
sh_ dumpsys media.player | grep -iE "decoder|codec" | head -200 > "$OUT/codecs.txt"
sh_ settings list global | grep -viE "$PRIVATE" | cut -c1-200 > "$OUT/settings-global.txt"
sh_ settings list system | grep -viE "$PRIVATE" | cut -c1-200 > "$OUT/settings-system.txt"

# Remote buttons, live: what each physical button actually sends.
echo
echo "REMOTE BUTTONS: point the remote at the projector. When you press Enter here, you'll have 60 seconds."
echo "Press each button ONCE, slowly, in this order, and write the same order in the issue:"
echo "  up, down, left, right, OK, back, volume up, volume down, mic/voice, then every other button on the remote"
echo "  (shortcut, focus, input, app keys...), with home and menu/settings last, and HOLD one of them for 2 seconds."
echo "  Skip power (it may turn the projector off). Buttons still do their normal job here; press Back if a screen opens."
read -r -p "Ready? Press Enter, then start pressing buttons... " _ || true
a shell timeout 60 getevent -lt > "$OUT/remote-presses.txt" 2>/dev/null || a shell 'getevent -lt & sleep 60; kill $!' > "$OUT/remote-presses.txt"
sh_ logcat -d -s WindowManager:V InputDispatcher:V | tail -300 > "$OUT/key-log.txt"
echo "Recorded $(grep -c 'EV_KEY' "$OUT/remote-presses.txt" 2>/dev/null || echo 0) key events."

# XGIMI settings pages: the text on each page (for English names) and a screenshot.
echo
echo "SETTINGS PAGES: open an XGIMI settings page on the projector with the remote, then press Enter here."
echo "Do as many pages as you like (picture, sound, projection/keystone, input, system...). Type q then Enter to finish."
echo "Skip Wi-Fi and account pages: they show your network and account names."
n=0
while true; do
  read -r -p "Page $((n + 1)) open? [Enter = capture, q = done] " ans || break
  [ "$ans" = "q" ] && break
  [ "$n" -ge 60 ] && { echo "That's plenty, stopping at 60 pages."; break; }
  n=$((n + 1)); f=$(printf "%02d" "$n")
  sh_ dumpsys activity activities | grep -E "mResumedActivity|topResumedActivity" | head -1 > "$OUT/pages/$f-screen.txt"
  sh_ uiautomator dump /sdcard/lanterna-page.xml >/dev/null
  a shell cat /sdcard/lanterna-page.xml > "$OUT/pages/$f-text.xml"
  a exec-out screencap -p > "$OUT/pages/$f.png"
  a shell rm -f /sdcard/lanterna-page.xml
  echo "  saved page $f: $(grep -oE '[A-Za-z0-9_.]+/[A-Za-z0-9_.$]+' "$OUT/pages/$f-screen.txt" | head -1)"
done

# Last pass over every text file: blank out any MAC/Bluetooth or IP address and the projector's own name that slipped through.
find "$OUT" -type f \( -name '*.txt' -o -name '*.xml' -o -name '*.kl' \) -print0 | while IFS= read -r -d '' t; do
  sed -E -i.bak -e 's/([0-9A-Fa-f]{2}[:-]){5}[0-9A-Fa-f]{2}/xx:xx:xx:xx:xx:xx/g' \
    -e 's/(^|[^0-9.])(10|172|192|100)\.[0-9]{1,3}\.[0-9]{1,3}\.[0-9]{1,3}([^0-9.]|$)/\1x.x.x.x\3/g' \
    -e 's/^(device_name|bluetooth_name|lock_screen_owner_info)=.*/\1=(removed)/' "$t" && rm -f "$t.bak"
done

zip -qr "$OUT.zip" "$OUT" 2>/dev/null || tar -czf "$OUT.tar.gz" "$OUT"
echo
echo "Done. Look through $OUT/ (especially pages/*.png), then attach $( [ -f "$OUT.zip" ] && echo "$OUT.zip" || echo "$OUT.tar.gz") to a"
echo "\"New model\" issue: https://github.com/LanternaTV/lanterna/issues/new?template=new-model.yml"
