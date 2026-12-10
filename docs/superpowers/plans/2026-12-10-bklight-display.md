# BK Light (ACT1025) External Display Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Let the KiepKeyboard app drive a stock BK Light 64×16 LED panel as one more external display, mixed freely with KiepDisplay receivers.

**Architecture:** A laptop script proves the panel's native iPIXEL BLE protocol first (go/no-go checkpoint). Then `ExternalDisplay.Connection` becomes an abstract base with two implementations, the current KiepDisplay one and a new `BkLightConnection`. A pure-Java `BkLightProtocol` does all byte packing and is unit-tested against golden bytes from the script.

**Tech Stack:** Python 3 + bleak + Pillow (laptop); Java 17, Android BLE GATT, JUnit 4 (app). No new app dependencies.

**Spec:** `docs/superpowers/specs/2026-12-10-bklight-display-design.md`

## Global Constraints

- Never send `04 00 03 80` (iPIXEL "clear" — wipes panel ROM). Not in the script, not in the app.
- Content always goes to the "don't save" slot recorded at the checkpoint (expected slot 0).
- No change in behavior for KiepDisplay receivers (Ulanzi TC001/TC002, Android receive mode).
- No new Gradle dependencies; Java 17 source level; `minSdk` 24.
- Port only from MIT sources (pypixelcolor, Bk-Light-AppBypass), with a one-line attribution comment where logic is ported. Never copy from ha-ipixel-color (GPL-3) or BK-Light-LED-rx-engine (no license file).
- BK Light is recognized by advertised name prefix `LED_BLE_`.
- Live tail = last 8 glyphs; messages scroll left on the device; text color white `FF FF FF`.
- Idle clear 10 min after the last text frame; blank on real app exit (`isFinishing()`), not on recreate.
- New text cancels a running flash immediately.
- Commits as the repo's configured git identity, no AI attribution lines.

## Review Focus

1. **Message longer than the glyph limit** (a 300-character sentence): the text payload's glyph count must not overflow its count field — cap at `MAX_GLYPHS` (255) glyphs, never crash. Test in Task 3.
2. **Characters outside the BMP or not in the font** (emoji, `😀`): split by code point, never split a surrogate pair; the renderer draws whatever the font gives (possibly blank). Test in Task 3 (`liveTail`, `glyphs`).
3. **Panel off or out of range at app start, or drops mid-send**: no crash, `busy` never stays stuck (ACK timeout resets it), KiepDisplay receivers keep working; on reconnect the last text is restored. Manual check in Task 6.
4. **Fast typing in character mode**: latest frame wins, nothing queues up, typing in the app is never blocked by the panel. Manual check in Task 6.
5. **Empty buffer** (user deletes everything in character mode): panel goes blank, not stuck on the old tail. Test in Task 3 (`liveTail("")`), manual in Task 6.

---

### Task 1: Laptop protocol script

**Files:**
- Create: `tools/bklight/bklight.py`
- Create: `tools/bklight/requirements.txt` (`bleak>=0.22`, `Pillow>=10`)

**Interfaces:**
- Produces: golden hex from `python tools/bklight/bklight.py dump`, used by Task 3's tests. Function names mirror Task 3's Java: `set_time`, `windows`, `chunks`, `text_payload`, `live_tail`, `device_type`, `ack_status`.

Follow the style of `UlanziTC002Receiver/tools/send.py` (docstring with usage, asyncio, bleak). Constants from the spec's protocol summary: service `000000fa-0000-1000-8000-00805f9b34fb`, write `0000fa02-…`, notify `0000fa03-…`, chunk 244, window 12 KiB, ACK timeout 5 s.

- [ ] **Step 1: Write `selftest` with assertions first**

```python
def selftest():
    assert set_time(12, 34, 56) == bytes.fromhex("080001800c223800")
    assert zlib.crc32(b"123456789") == 0xCBF43926
    w = windows(TYPE_IMAGE, b"123456789", slot=0)
    assert len(w) == 1 and w[0][:15] == bytes.fromhex("1800 0200 00 09000000 2639f4cb 00 00".replace(" ", ""))
    big = windows(TYPE_IMAGE, bytes(12 * 1024 + 1), slot=0)
    assert [p[4] for p in big] == [0x00, 0x02] and big[1][5:13] == big[0][5:13]
    assert live_tail("hallo allemaal") == "allemaal"
    assert live_tail("hallo\nwereld") == "o wereld"
    assert live_tail("") == ""
    assert ack_status(bytes.fromhex("0500020003")) == 3 and ack_status(b"\x01") == -1
    assert device_type(bytes.fromhex("0b00018083063200000100")) == 0x83
    print("selftest ok")
```

