<p align="center"><img src="docs/assets/banner.png" alt="Lanterna" width="560"></p>

<h1 align="center">Lanterna</h1>

<p align="center"><b>An English home screen, remote, voice and settings companion for the XGIMI RS 30 Ultra Max (China firmware).</b><br>
No root. Nothing flashed. Every change can be undone. Free and open source (GPL-3.0).</p>

<p align="center">
<a href="https://github.com/LanternaTV/lanterna/releases/latest"><img src="https://img.shields.io/github/v/release/LanternaTV/lanterna?label=download&color=e63946" alt="Latest release"></a>
<a href="LICENSE"><img src="https://img.shields.io/badge/licence-GPL--3.0-555" alt="GPL-3.0"></a>
<a href="https://ko-fi.com/ursonor99"><img src="https://ko-fi.com/img/githubbutton_sm.svg" alt="Support me on Ko-fi" height="28"></a>
</p>

<p align="center"><a href="https://github.com/LanternaTV/lanterna/releases/latest">Download</a> ·
<a href="docs/SETUP.md">Setup guide</a> · <a href="#features">Features</a> · <a href="#voice-commands">Voice commands</a> ·
<a href="#configuration-reference">Configuration</a> · <a href="#safety-and-undo">Safety</a> · <a href="https://lanternatv.github.io/">Website</a> · <a href="https://ko-fi.com/ursonor99">Support</a></p>

---

The China-market XGIMI RS 30 Ultra Max has a gorgeous picture, but its launcher is Chinese and full of ads, its settings
switch back to Chinese every time they open, the voice button only understands Mandarin, and the remote does what XGIMI
decided. Lanterna began as a fix for one of these projectors and grew into a whole home screen.

**It's an ordinary app.** It replaces the home screen, puts English on XGIMI's own menus, understands what you say in
English, puts your YouTube and continue-watching on Home, and lets every remote button do what you want. Nothing is
rooted or flashed, the firmware stays untouched so official updates keep working, and everything can be undone.

**Not only English.** Lanterna's own screens, the phone remote and the overlay on XGIMI's menus also come in Deutsch,
Français, Español, Italiano, Português, Nederlands and Polski (Settings → Home screen → Language, or 🌐 on the first setup
page). The translations are machine-made; corrections are welcome in [`i18n/`](i18n/). Voice commands stay English.


<p align="center"><img src="docs/assets/shots/cinema.webp" alt="Cinema home screen" width="820"></p>

<table>
<tr>
<td width="50%"><img src="docs/assets/shots/xgimi-menu.webp" alt="XGIMI settings with Lanterna's live English overlay"><br><sub><b>English over XGIMI's Chinese menus</b>: live, on-device</sub></td>
<td width="50%"><img src="docs/assets/shots/pick.webp" alt="Picked for you: something funny under two hours"><br><sub><b>"Something funny under two hours"</b>: three picks, ▶ for more</sub></td>
</tr>
<tr>
<td><img src="docs/assets/shots/title.webp" alt="Title sheet with Trakt rating and actions"><br><sub><b>Continue watching</b>: Trakt progress, opens the episode in Stremio or Nuvio, rate when it ends</sub></td>
<td><img src="docs/assets/shots/quick.webp" alt="Quick panel"><br><sub><b>Quick panel</b>: favourites, volume, brightness, sleep, over anything</sub></td>
</tr>
</table>

