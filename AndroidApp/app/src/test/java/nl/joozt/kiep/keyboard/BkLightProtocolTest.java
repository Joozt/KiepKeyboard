package nl.joozt.kiep.keyboard;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

public class BkLightProtocolTest {

    // Recorded at the hardware checkpoint with tools/bklight/bklight.py dump (see the design doc)
    private static final String GOLDEN_PAYLOAD = "03000101013200ffffff0000000000ffffff0000007070d8d88c8cfc06060300000000ffffff0000008000c06031f1313363c600000000ffffff000603010003060c0f00000807000000";
    private static final String GOLDEN_WINDOW = "59000001004a000000031a3e85000003000101013200ffffff0000000000ffffff0000007070d8d88c8cfc06060300000000ffffff0000008000c06031f1313363c600000000ffffff000603010003060c0f00000807000000";

    private static byte[] hex(String hex) {
        byte[] out = new byte[hex.length() / 2];
        for (int i = 0; i < out.length; i++) {
            out[i] = (byte) Integer.parseInt(hex.substring(2 * i, 2 * i + 2), 16);
        }
        return out;
    }

    @Test
    public void setTimeMatchesPublishedLayout() {
        assertArrayEquals(hex("080001800c223800"), BkLightProtocol.setTime(12, 34, 56));
    }

    @Test
    public void singleWindowHeaderCarriesSizeAndCrc() {
        List<byte[]> windows = BkLightProtocol.windows(BkLightProtocol.TYPE_IMAGE, "123456789".getBytes(StandardCharsets.US_ASCII));
        assertEquals(1, windows.size());
        assertArrayEquals(hex("1800020000090000002639f4cb0000"), Arrays.copyOf(windows.get(0), 15));
    }

    @Test
    public void laterWindowsUseOption02AndWholePayloadSizeAndCrc() {
        List<byte[]> windows = BkLightProtocol.windows(BkLightProtocol.TYPE_IMAGE, new byte[12 * 1024 + 1]);
        assertEquals(2, windows.size());
        assertEquals(0x00, windows.get(0)[4]);
        assertEquals(0x02, windows.get(1)[4]);
        assertArrayEquals(Arrays.copyOfRange(windows.get(0), 5, 13), Arrays.copyOfRange(windows.get(1), 5, 13));
        assertEquals(16, windows.get(1)[0] & 0xFF | (windows.get(1)[1] & 0xFF) << 8);
    }

    @Test
    public void chunksSplitAndRejoin() {
        byte[] packet = new byte[1000];
        packet[999] = 7;
        List<byte[]> chunks = BkLightProtocol.chunks(packet, 244);
        assertEquals(5, chunks.size());
        ByteArrayOutputStream joined = new ByteArrayOutputStream();
        for (byte[] chunk : chunks) {
            assertTrue(chunk.length <= 244);
            joined.write(chunk, 0, chunk.length);
        }
        assertArrayEquals(packet, joined.toByteArray());
    }

    @Test
    public void textPayloadMatchesLaptopScript() {
        byte[] payload = BkLightProtocol.textPayload(BkLightProtocol.cells(BkLightProtocol.strip("Aé")),
                BkLightProtocol.ANIMATION_SCROLL_LEFT, 50, BkLightProtocol.WHITE);
        assertArrayEquals(hex(GOLDEN_PAYLOAD), payload);
        assertArrayEquals(hex(GOLDEN_WINDOW), BkLightProtocol.windows(BkLightProtocol.TYPE_TEXT, payload).get(0));
    }

    @Test
    public void textPayloadCapsAt255Cells() {
        byte[] payload = BkLightProtocol.textPayload(Collections.nCopies(300, new byte[16]),
                BkLightProtocol.ANIMATION_STATIC, 0, BkLightProtocol.WHITE);
        assertEquals(255, payload[0] & 0xFF);
        assertEquals(14 + 255 * 20, payload.length);
    }

    @Test
    public void stripMapsNewlinesAndUnknownCharacters() {
        int eAcute = Arrays.binarySearch(BkLightFont.CODEPOINTS, 'é');
        assertEquals(BkLightFont.WIDTHS[eAcute], BkLightProtocol.strip("é").length);
        assertArrayEquals(BkLightProtocol.strip("a b"), BkLightProtocol.strip("a\nb"));
        assertArrayEquals(BkLightProtocol.strip("?"), BkLightProtocol.strip("😀"));
        assertArrayEquals(BkLightProtocol.strip("??"), BkLightProtocol.strip("Жд"));
        assertEquals(0, BkLightProtocol.strip("").length);
    }

    @Test
    public void liveCellsShowTheTailWithinTheScreen() {
        assertTrue(BkLightProtocol.liveCells("").isEmpty());
        List<byte[]> tail = BkLightProtocol.liveCells("Ik wil graag een kopje koffie met melk.");
        assertTrue(tail.size() <= 8);
        assertEquals(BkLightProtocol.cells(BkLightProtocol.strip("melk.")).size(),
                BkLightProtocol.liveCells("melk.").size());
    }

    @Test
    public void pagedCellsBreakBetweenWords() {
        assertEquals(40, BkLightProtocol.pagedCells("Ik wil graag een kopje koffie.").size());
        assertEquals(0, BkLightProtocol.pagedCells(new String(new char[40]).replace('\0', 'x')).size() % 8);
        assertTrue(BkLightProtocol.pagedCells("  ").isEmpty());
    }

    @Test
    public void wordModeShowsThePageWithTheNewestWord() {
        List<byte[]> all = BkLightProtocol.pagedCells("Ik wil graag een kopje koffie.");
        List<byte[]> newest = BkLightProtocol.newestPageCells("Ik wil graag een kopje koffie.");
        assertEquals(8, newest.size());
        for (int i = 0; i < 8; i++) {
            assertArrayEquals(all.get(32 + i), newest.get(i));
        }
        assertTrue(BkLightProtocol.newestPageCells(" ").isEmpty());
    }

    @Test
    public void wordModeScrollsANewestWordThatDoesNotFit() {
        assertEquals("arbeidsongeschiktheidsverzekering.",
                BkLightProtocol.newestWordIfTooWide("Ik heb een arbeidsongeschiktheidsverzekering. "));
        assertEquals(null, BkLightProtocol.newestWordIfTooWide("Ik heb een arbeidsongeschiktheidsverzekering en"));
        assertEquals(null, BkLightProtocol.newestWordIfTooWide(""));
    }

    @Test
    public void ackAndDeviceTypeParsing() {
        assertEquals(3, BkLightProtocol.ackStatus(hex("0500000103")));
        assertEquals(3, BkLightProtocol.ackStatus(hex("0500020003")));
        assertEquals(-1, BkLightProtocol.ackStatus(hex("01")));
        assertEquals(0x83, BkLightProtocol.deviceType(hex("0b00018083063200000100")));
        assertEquals(-1, BkLightProtocol.deviceType(hex("0b00")));
    }
}