- [ ] **Step 2: Run, expect failure**

Run: `python -I tools/bklight/bklight.py selftest`
Expected: `NameError` / not implemented.

- [ ] **Step 3: Implement packing functions** (port layout from pypixelcolor, MIT): `set_time(h,m,s)`, `windows(type2, payload, slot)` (header `[totalLen LE16][type 2B][option][payloadSize LE32][CRC32 LE32][00][slot]`, option `00` first window, `02` after; size and CRC of the whole payload), `chunks(packet, 244)`, `glyph_rows(ch)` (Pillow, monospace TTF, 8×16, bit 0 = leftmost), `text_payload(text, animation, speed, rgb)`, `live_tail(text)` (newline → space, last 8 code points), `device_type(reply)` (byte 4, `-1` if short), `ack_status(note)` (`SS` of `05 00 XX 00 SS`, else `-1`), `blank_png()` / `color_png(rgb)` (64×16 PNG via Pillow).

- [ ] **Step 4: Implement BLE commands** — `scan` (all `LED_BLE_` devices: address, RSSI, advertised service UUIDs, address type if bleak exposes it), `info` (enable notify, `set_time`, print reply, device type, firmware `04 00 05 80`), `text "…" [--scroll] [--speed N] [--slot N]` (print elapsed ms first write → final ACK), `blank`, `flash amber|green|red [--count N]` (color, blank, repeat, then restore given `--restore "text"`), `live` (one static tail frame per stdin line, print latency), `dump` (print hex of `windows(TYPE_TEXT, text_payload("Aé", 1, 50, white), slot)` and of the `A` glyph rows). `--address` skips scanning. Write with response; wait for ACK per window; on timeout reconnect and retry up to 3 times, 2 s apart.

- [ ] **Step 5: Run selftest, expect pass**

Run: `python -I tools/bklight/bklight.py selftest`
Expected: `selftest ok`

- [ ] **Step 6: Commit**

```bash
git add tools/bklight
git commit -m "BK Light: laptop protocol script"
```

### Task 2: Hardware checkpoint (user runs, go/no-go)

**Files:**
- Modify: `docs/superpowers/specs/2026-12-10-bklight-display-design.md` (new `## Implementation notes` section)

**Interfaces:**
- Produces for Tasks 3–6: slot byte, scroll behavior + speed constant, blank method (PNG or static space), flash method (PNG vs text), panel address type, what the panel advertises (service `0x00FA`? name in scan response?), golden `dump` hex.

Human step — the implementer stops here and asks the user to run these with the panel on and the iPIXEL app closed:

- [ ] **Step 1:** `pip install -r tools/bklight/requirements.txt`, then `python tools/bklight/bklight.py scan` and `… info`. Expect device type `0x83`. Record address, address type, advertised services.
- [ ] **Step 2:** `… text "Hallo é ë" --slot 0`, power-cycle the panel, note whether the text returns. Repeat with `--slot 101` only if slot 0 fails to show.
- [ ] **Step 3:** `… text "ik wil graag koffie" --scroll --speed N` for a few N; note loop vs hold and the most readable N.
- [ ] **Step 4:** `… blank`; `… flash amber --count 3 --restore "test"`; `… flash green`. Note whether blank clears and the per-step latency.
- [ ] **Step 5:** `… live`, type a few lines fast; note latency and whether lag builds up.
- [ ] **Step 6:** `… dump`; paste output into the notes.
- [ ] **Step 7: Go/no-go.** Apply the spec's fallbacks (rotating address → scan by name; blank fails → static single space; slot always saved → document as privacy gap). Stop and report to the user if the handshake or text upload does not work at all.
- [ ] **Step 8: Commit**

```bash
git add docs/superpowers/specs/2026-12-10-bklight-display-design.md
git commit -m "BK Light: record hardware checkpoint results"
```

### Task 3: `BkLightProtocol` (pure Java)

**Files:**
- Create: `AndroidApp/app/src/main/java/nl/joozt/kiep/keyboard/BkLightProtocol.java`
- Test: `AndroidApp/app/src/test/java/nl/joozt/kiep/keyboard/BkLightProtocolTest.java`

