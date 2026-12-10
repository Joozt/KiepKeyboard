#!/usr/bin/env python3
"""Laptop probe for the BK Light (Action ACT1025, 64x16) LED panel, stock iPIXEL firmware.

Byte layouts ported from lucagoc/pypixelcolor (MIT); retry approach from
Pupariaa/Bk-Light-AppBypass (MIT). NEVER send 04 00 03 80: that iPIXEL
"clear" wipes the panel's stored content and settings, it is not a screen clear.

  python tools/bklight/bklight.py selftest                 packing self-check, no BLE
  python tools/bklight/bklight.py scan                     list LED_BLE_ panels
  python tools/bklight/bklight.py info                     handshake: device type + firmware
  python tools/bklight/bklight.py text "Hallo" [--scroll] [--speed N] [--slot N]
  python tools/bklight/bklight.py blank                    all-black 64x16 PNG
  python tools/bklight/bklight.py flash amber|green|red [--count N] [--restore TEXT]
  python tools/bklight/bklight.py live                     one static tail frame per stdin line
  python tools/bklight/bklight.py preview "Hallo"            ASCII preview of the glyphs, no BLE
  python tools/bklight/bklight.py gen-font --ttf DejaVuSans-Bold.ttf   write the app's BkLightFont.java
  python tools/bklight/bklight.py dump                     hex of a fixed text frame (golden bytes)

Common options: --address AA:BB:..  (skip scanning), --slot N (default 0).
"""
import argparse
import asyncio
import io
import struct
import sys
import time
import zlib

SERVICE = "000000fa-0000-1000-8000-00805f9b34fb"
WRITE = "0000fa02-0000-1000-8000-00805f9b34fb"
NOTIFY = "0000fa03-0000-1000-8000-00805f9b34fb"
NAME_PREFIX = "LED_BLE_"
CHUNK = 244
WINDOW = 12 * 1024
ACK_TIMEOUT = 5.0
TAIL_GLYPHS = 8
MAX_GLYPHS = 255
TYPE_TEXT = b"\x00\x01"
TYPE_IMAGE = b"\x02\x00"
WHITE = (0xFF, 0xFF, 0xFF)
COLORS = {"amber": (0xFF, 0xB0, 0x00), "green": (0x00, 0x98, 0x00), "red": (0xBE, 0x00, 0x00)}
FONT = "C:/Windows/Fonts/consolab.ttf"


# --- packing (mirrors BkLightProtocol.java) -----------------------------------

def set_time(h, m, s):
    return bytes([8, 0, 1, 0x80, h, m, s, 0])


def windows(type2, payload, slot=0):
    """Data command split in 12 KiB windows; size and CRC always describe the whole payload."""
    crc = zlib.crc32(payload) & 0xFFFFFFFF
    out = []
    for i, pos in enumerate(range(0, len(payload), WINDOW)):
        body = type2 + bytes([0x00 if i == 0 else 0x02]) + struct.pack("<II", len(payload), crc) \
            + bytes([0x00, slot]) + payload[pos:pos + WINDOW]
        out.append(struct.pack("<H", len(body) + 2) + body)
    return out


def chunks(packet, size=CHUNK):
    return [packet[i:i + size] for i in range(0, len(packet), size)]


def glyphs(text):
    return [" " if c == "\n" else c for c in text]  # Python str iterates code points


def live_tail(text):
    return "".join(glyphs(text)[-TAIL_GLYPHS:])


def reverse_bits(b):
    return int(f"{b:08b}"[::-1], 2)


_font = None
_top = 0
INK_PROBE = "ÉÅÖgjpqy|"  # tallest accent to deepest descender must fit the 16 rows


def glyph_rows(ch):
    """8x16 cell, 16 bytes, natural order: bit 7 = leftmost pixel.

    Hinted 1-bit rendering (fontmode "1"), not a threshold on antialiased
    pixels: thresholding made round letters lopsided."""
    global _font, _top
    from PIL import Image, ImageDraw, ImageFont
    if _font is None:
        for size in range(24, 6, -1):
            _font = ImageFont.truetype(FONT, size)
            _, top, _, bottom = _font.getbbox(INK_PROBE)
            if bottom - top <= 16 and _font.getlength("M") <= 8.5:
                _top = top
                break
    img = Image.new("1", (8, 16), 0)
    draw = ImageDraw.Draw(img)
    draw.fontmode = "1"
    x = round((8 - _font.getlength(ch)) / 2)
    draw.text((x, -_top), ch, fill=1, font=_font)
    rows = bytearray()
    for y in range(16):
        v = 0
        for x in range(8):
            if img.getpixel((x, y)):
                v |= 0x80 >> x
        rows.append(v)
    return bytes(rows)