## Contents
- [What makes it different](#what-makes-it-different)
- [Install in 5 minutes](#install-in-5-minutes) — minimal setup
- [Features](#features)
  - [Home screen](#home-screen) · [Quick menu](#quick-menu) · [English for XGIMI's settings](#english-for-xgimis-settings)
  - [Remote buttons](#remote-buttons-and-remapping) · [Voice](#voice) · [Movies & shows](#movies--shows)
  - [YouTube](#youtube) · [Phone remote](#phone-remote) · [Picture tools](#picture-and-projector-tools) · [Power & sleep](#power-sleep-and-screensaver)
- [Voice commands](#voice-commands)
- [Configuration reference](#configuration-reference) — every setting, file and key
- [What it doesn't do (yet)](#what-it-doesnt-do-yet) · [Safety and undo](#safety-and-undo) · [Privacy](#privacy)
- [Building from source](#building-from-source) · [Licence and credits](#licence-and-credits)

## What makes it different

Things Lanterna does that, as far as we know, no other Android TV launcher does:

| | |
|---|---|
| **Talk to it like a person** | Hold the mic button and say what you want: *"continue Jailer"*, *"search TizenTube for cooking"*, *"find jazz in VLC"*, *"sleep after this episode"*. Commands are open-ended, not a fixed list: Lanterna searches inside the app you name (or the one on screen), and a language model repairs what the microphone misheard (*"play jailer in new view"* → play *Jailer* in **Nuvio**). Works offline too. |
| **Continue watching that opens where you left off** | Your Trakt progress sits on Home with the episode and percentage, and shows you're partway through appear with their next episode. One press opens that exact episode in **Stremio**, or the show in **Nuvio** with its Resume button ready. When it ends, Lanterna notices, logs it to Trakt and offers a one-press rating. |
| **What's really playing** | Pause any app and a small card shows the video's resolution, HDR type, codec, real frame rate and audio, next to what the projector does to it (picture mode, motion smoothing, super resolution) — with a one-line tip when a setting works against the film. Also in the quick panel. |
| **Your Jellyfin server too** | Connect Jellyfin with a 6-digit Quick Connect code (no typing passwords on the remote). Its Continue watching and Next up join the same rows, mixed with Trakt by when you watched, and one press opens the title in the Jellyfin app with its Resume button ready. Works with or without Trakt. |
| **And Plex, free** | Connect Plex with a plex.tv/link code: no Plex Pass, no Trakt VIP. Your server's On Deck joins the same rows, and a press opens the title's page in the Plex app, where Watch Now lists your server first. |
| **YouTube on the home screen** | *New from subscriptions*, plus optional *Recommended* and *Continue watching*, as rows next to your movies. Plays in SmartTube, TizenTube or any YouTube app; hold OK to pick another. |
| **Search that understands wishes** | *"Something funny under two hours"*, *"a Korean thriller"*, *"90s sci-fi"* → three picks from TMDB and your watchlist, ▶ for three more. Search by remote, voice or your phone's keyboard. |
| **Walks XGIMI's own menu for you** | Pick a setting in English and Lanterna opens XGIMI Settings and moves the cursor to exactly that row, by looking at the screen: it screenshots the menu, finds the cursor, reads the Chinese with on-device OCR and presses ▲ ▼. It never changes a value. |
| **Live English over Chinese menus** | An optional overlay paints colour-matched English over XGIMI's Chinese settings after every key press: labels, values, tooltips, even device names mixed with Chinese. |
| **Remaps the remote** | Every button the firmware delivers can do something else, on a short press and on a hold: apps, HDMI inputs, any XGIMI page, media keys, Lanterna screens. |
| **Phone remote with no app** | Open `lanterna.local` on your phone: D-pad or touchpad, a keyboard that types into any app, voice, seek, backup and restore. Or install the optional Android app for a touchpad with hold-to-speed-up seeking and controls in the notification shade. |
| **Downloads that get through** | If the projector can't reach GitHub, Lanterna looks the address up another way, fetches the voice pack from a mirror and apps from IzzyOnDroid, or installs them from a USB stick, checking every file either way. |
| **Self-healing** | If a layout fails, Home falls back to a simpler one, then to a safe screen. A bug in key handling lets the key through instead of locking the remote. |

And the projector-nerd extras: a **picture score** read from the projector's own registers, **true 4K test patterns**
played as video, a **laser-hours saver** that turns the light off when nothing plays, and a complete English map of
XGIMI's 173 settings.

## Install in 5 minutes

No computer, root or developer options needed: a USB stick is enough. Step-by-step: [docs/SETUP.md](docs/SETUP.md#1-install).

<table><tr>
<td><img src="docs/assets/shots/setup-welcome.webp" alt="Guided setup: welcome"></td>
<td><img src="docs/assets/shots/setup-essentials.webp" alt="Guided setup: essentials in one press"></td>
<td><img src="docs/assets/shots/setup-look.webp" alt="Guided setup: pick a home look"></td>
</tr></table>


**Minimal setup** — a clean English home screen and remote, no accounts:

1. Download `Lanterna-<version>.apk` from the [latest release](https://github.com/LanternaTV/lanterna/releases/latest)
   and copy it into a folder named exactly **`QNYK`** at the top level of a USB stick (XGIMI's File Manager only
   offers to install APKs from that folder). Plug the stick into the projector.
2. Open XGIMI's **File Manager** (资源管理器) → the USB drive → **QNYK**, select the APK and choose **Install** (安装);
   allow File Manager to install apps if asked. (Or, if the projector's ADB is already on: `adb install Lanterna-<version>.apk`.)
3. Open Lanterna. If pressing Home shows XGIMI's Chinese **打开方式** pop-up, pick **Lanterna**, then **始终** ("Always"):

   <img src="docs/assets/shots/home-chooser.webp" alt="XGIMI's Open with pop-up: choose Lanterna, then 始终 (Always)" width="360">
 A guided setup walks you through it with the remote, one screen at a time: one press grants its
   permissions, turns on the key service, makes Lanterna your Home button and pins your apps to English; then it
   picks your time zone from your Wi-Fi country, asks which home look you want, and offers the optional extras.
4. Done. Press Home. (Run it again any time from Settings → Projector setup.)

**Going further** (all optional — see [docs/SETUP.md](docs/SETUP.md)):
- Movies & shows rows and title search: a free **TMDB** key.
- Continue watching across apps, ratings, watchlist: a free **Trakt** app + sign-in with a code on your phone.
- Online voice and smarter understanding: a free **Groq** key.
- Offline voice: the optional **voice pack** (199 MB) from Settings → Voice.
- YouTube subscriptions on Home: your own free **Google** client.
- Weather next to the clock: just pick your city (Open-Meteo, no key).

Keys can be typed with the remote, or dropped in as a `keys.txt` file from a computer — Lanterna imports it the next
time Home opens and deletes it.

## Features

### Home screen

<table><tr>
<td><img src="docs/assets/shots/metro-watching.webp" alt="Metro layout: watching page"><br><sub>Metro: watching</sub></td>
</tr><tr>
<td><img src="docs/assets/shots/classic.webp" alt="Classic layout"><br><sub>Classic</sub></td>
<td><img src="docs/assets/shots/metro-youtube.webp" alt="Metro layout: YouTube page"><br><sub>Metro: YouTube</sub></td>
<td><img src="docs/assets/shots/posters.webp" alt="Posters layout"><br><sub>Posters</sub></td>
</tr><tr>
<td><img src="docs/assets/shots/minimal.webp" alt="Minimal layout"><br><sub>Minimal</sub></td>
<td><img src="docs/assets/shots/metro.webp" alt="Metro layout"><br><sub>Metro</sub></td>
</tr></table>

- **Five layouts**: **Cinema** (default — spotlight art top-right fading into black, content rows), **Posters**,
  **Minimal** (no artwork: a big clock, the weather, Continue watching and your apps), **Metro** (Windows-Phone-style pivot
  pages for watching, YouTube, apps and discover, with giant lowercase headings and one gliding focus frame), and **Classic**
  (the original glowing look with a "Jump back in" banner, now in the Lanterna accent). Optional **Liquid Glass** style: frosted glass
  panels and tiles. The accent colour (lantern red by default) is yours to pick.
- **Top bar**: English settings (projector icon), voice, quick menu and settings buttons, top right, on every layout except Metro.
- **Rows**: Continue watching (Trakt, with episode, % and progress, plus the next episode of shows you're partway
  through), Your apps, YouTube continue watching / subscriptions / recommended, Trending in *your country* (movies and shows made there; set in Settings → Movies & shows → Country, follows your time zone until you pick one, or Off), Trending movies and shows.
- **Spotlight** follows the focused card with TMDB's best text-free backdrop and English title logo.
- **Clock and weather**: 24- or 12-hour, any time zone, optional weather and sunrise/sunset (Open-Meteo).
- **Your apps**: favourites with move, rename, hide, app info and uninstall (user apps only). Apps you install later
  are added automatically. XGIMI's Chinese app names are shown in English.
- **All apps**: 8-column grid with Shown / Hidden / A–Z.
- **Metro tabs**: press Home while on Home to hop between *watching → youtube → apps → discover*.
- **Opening animation**: a paper lantern drops, lights up and opens into Home — once per power-on, any key skips it.
- **Accent colours** (16, lantern red by default), **motion** (Classic, Smooth, Cinematic, Off) and **focus style**
  (Ring, Soft glow, Lift).
- **Default setup**: save how Home looks now, and go back to it any time.

### Quick menu
Opens over whatever is playing (Menu key on Home, the remote's SHORTCUT key by default, the phone remote or voice).
- **Hold the SHORTCUT key for brightness or iris**: tap it for the quick menu, hold it and the brightness (or iris)
  control comes straight up over your movie. No digging through XGIMI's menus to dim a dark scene.
- **Now playing** mini player: previous, play/pause, next, full screen, close picture-in-picture.
- **Favourites**: 4 tiles; hold OK on any tile to pin it. Empty slots fill with what you use most.
- **Volume · Brightness · Sleep** in one row (OK on volume to adjust with ◀ ▶; brightness opens XGIMI's control;
  sleep picks 30–120 min or *after this*).
- **Tabs**: sound, picture, inputs, connect, system — moving onto a tab shows it.
- **3D**: Off, Top-bottom or Side-by-side for the video that's playing (XGIMI's own switch; it turns off when the
  video stops).
- Stays open when a tile opens one of XGIMI's pop-ups (Bluetooth, Wi-Fi, sound output), and remembers its tab.
- Two looks: flat Metro, or frosted glass for every other layout.

### English for XGIMI's settings

<table><tr>
<td><img src="docs/assets/shots/english.webp" alt="Lanterna's English map of XGIMI settings"><br><sub>The English map: search, pin, open the exact row</sub></td>
<td><img src="docs/assets/shots/xgimi-page.webp" alt="XGIMI picture correction page with English overlay"><br><sub>XGIMI's own page, painted in English</sub></td>
</tr></table>

- **Settings in English**: XGIMI's whole settings tree — 173 rows in 7 categories — with Chinese labels,
  explanations, options and geometry warnings. Search in English or Chinese; pin what you use.
- **Walk to the row**: choose any row and Lanterna opens XGIMI Settings from its main menu and puts the cursor on it
  (OCR + ▲ ▼ only). Sub-pages keep working because it arrives the same way you would.
- **Live English overlay** (optional, on by default): colour-matched English painted over XGIMI's Chinese settings,
  updated after each key press. About 740 phrases, with tolerance for OCR misreads and look-alike characters. The
  English matches the size of the original, long lines wrap inside their row, and badges and device names stay as
  they are, with only the Chinese replaced.
- **English in your apps**: pins every app you install to English, so the region lock can't switch them back.
- **System language and time zone**: English UI where the firmware allows, and a real local time zone instead of
  China time — both reversible. On China firmware the system language itself stays Chinese (the firmware switches it
  back), so XGIMI's own apps stay Chinese; Lanterna, your apps and XGIMI's settings (the overlay) are in English.

### Remote buttons and remapping
- Remap any button the firmware delivers (except the arrows and OK, so you can always navigate), on a **short press**
  and a **hold** (600 ms).
- Actions: open any app; HDMI 1/2, input source, Wi-Fi, Bluetooth, picture mode, picture settings, keystone,
  auto-correct, brightness, iris, tilt shift, sound output, sound effects, about projector, screen mirroring, file
  manager, XGIMI's quick menu and settings; Lanterna's quick panel, settings in English, voice, movies & shows;
  media keys (play/pause, next, previous, rewind, fast-forward — sent to the active player, even in picture-in-picture);
  picture-in-picture full screen / close; Back, Home, Recents, Notifications, Power menu; or block the button.
- Defaults: left app button → SmartTube, right app button → Nuvio, SHORTCUT → quick panel, hold SHORTCUT →
  brightness or iris.
- **Button tester** shows every button by name. **Pause** turns all mappings off without deleting them.
- **Knows your remote**: buttons show by name for the projector's own remote, and on one Lanterna doesn't know yet
  you can **name a button** yourself. The button you're setting up never does its normal job meanwhile.
- Built-in fixes: push-to-talk on the voice button without the key repeating into the app underneath; Back opens
  Artemis' own menu during game streaming; the first press wakes the picture when it's off.

### Voice
- **Hold the mic button and talk.** Offline on the projector (optional voice pack) or online (Groq Whisper, or any
  OpenAI-style service), with automatic fallback.
- **Smarter understanding** (online): a language model rewrites misheard commands and titles into ones that work.
- **Mic choice**: the remote's mic or the projector's own.
- When a search box is open, speech types into it.
- **Searches the app you're in**: "search Dune" inside Nuvio searches Nuvio; inside TizenTube or SmartTube it
  searches there. A bare title works too if the remote clipped "search".
- See [all voice commands](#voice-commands).

### Movies & shows

<p align="center"><img src="docs/assets/shots/pick.webp" alt="Picked for you" width="640"></p>

- **TMDB** for discovery, search, details and art; **Trakt** for continue watching, history, up next, ratings and
  watchlist.
- **Title sheet** over any app: rate 1–10, watchlist, mark watched, open in your player.
- **Search** with the remote, your voice or your phone's keyboard.
- **Pick something for me**: "something funny under two hours", "a Korean thriller", "90s sci-fi" — three picks,
  ▶ for three more. With Groq it understands free-form wishes.
- **Finish detection**: when a movie or episode ends, a one-press rating prompt and Trakt history.
- **Pause card**: title, rating, cast and "ends at" when you pause.
- Opens titles in **Nuvio**, **Jellyfin** or **Plex** (titles on your server) or any app that handles Stremio-style links.

### Get apps
- **Settings → Get apps** installs or updates apps that work well with Lanterna — SmartTube, TizenTube, Nuvio,
  Artemis, Nightjar, LeanKeyboard, LocalSend and Obtainium — straight from each developer's official GitHub releases.
- Every download is checked before Android's installer sees it: GitHub's published SHA-256, the package name, and
  the developer's signing certificate (pinned in the app). Android still asks you to confirm each install.
- It shows what's installed and when an update is out. For automatic updates, install Obtainium.
- **Behind a blocked network**: if GitHub can't be looked up, Lanterna asks a public DNS service (Cloudflare or
  Google), falls back to the developer-signed copy on IzzyOnDroid, or installs an APK you put on a USB stick or in
  Download, still checking the signature. If a download fails it says why and offers **Try again**.

### YouTube

<p align="center"><img src="docs/assets/shots/youtube.webp" alt="YouTube continue watching on Home" width="640"></p>

- **Official** (your own Google client): *New from subscriptions* on Home.
- **Optional TV sign-in** (unofficial, user-supplied): *Recommended* and *Continue watching*.
- Plays in **SmartTube**, **TizenTube** or any YouTube app you choose; hold OK to pick another.

### Phone remote
- Open **`http://lanterna.local:8765`** on a phone on the same Wi-Fi and pair with a 6-digit code (or scan the QR in
  Settings). Installs to the phone's home screen like an app.
- D-pad or one-finger touchpad, Back, Home, volume, mute, play/pause, seek slider, quick panel, brightness, iris,
  picture mode, now playing.
- **Keyboard** that types into the focused box on the projector — including apps the TV keyboard struggles with.
- **Voice** using your phone's speech recognition.
- **Download / restore** your Lanterna settings.
- **Optional Android app**: `Lanterna-Remote-*.apk` on the [releases page](https://github.com/LanternaTV/lanterna/releases/latest).
  Swipe or click touchpad with Back/Home in the corners, hold-to-speed-up seeking and scrubbing, controls in the
  notification shade and a Quick Settings tile, the phone's volume keys, and a side panel on a foldable's inner screen.
  Pairs with the same 6-digit code.

### Picture and projector tools

<p align="center"><img src="docs/assets/shots/picture-check.webp" alt="Picture check: a score with findings and fixes" width="640"></p>

- **Picture check**: a 0–100 score with findings and fixes, for a dark or a bright room.
- **Test patterns**: alignment grid, focus, 4K pixel detail, sharpness, overscan, grey steps, colour bars, HDR10 and
  Dolby Vision test clips — plus any videos you add.
- **Dolby Vision setup**: works out the screen size and gain to enter in XGIMI's Dolby Vision settings from your
  picture's size, your screen and the iris, and shows how to check it on the test clips.
- **Remove keystone** (digital only, asks first; the lens motors are never moved).
- **Power-on source**, **ADB on/off**, **device report**, **backup and restore**, **apps that may install updates**.

### Power, sleep and screensaver
- **Sleep timer** (30–120 min, or any time by voice), **sleep after this**, **sleep now**.
- **When idle**: Lanterna pictures (Wikimedia featured photos — nature, aerial, art, space), XGIMI's screensaver,
  any installed screensaver, or **picture off** to save laser hours.
- **Start on Lanterna** after power-on (XGIMI's boot ignores the Home choice; Lanterna takes over afterwards).
- **Open last app on power-on** (optional).
- **English-only voice**: optionally switches XGIMI's Chinese Baidu assistant off after each start-up.

## Voice commands

| Say | Does |
|---|---|
| *pause · play · next · previous* | Media control |
| *play Dune · watch The Bear · continue Jailer · open Interstellar in Nuvio* | Opens the title in your movie app (checks Continue watching first) |
| *search YouTube for lofi beats · play cricket highlights on YouTube* | YouTube search in your YouTube app |
| *search TizenTube for cooking · find jazz in VLC · search X* (in an app) | Search inside that app |
| *pick something for me · suggest a funny movie under two hours · surprise me* | Picker |
| *search the web for X · open wikipedia dot org* | Your browser |
| *HDMI one · HDMI two · input source* | Inputs |
| *volume up · volume 30 · mute* | Volume |
| *sleep in 45 minutes · sleep after this episode · cancel sleep timer · sleep now* | Sleep |
| *picture mode · keystone · iris · brightness · tilt shift · sound output · Bluetooth · Wi-Fi · screen mirroring · about* | Opens that XGIMI page |
| *auto correct* (explicit words only — it moves the picture) | XGIMI auto-correct |
| *open <any app> · go home · go back · quick panel* | Navigation |

## Configuration reference

### Settings (Lanterna → Settings)
- **Home screen**: choose home app · layout · accent colour · style · English over XGIMI settings · opening animation ·
  weather · motion · focus style · default setup · when idle · idle timer · screensaver pictures · info card when
  paused (and per app) · start on Lanterna · projector turns on to · background · 24-hour clock · remote hints ·
  inputs row · open last app on power-on · shortcut tiles · hidden apps · time zone · reset home layout.
- **Remote keys**: remap remote buttons (add/change/delete, pause) · button tester.
- **Voice**: voice button · keep voice ready · offline voice pack · microphone & commands · online voice · API key ·
  service (URL + model) · smarter understanding · fall back to on-projector voice · English only (Baidu off).
- **Movies & shows**: player app · country (local trending rows, YouTube region) · TMDB key · Trakt app · import keys · Trakt account · hidden items · refresh.
- **YouTube**: Google app · official account · TV sign-in · use TV rows · refresh.
- **App actions**: which app "YouTube" means · web browser · movie player · apps that can install updates · search
  method per app (automatic, YouTube, web, Android TV search, in-app, custom link with `{q}`, none).
- **Phone remote**: on/off · connect a phone (QR) · address · paired phones.
- **Device & ADB**: language · ADB · device report · about · diagnostics · credits · support.
- **Restore & undo**: back up · restore · default home app · key service · time zone · system language · ADB · XGIMI apps.
- **Setup & repair**: the five setup steps with Apply/Undo · English keyboard · keep ADB on · ADB now.

### Files (in `Android/data/app.lanterna/files/` on the projector)
| File | Purpose |
|---|---|
| `keys.txt` | One `key=value` per line: `tmdb`, `trakt_id`, `trakt_secret`, `groq`, `youtube_id`, `youtube_secret`, `youtube_tv_id`, `youtube_tv_secret`. Imported and deleted when Home opens. |
| `voice_api_key.txt` | Online voice key (alternative to `groq=`). |
| `canary/` | The offline voice pack (downloaded from Settings, or `adb push`ed). |
| `patterns/` | Your own test-pattern videos. |
| `lanterna-backup.json` | The backup Restore reads first. Every backup is also saved to `Download/Lanterna/`, which survives uninstalling; after a reinstall, Restore finds the newest one there. |

## What it doesn't do (yet)

- **Mostly one projector.** Built and tested on the RS 30 Ultra Max with Chinese firmware (Android 14). The RS30 Pro
  Flagship has first support from an owner's report; other XGIMI models may work in parts. Own a different one?
  [Here's how to help add it](docs/NEW-MODEL.md).
- **XGIMI's settings stay Chinese underneath.** The English overlay is painted on top and catches up a second or two
  after each press.
- **No app store listing.** You install it from a USB stick (APK in a `QNYK` folder) or adb, and update it the same way.
- **Metro has no top bar.** Its shortcuts live on its own pages.
- **YouTube recommendations use an unofficial sign-in** that could stop working.

## Safety and undo
Lanterna only uses standard Android mechanisms and XGIMI's own pages:
- It **never** disables or uninstalls XGIMI system apps, never writes picture settings (it opens XGIMI's own controls;
  the one exception is the quick panel's 3D switch, which uses XGIMI's own call and resets when the video stops),
  never moves the lens, zoom or focus motors, never writes the power-on source, never remaps the arrows or OK, and
  never flashes, roots or touches system partitions.
- Every change it makes — default Home, key service, per-app English, system language, time zone, ADB, keyboard,
  screensaver, the optional Baidu switch, digital keystone reset — has an **undo** under Settings → Restore & undo or
  Setup & repair.
- Uninstalling Lanterna gives the Home button back to XGIMI.

### The two powerful things it uses
- **ADB (the projector's own debugging connection).** Lanterna uses it to give itself permissions during setup and for a
  few projector controls. On this firmware ADB has **no password**: while it's on, any device or app on your Wi-Fi could
  take full control of the projector. So Lanterna switches it on only for the seconds it needs, and a watchdog switches
  it off again even if something goes wrong; if the app was interrupted, ADB is switched off the next time it starts.
  It stays on only if you turn on **Keep ADB on** yourself (you'll be warned). The phone remote can never switch it on.
- **The key service (an accessibility service).** It can see what's on screen and press buttons — remapping, voice,
  the English overlay and the row locator need that. Screen contents are read on the projector (on-device text
  recognition) and are never sent anywhere.

### Phone remote
- Pairing needs the 6-digit code shown on the projector; after repeated wrong codes, pairing pauses for 15 minutes.
- It answers only to its own address (so other websites can't talk to it), never reads password fields back to the
  phone, and "Forget this phone" revokes that phone on the projector too.
- Its backup download leaves out your API keys and sign-ins. Turn the phone remote off in Settings → Phone remote if you
  don't use it.

## Privacy
- No account, no ads, no analytics. Nothing leaves the projector unless you set up a service. (Google's usage reporting
  that comes bundled with ML Kit text recognition is removed from the app.)
- Lanterna contacts only the services you configure: TMDB, Trakt, Groq (or your chosen voice service), Google/YouTube,
  Open-Meteo, Wikimedia (screensaver pictures) and GitHub (the optional voice pack download).
- Online voice sends the clip recorded while you hold the button, plus the titles on your Home screen so names are
  heard correctly.
- Voice recordings, trace files and logs (which can show what you watched or asked for) are kept only while
  **Diagnostics** is on, and are deleted when you turn it off.
- Backups saved on the projector contain your keys and sign-ins — treat them like a password. Phone pairings are never
  included, and restoring a backup can't switch ADB on.

## Building from source
Requirements: JDK 17 and the Android SDK (platform 34, build-tools 34).

```bash
scripts/app-build.sh                                   # local build, creates a local signing key on first run
scripts/make-release-key.sh                            # once: your private release key (outside the project)
LANTERNA_SIGNING=~/.lanterna-release/release.properties scripts/release.sh   # signed release + secret scan
```

The app is 32-bit (armeabi-v7a), minSdk 28, targetSdk 34. Package: `app.lanterna`.

## Support

Lanterna is free and always will be. If it made your projector better, you can buy me a coffee on
[Ko-fi](https://ko-fi.com/ursonor99). Bug reports and pull requests help just as much.

## Licence and credits
Lanterna is free software under the **GNU GPL v3.0** (see `LICENSE`).
**Additional permission (GPLv3 §7):** you may combine Lanterna with Google ML Kit text recognition and the ONNX
Runtime / sherpa-onnx libraries and distribute the result, as long as the rest stays under the GPL.

Built with sherpa-onnx (Apache-2.0), NVIDIA Canary 180M Flash (CC-BY-4.0), ONNX Runtime (MIT), Google ML Kit text
recognition, Open-Meteo weather (CC-BY 4.0). This product uses the TMDB API but is not endorsed or certified by TMDB.
Lanterna is independent and is not made, endorsed or supported by XGIMI.