**Interfaces:**
- Produces (package-private `final class`, static methods, no Android imports):
  - constants `CHUNK_SIZE = 244`, `WINDOW_SIZE = 12 * 1024`, `TAIL_GLYPHS = 8`, `MAX_GLYPHS = 255`, `DEVICE_TYPE_64X16 = 0x83`, `SLOT` (from checkpoint), `SCROLL_SPEED` (from checkpoint), `ANIMATION_STATIC = 0`, `ANIMATION_SCROLL_LEFT = 1`, `WHITE = 0xFFFFFF`, `NAME_PREFIX = "LED_BLE_"`, `SERVICE_UUID`, `WRITE_UUID`, `NOTIFY_UUID` (`java.util.UUID`), `TYPE_TEXT`, `TYPE_IMAGE` (2-byte arrays)
  - `static byte[] setTime(int hour, int minute, int second)`
  - `static List<byte[]> windows(byte[] type, byte[] payload)` — header + window data per window, slot `SLOT`
  - `static List<byte[]> chunks(byte[] packet)` — ≤ `CHUNK_SIZE` pieces
  - `static byte[] textPayload(List<byte[]> glyphRows, int animation, int speed, int rgb)` — each element 16 bytes, row-major, **bit 7 = leftmost** (natural `Bitmap` order); this method reverses bits to the wire's bit-0-leftmost; caps at `MAX_GLYPHS`
  - `static List<String> glyphs(String text)` — one string per code point, `\n` → space
  - `static String liveTail(String text)` — last `TAIL_GLYPHS` code points of `glyphs(text)` joined
  - `static int deviceType(byte[] reply)` — byte 4 unsigned, `-1` if too short
  - `static int ackStatus(byte[] notification)` — `SS`, `-1` if not `05 00 XX 00 SS`

- [ ] **Step 1: Write the failing tests** (JUnit 4, same style as `TTSTest`)

```java
// helpers: hex(String) parses hex to byte[]; slotHex() = String.format("%02x", BkLightProtocol.SLOT)
@Test public void setTimeMatchesPublishedLayout() {
    assertArrayEquals(hex("080001800c223800"), BkLightProtocol.setTime(12, 34, 56)); }
@Test public void singleWindowHeaderCarriesSizeAndCrc() {
    byte[] w = BkLightProtocol.windows(BkLightProtocol.TYPE_IMAGE, "123456789".getBytes(US_ASCII)).get(0);
    assertArrayEquals(hex("1800020000090000002639f4cb00" + slotHex()), Arrays.copyOf(w, 15)); }
@Test public void laterWindowsUseOption02AndWholePayloadCrc() { /* 12*1024+1 bytes → 2 windows; w.get(0)[4]==0, w.get(1)[4]==2; bytes 5..12 equal */ }
@Test public void chunksNeverExceed244() { /* 1000-byte packet → 5 chunks, concatenation equals input */ }
@Test public void textPayloadMatchesLaptopScript() { /* textPayload of the 'A' and 'é' rows recorded at the checkpoint, ANIMATION_SCROLL_LEFT, 50, WHITE → equals the dump payload hex */ }
@Test public void textPayloadCapsAt255Glyphs() { /* 300 blank glyphs → glyph count field 255, length = header + 255 glyph blocks */ }
@Test public void glyphBitsAreReversedToBit0Leftmost() { /* row 0x80 (leftmost pixel) → wire 0x01 */ }
@Test public void liveTailKeepsLastEightCodePoints() {
    assertEquals("allemaal", BkLightProtocol.liveTail("hallo allemaal"));
    assertEquals("o wereld", BkLightProtocol.liveTail("hallo\nwereld"));
    assertEquals("", BkLightProtocol.liveTail(""));
    assertEquals("abcdefg😀", BkLightProtocol.liveTail("xxabcdefg😀")); }
@Test public void ackAndDeviceTypeParsing() {
    assertEquals(3, BkLightProtocol.ackStatus(hex("0500020003")));
    assertEquals(-1, BkLightProtocol.ackStatus(hex("01")));
    assertEquals(0x83, BkLightProtocol.deviceType(hex("0b00018083063200000100"))); }
```

- [ ] **Step 2: Run, expect fail**

Run: `cd AndroidApp && ./gradlew test --tests nl.joozt.kiep.keyboard.BkLightProtocolTest`
Expected: compilation failure (`BkLightProtocol` missing).

- [ ] **Step 3: Implement `BkLightProtocol`** — CRC via `java.util.zip.CRC32`, little-endian via `ByteBuffer.order(LITTLE_ENDIAN)`, code points via `String.codePoints()`. Class comment cites pypixelcolor (MIT) for the layout and warns never to send `04 00 03 80`.

