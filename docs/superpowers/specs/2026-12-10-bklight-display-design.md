# BK Light (ACT1025) as an external display — design

Status: Draft for review
Date: 2026-12-10

## Intent

Support the cheap BK Light LED pixel board (Action, ACT1025, 64×16 RGB,
controlled over BLE by the "iPIXEL Color" app) as an extra screen for the
External display feature. The user already owns one. It is a cheap
additional screen next to the Ulanzi TC001/TC002 and the Android receive
mode, not a replacement.

The display's own firmware is **not** changed. Support lives entirely in the
KiepKeyboard Android app, which speaks the panel's native iPIXEL protocol.
A laptop script proves the protocol on the real panel first.

## Goals

- A BK Light shows the same content as every other external display: live
  typing, messages (send key, word mode, sentence mode), attention, yes/no.
- Any mix of receivers at once: BK Light(s) together with KiepDisplay
  receivers (Ulanzi, Android), or several BK Lights. All show the same
  content.
- Added and removed through the existing "Add display" / paired-displays
  settings. No new settings screen.
- A laptop script (`tools/bklight/`) that verifies connection and protocol
  on the user's panel before any app code is written.

## Non-goals

- Changing the panel firmware.
- Brightness, color or font settings in the app (the panel keeps the
  brightness set with the iPIXEL app; add a setting later if needed).
- Other iPIXEL sizes (32×32, 96×16, …). Code may read the size, but only
  64×16 is built and tested.
- A word-by-word pager or app-driven scrolling.

## Anti-goals

- **Never send the iPIXEL "clear" command `04 00 03 80`.** It wipes all
  stored content and settings in the panel's ROM; it is not a screen clear.
- Never store typed text on the panel: content is always sent to slot 0
  ("don't save"), so a power cycle never brings old text back.
- No change in behavior for existing KiepDisplay receivers.

## Accepted privacy gap (document in `external-display.md`)

The External display design promises bonded, encrypted links and receivers
that clear on disconnect and after an idle timeout. The BK Light can do
neither:

- No pairing or encryption. Anyone nearby with the iPIXEL app can connect
  when the KiepKeyboard is not connected (one central at a time), and the
  link is plain-text BLE.
- The panel does not clear itself when the link drops. When the phone walks
  out of range or the app is killed, **the last text stays on the panel**
  until the panel is switched off or reconnected.

The user explicitly accepted this for a cheap extra screen. The app
mitigates what it can: an app-side idle clear (below) and slot 0 only.

## Protocol summary (from research, to be confirmed by the laptop script)

Sources: lucagoc/pypixelcolor (MIT, most complete), Pupariaa/Bk-Light-AppBypass
(MIT, tested on ACT1025), mx2rel/BK-Light-LED-rx-engine (raw 64×16 frames,
no license file — reimplement, do not copy), cagcoach/ha-ipixel-color
(GPL-3 — read only, do not copy), yewolf.fr blog.

- Advertised name `LED_BLE_…`. Service `0000 00fa`, write characteristic
  `0000fa02-0000-1000-8000-00805f9b34fb`, notify characteristic
  `0000fa03-…` (enable via CCCD). No bonding.
