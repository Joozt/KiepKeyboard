# KiepKeyboard
[![Build debug APK](https://github.com/Joozt/KiepKeyboard/actions/workflows/android.yml/badge.svg)](https://github.com/Joozt/KiepKeyboard/actions/workflows/android.yml)
[![Build release AAB](https://github.com/Joozt/KiepKeyboard/actions/workflows/publish.yml/badge.svg)](https://github.com/Joozt/KiepKeyboard/actions/workflows/publish.yml)

Fullscreen typing Android app for hardware USB keyboard. Designed as lightweight portable communication setup for disabled people.

![Screenshot](images/Screenshot.jpg)

[![Get it on Google Play](images/google-play-badge.png)](https://play.google.com/store/apps/details?id=nl.joozt.kiep.keyboard)

For betatesting latest changes apply here: https://play.google.com/apps/internaltest/4699439541078434612


## Who it's for and how it's used

KiepKeyboard turns a phone plus a hardware USB keyboard into a single-purpose communication device. The phone runs locked to one fullscreen text field — no on-screen keyboard, no notifications, nothing else to get lost in. The laser-cut acrylic grid frame (see [Hardware](#hardware)) sits over the keys so that imprecise finger or pointer movements are guided onto one key at a time.

Beyond plain typing, physical keys are repurposed as commands so the user can communicate without leaving the text field: one key plays a **yes** or **no** sound and flashes the screen green or red (for quick caregiver-facing answers), and another **speaks the text aloud** once a sentence is written.

## Features

- **Distraction-free fullscreen editor** — immersive landscape, no system bars; typed text is restored after the app is backgrounded.
- **Yes / No** — dedicated keys play a yes/no sound and briefly flash the screen green/red (the flash can be disabled); an answer interrupts ongoing text-to-speech.
- **Text-to-speech** — speaks the sentence under the cursor (sentences end at `.`, `!`, `?`, or a new line; with the cursor at the end that's the last sentence) or the whole text, in the device language; speech rate and pitch are adjustable, and the feature can be turned off.
- **Abbreviation expansion** — AutoHotKey-style snippets (e.g. `::kkb::KiepKeyboard`) expand as you type; Backspace undoes the last expansion.
- **Adjustable font size** — shrink/grow hotkeys (10–400 sp), remembered between sessions.
- **Battery bar** — on-screen battery level with a configurable low-battery warning that darkens the background.
- **File editing** — a hotkey opens a text file picked via the system file picker (e.g. straight from Dropbox); changes save automatically when leaving the editor. A read-only file opens read-only.
- **External display** — send typed text to nearby displays over Bluetooth (never the internet): live per character, per word, per sentence, or with a send hotkey; an attention key makes displays beep and flash. Supported receivers: the Ulanzi TC001 pixel clock with the custom firmware in [`UlanziReceiver/`](UlanziReceiver/), the Ulanzi TC002 (one row of large text, knob for volume) with the firmware in [`UlanziTC002Receiver/`](UlanziTC002Receiver/), any Android phone or tablet running this app's "KiepKeyboard Display" mode, and — as a cheap extra screen with its stock firmware — the BK Light 64×16 LED panel sold at Action (ACT1025; live mode reads best on it, and it has no pairing or encryption, see [`docs/proposals/external-display.md`](docs/proposals/external-display.md)).
- **Configurable command keys** — every command is remappable from the in-app settings, to any punctuation key or F1–F12 (plus Scroll Lock / Break).
- **In-app settings** — a low-profile button (bottom-right, can be hidden) opens all options.

### Default key mapping

| Key | Action |
| --- | --- |
| `[` | Speak the "no" sound + flash the screen red |
| `]` | Speak the "yes" sound + flash the screen green |
| `\` | Speak the sentence under the cursor aloud (the last sentence when typing at the end); also sends it to connected displays |
| `F9` / `F10` | Decrease / increase the font size |
| `F2` | Open the file for editing (shows the file picker on first use) |
| `Backspace` | Undo the last abbreviation expansion |

All keys are reconfigurable in Settings, and the yes/no, text-to-speech, and battery bar features can each be turned on or off. An abbreviation expands when you finish a word with a space, a newline, or one of `. , ? ! : ;`.

## Lock the phone to the app

A hardware keyboard's Esc/Back key exits the app instantly, which can strand the user on the Android launcher. Enable **app pinning** once per device so a stray keypress cannot leave KiepKeyboard:

1. Settings → Security → More security settings → **App pinning** (naming varies per Android version) → enable, and turn on "Ask for PIN before unpinning".
2. Open KiepKeyboard, open the recent-apps view, tap the app icon above the preview and choose **Pin**.

Unpinning (for the caregiver): hold Back + Recents (or swipe up and hold), then enter the device PIN.

## Hardware
[RL-K7 keyboard](https://www.aliexpress.com/item/4000336069065.html) with laser-cut acrylic glass grid frame overlay for typing support. The grid frame has an integrated phone stand. The keyboard has a modified cable; a short micro-USB OTG cable.

Download the DXF for laser cutting: [Raster_flat_0.21_kerf.dxf](Raster_flat_0.21_kerf.dxf)

![KiepKeyboard render](images/KiepKeyboard_render.jpg)

![KiepKeyboard in use](images/KiepKeyboard_in_use.jpg)

![Grid frame render](images/Grid_frame_render.jpg)

![Grid frame flat render](images/Grid_frame_flat_render.jpg)

![Grid frame flat DXF](images/Grid_frame_flat_DXF.jpg)

![Grid frame flat](images/Grid_frame_flat.jpg)

![USB OTG keyboard cable internal](images/USB_OTG_keyboard_cable_internal.jpg)

![USB OTG keyboard cable](images/USB_OTG_keyboard_cable.jpg)

## Charging
The phone is charged wirelessly through the acrylic glass, using a special designed charging dock. The dock uses the internals of a [Samsung wireless charger](https://www.aliexpress.com/item/33001957782.html).

The STL for 3D printing: [Charge_dock.stl](Charge_dock.stl)

![Charge dock render](images/Charge_dock_render.jpg)

![Charge dock top](images/Charge_dock_top.jpg)

![Charge dock bottom](images/Charge_dock_bottom.jpg)

![Charge dock](/images/Charge_dock.gif)


---
See [KiepProjects](https://github.com/Joozt/KiepProjects) for an overview of all Kiep projects.