_strip_font = None
TTF = None  # --ttf: DejaVuSans-Bold.ttf rendered at CAP_H; None = the TC002 receiver's Font.h
CAP_H = 10
BASELINE = 13  # caps end on row 12, descenders use rows 13..15
GAP = 1  # px between glyphs
SPACE_W = 3
LEFT_ALIGN = False
DUTCH = [chr(c) for c in range(32, 127)] + list("¡¿ÀÁÂÃÄÅÆÇÈÉÊËÌÍÎÏÑÒÓÔÕÖØÙÚÛÜÝßàáâãäåæçèéêëìíîïñòóôõöøùúûüýÿ€")


def _render_ttf(path, cap):
    """Same method as UlanziTC002Receiver/tools/gen-font.py, with a configurable cap height."""
    from PIL import Image, ImageDraw, ImageFont

    def cap_height(font):
        img = Image.new("L", (64, 64), 0)
        draw = ImageDraw.Draw(img)
        draw.fontmode = "1"
        draw.text((8, 40), "H", font=font, fill=255, anchor="ls")
        rows = [y for y in range(64) if any(img.getpixel((x, y)) > 127 for x in range(64))]
        return rows[-1] - rows[0] + 1

    font = next(f for f in (ImageFont.truetype(path, size) for size in range(6, 40)) if cap_height(f) >= cap)
    out = {}
    for ch in DUTCH:
        adv = max(1, round(font.getlength(ch)))
        img = Image.new("L", (adv + 8, 16), 0)
        draw = ImageDraw.Draw(img)
        draw.fontmode = "1"  # hinted 1-bit: thresholding antialiased pixels made round letters lopsided
        draw.text((0, BASELINE), ch, font=font, fill=255, anchor="ls")
        cols = [x for x in range(img.width) if any(img.getpixel((x, y)) > 127 for y in range(16))]
        if not cols:  # space: fixed width, no ink
            out[ord(ch)] = (SPACE_W, [0] * 16)
            continue
        # Trimmed to the ink: the strip adds a fixed GAP, so letter spacing is even
        left, width = cols[0], min(16, cols[-1] - cols[0] + 1)
        out[ord(ch)] = (width, [sum(1 << x for x in range(width) if img.getpixel((left + x, y)) > 127) for y in range(16)])
    return out


def strip_font():
    """Bitmap font, 16 rows: {codepoint: (width, rows)}, rows[y] bit x = pixel (x, y)."""
    global _strip_font
    if _strip_font is None:
        if TTF:
            _strip_font = _render_ttf(TTF, CAP_H)
        else:
            import pathlib
            import re
            src = (pathlib.Path(__file__).resolve().parents[2] / "UlanziTC002Receiver/src/Font.h").read_text(encoding="utf-8")
            _strip_font = {int(cp): (int(w), [int(r) for r in rows.split(",")])
                           for cp, w, rows in re.findall(r"\{(\d+), (\d+), \{([\d, ]+)\}\}", src)}
    return _strip_font


def strip(text):
    """Proportional rendering: list of 16-bit column masks (bit y = row y), 1 px gap between glyphs."""
    font = strip_font()
    cols = []
    for ch in glyphs(text):
        width, rows = font.get(ord(ch), font[ord("?")])
        cols += [sum(1 << y for y in range(16) if rows[y] >> x & 1) for x in range(width)] + [0] * GAP
    # No trailing gap: static text wider than 64 px is paged by the panel, one stray column costs a page
    return cols[:-GAP] if GAP and cols else cols


def strip_cells(cols):
    """Cut a column strip into 8-px cells (16 bytes each, bit 7 = leftmost); the last one padded."""
    cells = []
    for i in range(0, len(cols), 8):
        part = cols[i:i + 8] + [0] * (8 - len(cols[i:i + 8]))
        cells.append(bytes(sum(0x80 >> x for x in range(8) if part[x] >> y & 1) for y in range(16)))
    return cells


def paged(text):
    """Word-wrap into 64-px pages, each centered and padded to exactly 8 cells, so the
    panel's own paging of wide static text breaks between words. A word wider than
    64 px is cut into 64-px pieces."""
    space = [0] * (SPACE_W + 2 * GAP)
    pages, line = [], []
    for word in text.split():
        w = strip(word)
        while len(w) > 64:
            if line:
                pages.append(line)
                line = []
            pages.append(w[:64])
            w = w[64:]
        if line and len(line) + len(space) + len(w) > 64:
            pages.append(line)
            line = []
        line = line + space + w if line else w
    if line:
        pages.append(line)
    out = []
    for page in pages:
        left = (64 - len(page)) // 2
        out += [0] * left + page + [0] * (64 - left - len(page))
    return out


