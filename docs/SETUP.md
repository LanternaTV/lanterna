# Lanterna setup

Lanterna is a home screen and helper for the **XGIMI RS 30 Ultra Max (China firmware)**. Everything below is optional:
the home screen, quick menu, English settings, remote buttons and HDMI shortcuts work with no accounts and no keys.

Lanterna has no account, no ads and no tracking. Every key you add stays on your projector. It is only sent to the
service it belongs to.

## 1. Install

### With a USB stick (easiest, no computer needed on the projector side)

1. Download `Lanterna-<version>.apk` from the [latest release](https://github.com/LanternaTV/lanterna/releases/latest).
2. On the USB stick (FAT32 or exFAT), make a folder named exactly **`QNYK`** at the top level and copy the APK into
   it. XGIMI's File Manager only offers to install APKs that are in this folder; anywhere else the APK doesn't show
   as an app.
3. Plug the stick into the projector's USB port. If a **快速打开U盘文件** ("Quickly open USB drive files") pop-up
   appears, choose **全部文件** ("All files"); otherwise open **File Manager** (资源管理器) on XGIMI's home screen
   and choose the USB drive.
4. Open the **QNYK** folder, select the APK (green Android icon) and choose **Install** (安装). The red text only
   says the app isn't from XGIMI's store. If the projector asks whether File Manager may install apps, allow it (允许).
5. Open **Lanterna** from XGIMI's app list. The guided setup takes it from there: one press gives Lanterna its
   permissions, turns on its key service, makes it your Home button and sets your apps to English. Then it asks for
   your time zone and a home screen look.

### If a Chinese "打开方式" pop-up appears when you press Home

After installing or updating, XGIMI may ask which home screen to use. Select **Lanterna**, then **始终** ("Always").
(仅此一次 = "just once", 取消 = "cancel", 极米桌面 = XGIMI's own home.)

<img src="assets/shots/home-chooser.webp" alt="XGIMI's Open with pop-up: choose Lanterna, then 始终 (Always)" width="420">

### With a computer (if the projector's ADB is already on)

```
adb connect <projector-ip>:5555
adb install Lanterna-<version>.apk
```
Then open Lanterna and follow the setup screens.

### Updating

Install the new APK the same way (in the USB stick's `QNYK` folder, or `adb install -r`); your settings stay. If you built Lanterna yourself,
uninstall that copy first: builds signed with a different key can't update each other.

### Removing

Uninstall Lanterna from XGIMI's app settings, or `adb uninstall app.lanterna`. The Home button goes back to XGIMI's
own home screen.

## 2. Adding keys (all optional)

You can type each key with the remote under **Settings**. The easier way is from a computer:

1. Make a text file called `keys.txt` with one line per key, for example:
   ```
   tmdb=your_tmdb_key
   trakt_id=your_trakt_client_id
   ```
2. Copy it to the projector:
   ```
   adb push keys.txt /sdcard/Android/data/app.lanterna/files/keys.txt
   ```
3. Press Home. Lanterna imports the keys, shows what it found, and **deletes the file**.

| What it unlocks | Service (free) | Where to get it | keys.txt line | In Settings |
|---|---|---|---|---|
| Movie and show rows, posters, "play Dune" by voice | TMDB | themoviedb.org → Settings → API → API key | `tmdb=` | Movies & shows → TMDB key |
| Continue watching, watchlist, ratings | Trakt | trakt.tv/oauth/applications → New app, redirect `urn:ietf:wg:oauth:2.0:oob` | `trakt_id=` (and `trakt_secret=` if shown) | Movies & shows → Trakt app, then Trakt account → Sign in |
| Online voice (faster, more accurate) | Groq | console.groq.com → API Keys | `groq=` | Voice → API key |
| Offline voice (no internet) | — | Settings → Voice → Offline voice pack (199 MB download) | – | Voice |
| YouTube subscriptions row | Google Cloud | console.cloud.google.com → new project → enable YouTube Data API v3 → OAuth client, type "TVs and Limited Input devices" | `youtube_id=` and `youtube_secret=` | YouTube → Google app, then Official account → Sign in |
| Weather next to the clock | Open-Meteo | no key needed | – | Home → Weather → choose your city |

Signing in to Trakt or YouTube shows a short code on the projector. Enter it on your phone. No password is typed on
the projector.

Offline voice works without any key once the optional voice pack is downloaded (Settings → Voice).

## 3. Phone remote

Settings → Phone remote → On. Open the address it shows on a phone on the same Wi-Fi. Then type the 6-digit code
that appears on the projector. You get a remote, a keyboard and a voice button.

## 4. Backups

Settings → Back up settings saves everything to `Download/Lanterna` on the projector. That includes your keys and
sign-ins. Treat the backup file like a password: don't share it or upload it.

## 5. If something doesn't work

- Settings → Device report saves a read-only report (model, firmware, inputs). Send it with your question.
  It contains no keys.
- A key shows "invalid": re-copy it with no spaces.
- XGIMI firmware updates can change their settings pages. The English settings then fall back to opening the page
  without moving the cursor to the setting.