- Short command: `[len LE16 incl. itself][cmd lo][cmd hi][data]`.
  - Set time / device info: `08 00 01 80 HH MM SS 00`; reply byte 4 = device
    type, `0x83` = 64×16 (Pupariaa's ACT1025: `0B 00 01 80 83 06 32 00 00 01 00`).
  - Brightness `05 00 04 80 NN`, power `05 00 07 01 01|00` (not used by the app).
- Data command (text, image): `[totalLen LE16][type 2B][option][payloadSize LE32][CRC32 LE32][00][slot][payload]`.
  15-byte header; payload sent in 12 KiB windows (option `00` first, `02`
  after), each window written in ≤244-byte chunks; wait for the
  `05 00 XX 00 SS` notification per window (SS 0/1 = window ok, 3 = done).
  CRC32 = IEEE (`java.util.zip.CRC32`) over the whole payload, little-endian.
  Slot byte disagreement: pypixelcolor `00 00` (slot 0, don't save) vs
  Pupariaa `00 65` — the laptop script decides.
- Text (type `00 01`), payload:
  `[nChars][00 01 01][anim][speed 0–100][rainbow 0][R G B][bg 00][0 0 0]`
  then per glyph `[op 00 = 8×16][R G B][16 bytes, one per row, bit 0 = leftmost pixel]`.
  Glyphs are drawn by the sender — any character works.
  Animations: 0 static, 1 scroll left, 5 blink.
- Image (type `02 00`): PNG bytes, 64×16. Used for flashes and blank frames.
- Text payloads are tiny (17 bytes per glyph), so a full window/ACK cycle
  is one or two writes; expect ~200–300 ms per update on the ACT1025.

## Presentation on the BK Light

| KiepDisplay frame | BK Light |
| --- | --- |
| `L` live | Static text (anim 0), white, the **tail** of the buffer: last 8 glyphs (64 px / 8 px). Newlines become spaces. Latest frame wins. |
| `M` message | Device-side scroll left (anim 1), white, whole message. Whether it loops or holds is a hardware fact the script reports; accepted either way. |
| `W` word-append | Same as `M` with the full message: the scroll restarts. Deviation from the Ulanzi extension rule, accepted. |
| Attention ×N | Whole panel amber, N times (same on/off rhythm as the Ulanzi), no sound; then the last text is sent again. |
| Yes / No | Whole panel green / red for ~800 ms (Ulanzi `answerFlash`), then the last text is sent again. |
| Idle clear | The app sends a blank frame 10 min after the last text frame (Ulanzi `IDLE_CLEAR_MS` parity). |
| App closes | When the activity really finishes (`isFinishing()`), the app sends one blank frame before closing the link. Not on the recreate after a Settings visit. |

**New text interrupts a flash (user decision).** A BK Light flash is a
sequence of uploads (attention ×3 ≈ 2 s). Any new text frame cancels the
remaining flash steps and is sent at once; typing latency beats a complete
flash. Without new text, the sequence ends by restoring the last text.

Speed for `M`: a named constant, initial value chosen with the laptop
script for readability.

Glyphs: rendered on the phone with an Android system font (bold monospace)
into 8×16 1-bit cells, threshold on alpha. é/ë and other Latin characters
work without bundling a font. The laptop script uses Pillow with any
monospace TTF.

## Approaches considered

1. **Two connection types inside `ExternalDisplay` — chosen.** The mode
   engine (modes, hotkeys, auto-attention rate limit) is untouched and keeps
   handing frames to a list of connections. `Connection` becomes a base with
   two implementations: the current KiepDisplay one and a BK Light one. Each
   receiver handles its own quirks; one source of truth for modes; mixing is
   free because the list already holds several connections.
2. Separate `BkLightDisplay` feature class with its own key listeners —
   rejected: duplicates the mode engine and hotkey wiring, which drift.
3. A bridge device (e.g. ESP32 translating KiepDisplay to iPIXEL) —
   rejected: extra hardware defeats "cheap".

## Design (app)

- **`BkLightProtocol`** (pure Java, no Android imports, JVM-unit-tested):
  builds the short commands, the data-command header with CRC32, window and
  chunk splitting, the text payload from pre-rendered glyph bitmaps, and
  parses the device-info reply and ACK notifications. Unit tests check
  bytes against the published examples (brightness `05 00 04 80 32`,
  Pupariaa's info reply, a CRC32 vector, glyph bit order).
- **Glyph rendering**: a small Android helper (Canvas/Bitmap) turning a
  string into 8×16 bit rows for `BkLightProtocol`. Images for flashes and
  blanks as 64×16 PNGs (`Bitmap.compress`).
- **`ExternalDisplay`**:
  - `Connection` becomes an abstract base with `submitText(type, text)`,
    `submitEffect(effect, count)`, `ready`, `gatt`, `destroy`. The frame is
    passed as (type, text) instead of pre-encoded bytes; the KiepDisplay
    implementation encodes exactly as today.
  - `KiepDisplayConnection` = current code, unchanged behavior.
  - `BkLightConnection`: connect, request MTU 247, discover, enable notify,
    handshake (set time / device info; retry and reconnect on timeout as
    Pupariaa does), then pump with the same single-slot latest-wins pattern.
    A send is complete only after its final ACK. It remembers the last text
    frame to restore after a flash and owns the 10-minute idle-clear timer.
  - Connection choice from the stored name: `LED_BLE_` prefix → BK Light.
    **BK Lights are always dialed directly by stored address with
    autoConnect**, never via the KiepDisplay service scan (their address may
    not pass `isStaticAddress`, and they don't advertise the KiepDisplay
    UUID).
- **Settings "Add display"**: the scan also finds devices whose name starts
  with `LED_BLE_` (a second `ScanFilter` on the name prefix is not
  supported by Android — scan with both a KiepDisplay UUID filter and a
  `0x00FA` service filter, or unfiltered with a name check; builder's
  choice after checking what the panel advertises). Stored as today:
  `address|name`. Several BK Lights are distinguished by their name
  suffix.
- **Docs**: `docs/proposals/external-display.md` gets a BK Light section
  (receiver mapping, deviations, the privacy gap); `AGENTS.md`
  ExternalDisplay bullet mentions the BK Light connection type; README
  mentions the supported panel.

## Laptop script (`tools/bklight/`)

Python + bleak (+ Pillow), `requirements.txt`, mirroring
`UlanziTC002Receiver/tools/send.py`. Commands, each printing the
notifications it receives:

- `scan` — list `LED_BLE_` devices with address, RSSI, advertised services.
- `info` — handshake; print device type (expect `0x83`) and firmware version.
- `text "…" [--scroll] [--speed N] [--slot 0|101]` — send text; time from
  first write to final ACK.
- `blank` / `flash amber|green|red` — 64×16 PNG frames.
- `live` — one frame per stdin line, to feel typing latency.

**Go/no-go checkpoint.** The user runs the script on the panel; results go
into this document's implementation notes before app work starts. Fallbacks
when a finding breaks an assumption (Claude's calls):

- Rotating (resolvable private) address → find the panel by scanning for its
  name, like the `scanBased` Android receivers, instead of dialing the stored
  address.
- Blank PNG doesn't clear → send a static single-space text frame.
- Neither slot byte avoids saving → document it as part of the accepted
  privacy gap and continue.

Questions it must answer, recorded in the design's implementation notes:

1. Handshake works and reports 64×16.
2. Which slot byte works (`00` vs `65`) and that slot 0 content is gone
   after a power cycle.
3. Does `--scroll` loop or hold; readable speed value.
4. Blank PNG frame clears the screen.
5. Latency of one text update and of a flash; behavior under rapid updates.
6. Whether the address is public or random-static, and what the panel
   advertises (for the Android scan filter).

## Left to the builder

- Exact attention on/off timings (match the Ulanzi `delay(80)` rhythm).
- Retry counts and timeouts (start from Pupariaa: 3 tries, 2 s apart, 5 s
  ACK timeout).
- Whether flashes use the image command or a full-color text/DIY frame,
  whichever the script shows is faster.
- Font choice details (typeface, size, baseline) for legible 8×16 glyphs.