def cells_for(text, font_name, tail=False, pages=False):
    if pages:
        return strip_cells(paged(text))
    if font_name == "dejavu":
        cols = strip(text)
        if tail:
            cols = cols[-64:]
            if LEFT_ALIGN:
                cols = cols + [0] * (64 - len(cols))  # the panel centers short text; pad so letters stay put
        return strip_cells(cols)
    g = glyphs(live_tail(text) if tail else text)
    return [glyph_rows(c) for c in g]


JAVA_FONT = "AndroidApp/app/src/main/java/nl/joozt/kiep/keyboard/BkLightFont.java"


def gen_font(check):
    """Write the app's copy of the strip font, so the panel looks the same from the phone."""
    import pathlib
    font = strip_font()
    cps = sorted(font)
    rows = "\n".join("            {" + ", ".join(str(r if r < 32768 else r - 65536) for r in font[cp][1]) + "}, // "
                     + (repr(chr(cp)) if cp != 0x5C else "backslash") for cp in cps)
    text = f"""package nl.joozt.kiep.keyboard;

// Generated by: python -I tools/bklight/bklight.py gen-font --ttf DejaVuSans-Bold.ttf
// Do not edit. DejaVu Sans Bold 2.37 (Bitstream Vera license + public domain), FreeType-hinted
// 1-bit rendering, {CAP_H} px caps on rows {BASELINE - CAP_H}..{BASELINE - 1}, descenders below.
// Glyphs are trimmed to their ink; ROWS[i][y] bit x = pixel (x, y), x = 0 leftmost.
final class BkLightFont {{
    static final int[] CODEPOINTS = {{{", ".join(str(cp) for cp in cps)}}};
    static final byte[] WIDTHS = {{{", ".join(str(font[cp][0]) for cp in cps)}}};
    static final short[][] ROWS = {{
{rows}
    }};

    private BkLightFont() {{
    }}
}}
"""
    out = pathlib.Path(__file__).resolve().parents[2] / JAVA_FONT
    if check:
        sys.exit(0 if out.exists() and out.read_text(encoding="utf-8") == text else "BkLightFont.java is stale: run gen-font")
    out.write_text(text, encoding="utf-8", newline="\n")
    print("wrote", out, len(cps), "glyphs")


def preview(text, font_name="dejavu"):
    cells = cells_for(text, font_name)
    for y in range(16):
        print("".join(f"{c[y]:08b}" for c in cells).replace("0", ".").replace("1", "#"))


def text_payload(cells, animation, speed, rgb):
    """cells: 16-byte 8x16 bitmaps, bit 7 = leftmost (natural order)."""
    cells = cells[:MAX_GLYPHS]
    out = bytearray([len(cells), 0x00, 0x01, 0x01, animation, speed, 0, *rgb, 0, 0, 0, 0])
    for c in cells:
        out += bytes([0x00, *rgb]) + bytes(reverse_bits(b) for b in c)  # wire: bit 0 = leftmost
    return bytes(out)


def device_type(reply):
    return reply[4] if len(reply) > 4 else -1


def ack_status(note):
    return note[4] if len(note) == 5 and note[0] == 0x05 else -1  # ACT1025 sends 05 00 00 01 SS


def color_png(rgb):
    from PIL import Image
    buf = io.BytesIO()
    Image.new("RGB", (64, 16), rgb).save(buf, format="PNG")
    return buf.getvalue()