- [ ] **Step 4: Run, expect pass**

Run: `cd AndroidApp && ./gradlew test --tests nl.joozt.kiep.keyboard.BkLightProtocolTest`
Expected: all pass.

- [ ] **Step 5: Commit**

```bash
git add AndroidApp/app/src/main/java/nl/joozt/kiep/keyboard/BkLightProtocol.java AndroidApp/app/src/test/java/nl/joozt/kiep/keyboard/BkLightProtocolTest.java
git commit -m "BK Light: protocol packing with unit tests"
```

### Task 4: Split `ExternalDisplay.Connection` (no behavior change)

**Files:**
- Modify: `AndroidApp/app/src/main/java/nl/joozt/kiep/keyboard/ExternalDisplay.java` (inner `Connection` at ~L401, `sendFrame`, `sendEffect`, `destroy`, `connectAll`)
- Modify: `FullscreenActivity.java:175`, `FileEditorActivity.java:290` (`destroy` call)

**Interfaces:**
- Produces:
  ```java
  abstract static class Connection {          // nested in ExternalDisplay, package-private
      BluetoothGatt gatt; String name; boolean scanBased; boolean ready;
      abstract BluetoothGattCallback callback();
      abstract void submitText(byte type, String text);   // type = 'M' | 'W' | 'L'
      abstract void submitEffect(byte effect, int count); // effect = 1 attention | 2 yes | 3 no
      void destroy(boolean finishing) { if (gatt != null) gatt.close(); }
  }
  ```
  constants `TYPE_MESSAGE`, `TYPE_WORD`, `TYPE_LIVE`, `EFFECT_ATTENTION`, `EFFECT_YES`, `EFFECT_NO` become package-private so `BkLightConnection` can read them.
  `public void destroy(boolean finishing)` replaces `destroy()`; activities call `externalDisplay.destroy(isFinishing())`.
- `KiepDisplayConnection` (inner, non-static, extends `Connection`) = today's code; it encodes `type + UTF-8` and `[effect, count]` itself.

- [ ] **Step 1:** Make the split; `sendFrame(type, text)` calls `connection.submitText(type, text)` for each connection; `sendEffect(effect, count)` likewise; `connectGatt(..., connection.callback(), ...)`.
- [ ] **Step 2: Verify build, tests and lint**

Run: `cd AndroidApp && ./gradlew test lint assembleDebug`
Expected: BUILD SUCCESSFUL, no new lint warnings.

- [ ] **Step 3: Manual smoke** with any KiepDisplay receiver (Ulanzi or Android receive mode): live typing, send key, attention, yes/no work as before.
- [ ] **Step 4: Commit**

```bash
git add AndroidApp/app/src/main/java/nl/joozt/kiep/keyboard/ExternalDisplay.java AndroidApp/app/src/main/java/nl/joozt/kiep/keyboard/FullscreenActivity.java AndroidApp/app/src/main/java/nl/joozt/kiep/keyboard/FileEditorActivity.java
git commit -m "ExternalDisplay: connection base class for more receiver types"
```

### Task 5: `BkLightConnection`

**Files:**
- Create: `AndroidApp/app/src/main/java/nl/joozt/kiep/keyboard/BkLightConnection.java`
- Modify: `ExternalDisplay.java` `connectAll` (choose type by `BkLightProtocol.NAME_PREFIX`)

