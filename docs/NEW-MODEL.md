# Help Lanterna support your XGIMI model

Lanterna is built and tested on one projector, the China-firmware RS 30 Ultra Max. Other XGIMI models run similar
software, so a lot may already work, but the details differ: the remote's buttons, the names and screens of XGIMI's
settings, how HDMI inputs are opened. If you own another model, a few minutes of your time is enough to add it.

Nothing below changes your projector. It only reads.

## The easy way: from the projector (no computer)

Install Lanterna (see [SETUP.md](SETUP.md)), then open **Settings → Device & ADB → Help support your model**.

1. **Collect details.** Model, firmware, apps, XGIMI's screens, inputs and remote layouts. About 20 seconds.
2. **Record remote buttons.** Press every button once, slowly: up, down, left, right, OK, back, volume up, volume
   down, mic, then every other button, with home and settings/menu last. Hold one of them for 2 seconds. Skip power.
   While it records, buttons do nothing else, except a few the projector handles itself: if one opens a screen,
   press Back once and Lanterna returns to the recording page. Hold **Back for 3 seconds** when you're done.
3. **Capture settings pages.** Lanterna opens XGIMI's settings. Move around the pages you use (picture, sound,
   projection, input, system): each new page is saved as text and a picture, with a small "saved page" note.
   **Skip Wi-Fi and account pages.** Leave settings (Back or Home) when you're done.
4. **Save zip.** It goes to internal storage (the **Download** folder, visible in XGIMI's File Manager) and to a USB
   stick if one is plugged in.

Get it onto your phone: open the [phone remote](../README.md) (Settings → Phone remote), tap **☰ → Download model
info**. Or copy it from the USB stick.

Then open a **[New model issue](https://github.com/LanternaTV/lanterna/issues/new?template=new-model.yml)** (the
projector shows a QR code for it), and attach the zip, a photo of your remote, and what already works.

Serial numbers, MAC/IP addresses, network, device and account names are left out. In the settings pictures they're
covered over (the projector reads each picture first), and the location page isn't saved. Have a quick look at the
pictures before posting anyway.

## If Lanterna won't install: from a computer

You need a computer with [adb](https://developer.android.com/tools/releases/platform-tools) (macOS, Linux, or Windows
with Git Bash or WSL) and the projector on the same Wi-Fi.

1. Turn on network debugging on the projector: look for developer options in XGIMI's settings (often unlocked by
   clicking the version number several times), or search for "XGIMI <your model> ADB". Note its IP address.
2. Download [collect-model-info.sh](https://github.com/LanternaTV/lanterna/blob/main/scripts/collect-model-info.sh)
   and run `bash collect-model-info.sh 192.168.1.50` (your projector's address). Accept "Allow debugging?" on the
   projector.
3. It collects the basics, then gives you 60 seconds for the remote buttons (same order as above) and lets you
   capture settings pages: open a page with the remote, press Enter on the computer, `q` when done.
4. Attach the zip it makes to a [New model issue](https://github.com/LanternaTV/lanterna/issues/new?template=new-model.yml).

## What happens next

The info goes into Lanterna's model support: remote buttons for remapping, English names for your settings pages,
shortcuts that open the right page, and input switching. Expect a test build in the issue to try, and some questions.
Being able to try test builds and report back is the most useful thing you can do after that.