def selftest():
    assert set_time(12, 34, 56) == bytes.fromhex("080001800c223800")
    assert zlib.crc32(b"123456789") == 0xCBF43926
    w = windows(TYPE_IMAGE, b"123456789", slot=0)
    assert len(w) == 1 and w[0][:15] == bytes.fromhex("180002000009000000" "2639f4cb" "0000"), w[0][:15].hex()
    big = windows(TYPE_IMAGE, bytes(WINDOW + 1), slot=0)
    assert [p[4] for p in big] == [0x00, 0x02] and big[1][5:13] == big[0][5:13]
    assert struct.unpack("<H", big[1][:2])[0] == 15 + 1
    assert b"".join(chunks(bytes(1000))) == bytes(1000) and len(chunks(bytes(1000))) == 5
    assert live_tail("hallo allemaal") == "allemaal"
    assert live_tail("hallo\nwereld") == "o wereld"
    assert live_tail("") == ""
    assert live_tail("xxabcdefg\U0001F600") == "abcdefg\U0001F600"
    assert reverse_bits(0x80) == 0x01
    p = text_payload([bytes(16)] * 300, 0, 0, WHITE)
    assert p[0] == 255 and len(p) == 14 + 255 * 20
    assert ack_status(bytes.fromhex("0500020003")) == 3 and ack_status(bytes.fromhex("0500000103")) == 3 and ack_status(b"\x01") == -1
    assert device_type(bytes.fromhex("0b00018083063200000100")) == 0x83
    assert len(paged("aa bb")) % 64 == 0 and len(paged("x" * 40)) % 64 == 0
    assert strip_cells([0xFFFF, 1]) == [bytes([0xC0] + [0x80] * 15)]
    assert len(strip("é")) == strip_font()[0xE9][0]
    print("selftest ok")


# --- BLE ----------------------------------------------------------------------

class Panel:
    def __init__(self, client):
        self.client = client
        self.notes = asyncio.Queue()
        self.chunk = CHUNK

    async def start(self):
        def on_note(_, data):
            print("  <-", bytes(data).hex(" "))
            self.notes.put_nowait(bytes(data))
        await self.client.start_notify(NOTIFY, on_note)
        mtu = getattr(self.client, "mtu_size", 23)
        self.chunk = min(CHUNK, mtu - 3)
        print(f"MTU {mtu}, chunk {self.chunk}")

    async def write(self, data):
        print("  ->", data.hex(" ") if len(data) <= 32 else f"{data[:32].hex(' ')} ... ({len(data)} bytes)")
        for c in chunks(data, self.chunk):
            await self.client.write_gatt_char(WRITE, c, response=True)

    async def request(self, data):
        while not self.notes.empty():
            self.notes.get_nowait()
        await self.write(data)
        return await asyncio.wait_for(self.notes.get(), ACK_TIMEOUT)

    async def send(self, type2, payload, slot):
        """Returns ms from first write to the final ACK."""
        t0 = time.perf_counter()
        for w in windows(type2, payload, slot):
            while not self.notes.empty():
                self.notes.get_nowait()
            await self.write(w)
            while True:
                status = ack_status(await asyncio.wait_for(self.notes.get(), ACK_TIMEOUT))
                if status in (0, 1, 3):
                    break
            if status == 3:
                break
        return (time.perf_counter() - t0) * 1000

    async def info(self):
        from datetime import datetime
        n = datetime.now()
        reply = await self.request(set_time(n.hour, n.minute, n.second))
        t = device_type(reply)
        print(f"device type 0x{t:02x}" + (" (64x16)" if t == 0x83 else " (NOT 64x16?)"))
        return reply

    async def text(self, text, scroll, speed, slot, tail=False, font="dejavu", pages=False):
        cells = cells_for(text, font, tail, pages)
        ms = await self.send(TYPE_TEXT, text_payload(cells, 1 if scroll else 0, speed, WHITE), slot)
        print(f"text sent in {ms:.0f} ms")


async def find(address):
    from bleak import BleakScanner
    if address:
        return address
    found = await BleakScanner.discover(timeout=8, return_adv=True)
    panels = [(d, ad) for d, ad in found.values() if (ad.local_name or d.name or "").startswith(NAME_PREFIX)]
    if not panels:
        raise SystemExit("no LED_BLE_ panel found (iPIXEL app still connected? panel on?)")
    d, ad = max(panels, key=lambda p: p[1].rssi)
    print("using", d.address, ad.local_name or d.name)
    return d.address


async def scan():
    from bleak import BleakScanner
    found = await BleakScanner.discover(timeout=10, return_adv=True)
    for d, ad in found.values():
        name = ad.local_name or d.name or ""
        if name.startswith(NAME_PREFIX) or SERVICE in (ad.service_uuids or []):
            addr_type = None
            for pd in ad.platform_data or ():
                addr_type = getattr(pd, "bluetooth_address_type", addr_type)
            print(f"{d.address}  {name!r}  rssi {ad.rssi}  services {ad.service_uuids}  "
                  f"manufacturer {{{', '.join(f'{k:#06x}: {v.hex()}' for k, v in ad.manufacturer_data.items())}}}  "
                  f"address type {addr_type}")


