package nl.joozt.kiep.keyboard;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.zip.CRC32;

/**
 * Byte packing for the BK Light (Action ACT1025, 64x16) panel's stock iPIXEL
 * BLE protocol. Layouts ported from lucagoc/pypixelcolor (MIT) and verified on
 * the panel with tools/bklight/bklight.py; see
 * docs/superpowers/specs/2026-12-10-bklight-display-design.md.
 *
 * NEVER send 04 00 03 80: the iPIXEL "clear" command wipes the panel's stored
 * content and settings, it is not a screen clear. Blank with a black image.
 */
final class BkLightProtocol {
    static final String NAME_PREFIX = "LED_BLE_";
    static final UUID WRITE_UUID = UUID.fromString("0000fa02-0000-1000-8000-00805f9b34fb");
    static final UUID NOTIFY_UUID = UUID.fromString("0000fa03-0000-1000-8000-00805f9b34fb");
    static final UUID CCCD_UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb");

    static final byte[] TYPE_TEXT = {0x00, 0x01};
    static final byte[] TYPE_IMAGE = {0x02, 0x00};
    static final int CHUNK_SIZE = 244;
    static final int WINDOW_SIZE = 12 * 1024;
    static final int WIDTH = 64;
    static final int MAX_CELLS = 255; // the payload's cell count is one byte
    static final int GAP = 1;
    static final int SPACE_WIDTH = 3;
    static final int DEVICE_TYPE_64X16 = 0x83;
    static final int SLOT = 0; // 0 = show, don't save: typed text never survives a power cycle
    static final int SCROLL_SPEED = 12; // 0-100; faster was dizzying on the panel
    static final int ANIMATION_STATIC = 0;
    static final int ANIMATION_SCROLL_LEFT = 1;
    static final int WHITE = 0xFFFFFF;

    private BkLightProtocol() {
    }

    /** Set time / get device info; the reply's byte 4 is the device type. */
    static byte[] setTime(int hour, int minute, int second) {
        return new byte[]{8, 0, 1, (byte) 0x80, (byte) hour, (byte) minute, (byte) second, 0};
    }

    /**
     * Data command split into 12 KiB windows; each window is acknowledged by
     * the panel. Size and CRC always describe the whole payload.
     */
    static List<byte[]> windows(byte[] type, byte[] payload) {
        CRC32 crc = new CRC32();
        crc.update(payload);
        List<byte[]> windows = new ArrayList<>();
        for (int pos = 0; pos < payload.length; pos += WINDOW_SIZE) {
            int length = Math.min(WINDOW_SIZE, payload.length - pos);
            ByteBuffer window = ByteBuffer.allocate(15 + length).order(ByteOrder.LITTLE_ENDIAN);
            window.putShort((short) (15 + length))
                    .put(type)
                    .put((byte) (pos == 0 ? 0x00 : 0x02))
                    .putInt(payload.length)
                    .putInt((int) crc.getValue())
                    .put((byte) 0)
                    .put((byte) SLOT)
                    .put(payload, pos, length);
            windows.add(window.array());
        }
        return windows;
    }

    static List<byte[]> chunks(byte[] packet, int size) {
        List<byte[]> chunks = new ArrayList<>();
        for (int pos = 0; pos < packet.length; pos += size) {
            chunks.add(Arrays.copyOfRange(packet, pos, Math.min(packet.length, pos + size)));
        }
        return chunks;
    }

    /**
     * Proportional rendering in {@link BkLightFont}: one column mask per pixel
     * column (bit y = row y), GAP blank columns between glyphs, none trailing.
     * Newlines become spaces; characters outside the font become '?'.
     */
    static int[] strip(String text) {
        List<Integer> columns = new ArrayList<>();
        text.codePoints().forEach(codePoint -> {
            int index = Arrays.binarySearch(BkLightFont.CODEPOINTS, codePoint == '\n' ? ' ' : codePoint);
            if (index < 0) {
                index = Arrays.binarySearch(BkLightFont.CODEPOINTS, '?');
            }
            if (!columns.isEmpty()) {
                for (int i = 0; i < GAP; i++) {
                    columns.add(0);
                }
            }
            short[] rows = BkLightFont.ROWS[index];
            for (int x = 0; x < BkLightFont.WIDTHS[index]; x++) {
                int column = 0;
                for (int y = 0; y < 16; y++) {
                    if ((rows[y] >> x & 1) != 0) {
                        column |= 1 << y;
                    }
                }
                columns.add(column);
            }
        });
        int[] result = new int[columns.size()];
        for (int i = 0; i < result.length; i++) {
            result[i] = columns.get(i);
        }
        return result;
    }

