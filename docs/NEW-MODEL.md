# Help Lanterna support your XGIMI model

Lanterna is built and tested on one projector, the China-firmware RS 30 Ultra Max. Other XGIMI models run similar
software, so a lot may already work, but the details differ: the remote's buttons, the names and screens of XGIMI's
settings, how HDMI inputs are opened. If you own another model, a few minutes of your time is enough to add it.

Nothing below changes your projector. It only reads.

## What helps most

1. **The device info zip** from the script below. This is the big one.
2. **Your remote:** a photo of it, and a list of its buttons in the order you pressed them during the script.
3. **What already works**, if you've tried Lanterna: home screen, button remapping, voice, English settings, inputs.

Then open a **[New model issue](https://github.com/LanternaTV/lanterna/issues/new?template=new-model.yml)** and attach it.

## Option A: the script (best)

You need a computer with [adb](https://developer.android.com/tools/releases/platform-tools) (macOS, Linux, or Windows
with Git Bash or WSL) and the projector on the same Wi-Fi.

1. Turn on network debugging on the projector. If Lanterna is installed, Settings → Device & ADB → ADB does it for
   you. Otherwise look for developer options in XGIMI's settings (often unlocked by clicking the version number several
   times), or search for "XGIMI <your model> ADB".
2. Find the projector's IP address (Settings → Network, or your router's device list).
3. Download [collect-model-info.sh](https://github.com/LanternaTV/lanterna/blob/main/scripts/collect-model-info.sh)
   and run it:

   ```bash
   bash collect-model-info.sh 192.168.1.50
   ```

   Accept the "Allow debugging?" prompt on the projector the first time.
4. It collects the basics on its own, then asks for two things:
   - **Remote buttons:** you get 60 seconds to press every button once, slowly, in the order it shows, then any
     extra buttons, and hold one for two seconds. Write the same order in the issue.
   - **Settings pages:** open an XGIMI settings page with the remote, press Enter on the computer, repeat. Picture,
     sound, projection/keystone, input and system pages are the useful ones. **Skip Wi-Fi and account pages.** Type `q`
     when you're done.
5. It makes a `lanterna-model-<name>-<date>.zip`. Look through it, then attach it to the issue.

### What it collects

- Model, Android and XGIMI UI versions, firmware build, and system properties.
- Installed system apps and the screens XGIMI's apps open (to jump straight to a settings page).
- Remote and input devices, their key layouts, and the raw events your button presses sent.
- HDMI inputs, display modes and video decoders.
- For each settings page you capture: the on-screen text and a screenshot.

It leaves out serial numbers, MAC and Bluetooth addresses, IP addresses, Wi-Fi names and account names. Screenshots
show whatever was on screen, so check them before posting.

## Option B: no computer

If Lanterna installs on your model:

1. Plug in a USB stick, then open **Settings → Device & ADB → Device report** in Lanterna and save it to the stick.
2. Take phone photos of your remote and of each XGIMI settings page (picture, sound, projection, input, system).
3. Attach the report and photos to a [New model issue](https://github.com/LanternaTV/lanterna/issues/new?template=new-model.yml),
   with a list of what works.

## What happens next

The info goes into Lanterna's model support: remote buttons for remapping, English names for your settings pages,
shortcuts that open the right page, and input switching. Expect a test build in the issue to try, and some questions.
Being able to try test builds and report back is the most useful thing you can do after that.