async def run(args):
    from bleak import BleakClient
    if args.cmd == "scan":
        return await scan()
    address = await find(args.address)
    for attempt in range(3):
        try:
            async with BleakClient(address, timeout=15) as client:
                p = Panel(client)
                await p.start()
                await p.info()
                await command(p, args)
                await asyncio.sleep(0.5)  # let late notifications print
                return
        except (asyncio.TimeoutError, OSError, Exception) as e:  # noqa: B014 - bleak raises plain Exception subclasses
            if attempt == 2:
                raise
            print(f"attempt {attempt + 1} failed: {e!r}; retrying in 2 s")
            await asyncio.sleep(2)


async def command(p, args):
    if args.cmd == "info":
        print("firmware reply:", (await p.request(bytes([4, 0, 5, 0x80]))).hex(" "))
    elif args.cmd == "text":
        await p.text(args.value, args.scroll, args.speed, args.slot, font=args.font, pages=args.pages)
    elif args.cmd == "blank":
        print(f"blank sent in {await p.send(TYPE_IMAGE, color_png((0, 0, 0)), args.slot):.0f} ms")
    elif args.cmd == "flash":
        on, off = color_png(COLORS[args.value]), color_png((0, 0, 0))
        steps = [on, off] * args.count if args.value == "amber" else [on]
        for i, frame in enumerate(steps):
            ms = await p.send(TYPE_IMAGE, frame, args.slot)
            print(f"step {i} sent in {ms:.0f} ms")
            await asyncio.sleep(0.08 if args.value == "amber" else 0.8)
        if args.restore:
            await p.text(args.restore, False, 0, args.slot)
    elif args.cmd == "live":
        print("each stdin line = the whole typing buffer, shown as a static tail. Ctrl+Z Enter to quit.")
        loop = asyncio.get_running_loop()
        buffer = ""
        while True:
            line = await loop.run_in_executor(None, sys.stdin.readline)
            if not line:
                break
            buffer = line.rstrip("\n")  # each line is the whole typing buffer
            await p.text(buffer, False, 0, args.slot, tail=True, font=args.font)


def dump(slot):
    print("A rows (bit 7 = leftmost):", glyph_rows("A").hex())
    print("é rows (bit 7 = leftmost):", glyph_rows("é").hex())
    for row in glyph_rows("é"):
        print("   ", f"{row:08b}".replace("0", ".").replace("1", "#"))
    payload = text_payload(strip_cells(strip("Aé")), 1, 50, WHITE)
    print("payload:", payload.hex())
    print("window:", windows(TYPE_TEXT, payload, slot)[0].hex())


def main():
    global TTF, CAP_H, GAP, LEFT_ALIGN
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("cmd", choices=["selftest", "scan", "info", "text", "blank", "flash", "live", "dump", "preview", "gen-font"])
    ap.add_argument("value", nargs="?", default="")
    ap.add_argument("--address")
    ap.add_argument("--slot", type=int, default=0)
    ap.add_argument("--scroll", action="store_true")
    ap.add_argument("--pages", action="store_true", help="static, word-wrapped 64-px pages (panel pages them)")
    ap.add_argument("--speed", type=int, default=50)
    ap.add_argument("--count", type=int, default=3)
    ap.add_argument("--restore")
    ap.add_argument("--font", choices=["dejavu", "consolas"], default="dejavu")
    ap.add_argument("--ttf", help="DejaVuSans-Bold.ttf to render at --cap (default: TC002 Font.h, 12 px caps)")
    ap.add_argument("--cap", type=int, default=CAP_H)
    ap.add_argument("--gap", type=int, default=GAP)
    ap.add_argument("--check", action="store_true", help="gen-font: fail if BkLightFont.java is stale")
    ap.add_argument("--left", action="store_true", help="live tail left-aligned instead of centered")
    args = ap.parse_args()
    TTF, CAP_H, GAP, LEFT_ALIGN = args.ttf, args.cap, args.gap, args.left
    if args.cmd == "selftest":
        return selftest()
    if args.cmd == "gen-font":
        if not TTF:
            raise SystemExit("gen-font needs --ttf DejaVuSans-Bold.ttf (dejavu-fonts 2.37 release)")
        return gen_font(args.check)
    if args.cmd == "preview":
        if args.pages:
            cells = strip_cells(paged(args.value))
            for i in range(0, len(cells), 8):
                for y in range(16):
                    print("".join(f"{c[y]:08b}" for c in cells[i:i + 8]).replace("0", ".").replace("1", "#"))
                print("-" * 64)
            return
        return preview(args.value, args.font)
    if args.cmd == "dump":
        return dump(args.slot)
    asyncio.run(run(args))


if __name__ == "__main__":
    main()
