package ee.knx.knx;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class DptCodecTest {

    @Test
    void roundTripsRoomAndFloorTemperatures() {
        double[] temps = {-10.0, -0.5, 0.0, 5.0, 18.5, 20.48, 21.5, 22.4, 25.3, 28.0, 35.0};
        for (double t : temps) {
            byte[] encoded = DptCodec.encodeDpt9(t);
            assertEquals(2, encoded.length);
            double decoded = DptCodec.decodeDpt9(encoded);
            assertEquals(t, decoded, 0.02, "Mismatch for temp " + t);
        }
    }

    @Test
    void matchesKnownKnxDpt9Vectors() {
        // 21.50 °C -> exp=1, mant=1075 (0x433) -> 0x0C33
        assertEquals(21.5, DptCodec.decodeDpt9((byte) 0x0C, (byte) 0x33), 0.001);
        assertArrayEquals(new byte[] {0x0C, 0x33}, DptCodec.encodeDpt9(21.5));

        // 0.00 °C -> 0x0000
        assertEquals(0.0, DptCodec.decodeDpt9((byte) 0x00, (byte) 0x00), 0.001);
        assertArrayEquals(new byte[] {0x00, 0x00}, DptCodec.encodeDpt9(0.0));

        // -10.00 °C -> sign=1, exp=0, mant=-1000 (two's comp 11-bit = 1048 = 0x418) -> 0x8418
        assertEquals(-10.0, DptCodec.decodeDpt9((byte) 0x84, (byte) 0x18), 0.001);
        assertArrayEquals(new byte[] {(byte) 0x84, 0x18}, DptCodec.encodeDpt9(-10.0));
    }

    @Test
    void decodesDpt1() {
        assertFalse(DptCodec.decodeDpt1(0));
        assertTrue(DptCodec.decodeDpt1(1));
    }

    @Test
    void handlesDpt9InvalidSentinelAndRangeChecks() {
        assertTrue(Double.isNaN(DptCodec.decodeDpt9((byte) 0x7F, (byte) 0xFF)));
        assertThrows(IllegalArgumentException.class, () -> DptCodec.encodeDpt9(Double.NaN));
        assertThrows(IllegalArgumentException.class, () -> DptCodec.encodeDpt9(Double.POSITIVE_INFINITY));
        assertThrows(IllegalArgumentException.class, () -> DptCodec.encodeDpt9(1_000_000.0));
        byte[] maxEncoded = DptCodec.encodeDpt9(DptCodec.DPT9_MAX_VALUE);
        assertFalse(maxEncoded[0] == 0x7F && maxEncoded[1] == (byte) 0xFF, "Must never emit 0x7FFF sentinel");
    }
}