    /** Cuts a column strip into 8x16 cells, 16 bytes each, bit 7 = leftmost; the last cell zero-padded. */
    static List<byte[]> cells(int[] columns) {
        List<byte[]> cells = new ArrayList<>();
        for (int start = 0; start < columns.length; start += 8) {
            byte[] cell = new byte[16];
            for (int x = 0; x < 8 && start + x < columns.length; x++) {
                for (int y = 0; y < 16; y++) {
                    if ((columns[start + x] >> y & 1) != 0) {
                        cell[y] |= (byte) (0x80 >> x);
                    }
                }
            }
            cells.add(cell);
        }
        return cells;
    }

    /** Live typing: the newest text that fits; the panel centers anything narrower than the screen. */
    static List<byte[]> liveCells(String text) {
        int[] strip = strip(text);
        return cells(Arrays.copyOfRange(strip, Math.max(0, strip.length - WIDTH), strip.length));
    }

    /**
     * Word-wrapped screens, each centered and padded to exactly WIDTH, sent as
     * one static text: the panel pages static text wider than its screen
     * itself, so every page break falls between words. A word wider than the
     * screen is cut into screen-wide pieces.
     */
    static List<byte[]> pagedCells(String text) {
        int[] space = new int[SPACE_WIDTH + 2 * GAP];
        List<int[]> pages = new ArrayList<>();
        int[] line = new int[0];
        for (String word : text.trim().split("\\s+")) {
            if (word.isEmpty()) {
                continue;
            }
            int[] columns = strip(word);
            while (columns.length > WIDTH) {
                if (line.length > 0) {
                    pages.add(line);
                    line = new int[0];
                }
                pages.add(Arrays.copyOf(columns, WIDTH));
                columns = Arrays.copyOfRange(columns, WIDTH, columns.length);
            }
            if (line.length > 0 && line.length + space.length + columns.length > WIDTH) {
                pages.add(line);
                line = new int[0];
            }
            line = line.length == 0 ? columns : concat(concat(line, space), columns);
        }
        if (line.length > 0) {
            pages.add(line);
        }
        int[] out = new int[pages.size() * WIDTH];
        for (int i = 0; i < pages.size(); i++) {
            int[] page = pages.get(i);
            System.arraycopy(page, 0, out, i * WIDTH + (WIDTH - page.length) / 2, page.length);
        }
        return cells(out);
    }

    /**
     * Word mode: only the screen holding the newest word. Every word re-sends
     * the message, so letting the panel page would restart at page 1 each time.
     */
    static List<byte[]> newestPageCells(String text) {
        List<byte[]> pages = pagedCells(text);
        return pages.subList(Math.max(0, pages.size() - 8), pages.size());
    }

    /** Word mode: the newest word when it is wider than the screen (it scrolls on its own), else null. */
    static String newestWordIfTooWide(String text) {
        String[] words = text.trim().split("\\s+");
        String newest = words[words.length - 1];
        return strip(newest).length > WIDTH ? newest : null;
    }

    private static int[] concat(int[] a, int[] b) {
        int[] out = Arrays.copyOf(a, a.length + b.length);
        System.arraycopy(b, 0, out, a.length, b.length);
        return out;
    }

    /** Text command payload: properties, then one 8x16 block per cell (wire bit order: bit 0 = leftmost). */
    static byte[] textPayload(List<byte[]> cells, int animation, int speed, int rgb) {
        List<byte[]> capped = cells.size() > MAX_CELLS ? cells.subList(0, MAX_CELLS) : cells;
        byte r = (byte) (rgb >> 16), g = (byte) (rgb >> 8), b = (byte) rgb;
        ByteBuffer payload = ByteBuffer.allocate(14 + capped.size() * 20);
        payload.put((byte) capped.size())
                .put(new byte[]{0x00, 0x01, 0x01, (byte) animation, (byte) speed, 0, r, g, b, 0, 0, 0, 0});
        for (byte[] cell : capped) {
            payload.put((byte) 0x00).put(r).put(g).put(b);
            for (byte row : cell) {
                payload.put((byte) (Integer.reverse(row & 0xFF) >>> 24));
            }
        }
        return payload.array();
    }

    static int deviceType(byte[] reply) {
        return reply.length > 4 ? reply[4] & 0xFF : -1;
    }

    /** ACK notification 05 .. .. .. SS: SS 0/1 = window accepted, 3 = transfer complete. */
    static int ackStatus(byte[] notification) {
        return notification.length == 5 && notification[0] == 0x05 ? notification[4] & 0xFF : -1;
    }
}