**Interfaces:**
- Consumes: `ExternalDisplay.Connection` (Task 4), `BkLightProtocol` (Task 3).
- Produces: `BkLightConnection(Handler handler, Runnable onConnectionChanged)` extends `ExternalDisplay.Connection`; `ExternalDisplay.connectAll` creates one for names starting with `LED_BLE_` and dials it directly with `autoConnect = true` (or, if the checkpoint found a rotating address, sets `scanBased`: then `ExternalDisplay.startScanIfNeeded` also needs a `BkLightProtocol.SERVICE_UUID` filter — or a name match if the panel doesn't advertise it — and `BkLightConnection` must close its GATT and call back into the scan on disconnect, like `KiepDisplayConnection` does).

Behavior (all on the main `Handler`, like the existing connection):
- Connect → `requestMtu(247)` → discover → enable notify on `NOTIFY_UUID` (CCCD `01 00`) → write `setTime(now)` → `ready = true` on the reply (log the device type; warn, don't refuse, if not `0x83`) → resend the last text if any.
- Rendering: `static byte[] renderGlyph(String glyph)` (private) draws on an 8×16 `ALPHA_8` `Bitmap` with `Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)`, text size fit to 16 px height, alpha ≥ 128 = on; 16 bytes, bit 7 leftmost. Flash/blank images: 64×16 `Bitmap` filled with the color, `compress(PNG)` — or a static-space text frame if the checkpoint said blank PNG doesn't clear.
- `submitText(type, text)`: `L` → `textPayload(liveTail(text), ANIMATION_STATIC, 0, WHITE)`; `M`/`W` → `textPayload(glyphs(text), ANIMATION_SCROLL_LEFT, SCROLL_SPEED, WHITE)`. Remember it as `lastText` for restore. Cancels any running flash. Restart the 10-minute idle timer (`IDLE_CLEAR_MS = 10 * 60 * 1000`), which on expiry sends blank and forgets `lastText`.
- `submitEffect(effect, count)`: builds a step list — attention: (amber `0xFFB000`, blank) × count, 80 ms apart after each ACK; yes/no: green `0x009800` / red `0xBE0000` for 800 ms — then restore `lastText` (or blank).
- Pump: single pending text slot (latest wins) has priority over flash steps; one window in flight; next window or step after `ackStatus` 0/1/3; 5 s ACK timeout resets `busy`, disconnects and lets autoConnect reconnect (Pupariaa's retry: max 3 tries, 2 s apart).
- `destroy(finishing)`: if `finishing && ready`, write blank and close the GATT after its final ACK or 1 s, whichever first; else close at once.

- [ ] **Step 1:** Implement, with a class comment citing Bk-Light-AppBypass (MIT) for the retry/handshake approach.
- [ ] **Step 2: Verify build, tests and lint**

Run: `cd AndroidApp && ./gradlew test lint assembleDebug`
Expected: BUILD SUCCESSFUL.

- [ ] **Step 3: Commit**

```bash
git add AndroidApp/app/src/main/java/nl/joozt/kiep/keyboard/BkLightConnection.java AndroidApp/app/src/main/java/nl/joozt/kiep/keyboard/ExternalDisplay.java
git commit -m "BK Light: connection with live, message, flash and idle clear"
```

### Task 6: Add-display scan + docs

**Files:**
- Modify: `SettingsActivity.java` `scanForDisplays` (~L527)
- Modify: `docs/proposals/external-display.md`, `AGENTS.md` (ExternalDisplay bullet), `README.md`

**Interfaces:**
- Consumes: `BkLightProtocol.NAME_PREFIX`, `BkLightProtocol.SERVICE_UUID`.

- [ ] **Step 1:** Scan filters become a list of two `ScanFilter`s (OR): KiepDisplay `SERVICE_UUID` and `BkLightProtocol.SERVICE_UUID` — if the checkpoint showed the panel advertises `0x00FA`. Otherwise scan without filters and keep only results with the KiepDisplay UUID or a name starting with `LED_BLE_` (Settings is foreground, unfiltered scan is fine there). Name from the scan record when `getDevice().getName()` is null. Stored as today: `address|name`.
- [ ] **Step 2: Verify**

Run: `cd AndroidApp && ./gradlew test lint assembleDebug`
Expected: BUILD SUCCESSFUL.

- [ ] **Step 3: Manual hardware check** (first time the BK Light runs in the app): "Add display" lists the BK Light and an Ulanzi/Android receiver; add both; remove works. Then: character mode tail; send key scrolls; attention ×3 cut short by typing; yes/no; delete all text → panel blank; panel off at app start, then on → connects and shows the last text; back out of the app → panel blanks; return from Settings → panel does **not** blank; the KiepDisplay receiver shows the same content throughout. Fix anything found in `BkLightConnection` before moving on.

- [ ] **Step 4: Docs.** `external-display.md`: a BK Light section — receiver mapping table from the spec, deviations (no beep, `W` restarts scroll, phone-side idle clear and exit blank), the **accepted privacy gap** (no pairing/encryption, text stays on the panel when the link drops), the ROM-wipe command warning, checkpoint findings, and a status note at the top. `AGENTS.md`: ExternalDisplay bullet mentions `BkLightConnection`/`BkLightProtocol` and `tools/bklight/`. `README.md`: the BK Light as a supported cheap display.
- [ ] **Step 5: Commit**

```bash
git add AndroidApp/app/src/main/java/nl/joozt/kiep/keyboard/BkLightConnection.java AndroidApp/app/src/main/java/nl/joozt/kiep/keyboard/SettingsActivity.java docs/proposals/external-display.md AGENTS.md README.md
git commit -m "BK Light: add-display scan and documentation"
```
