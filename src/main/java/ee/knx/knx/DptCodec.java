package ee.knx.knx;

/**
 * KNX Datapoint Type (DPT) encoder and decoder for DPT 1.xxx (1-bit) and DPT 9.xxx (2-byte float).
 */
public final class DptCodec {

    private DptCodec() {}

    /**
     * Decode KNX DPT 9.xxx 2-byte floating point value:
     * Format: MEEEEMMM MMMMMMMM (1 sign bit, 4-bit exponent, 11-bit two's complement mantissa).
     * Value = 0.01 * M * 2^E.
     */
    public static double decodeDpt9(byte hi, byte lo) {
        int raw = ((hi & 0xFF) << 8) | (lo & 0xFF);
        boolean negative = (raw & 0x8000) != 0;
        int exp = (raw >> 11) & 0x0F;
        int mant = raw & 0x07FF;
        if (negative) {
            mant -= 2048;
        }
        double value = 0.01 * mant * (1 << exp);
        return Math.round(value * 100.0) / 100.0;
    }

    public static double decodeDpt9(byte[] data) {
        if (data == null || data.length < 2) {
            throw new IllegalArgumentException("DPT 9 requires 2 bytes");
        }
        return decodeDpt9(data[0], data[1]);
    }

    /**
     * Encode a floating point value into KNX DPT 9.xxx (2 bytes big-endian).
     */
    public static byte[] encodeDpt9(double value) {
        if (Double.isNaN(value) || Double.isInfinite(value)) {
            throw new IllegalArgumentException("Invalid DPT 9 value: " + value);
        }
        double scaled = value * 100.0;
        int exp = 0;
        long mant = Math.round(scaled);
        while ((mant < -2048 || mant > 2047) && exp < 15) {
            exp++;
            mant = Math.round(scaled / (1L << exp));
        }
        if (mant < -2048) mant = -2048;
        if (mant > 2047) mant = 2047;

        int signBit = (mant < 0) ? 1 : 0;
        int mantBits = (int) (mant & 0x07FF);
        int raw = (signBit << 15) | ((exp & 0x0F) << 11) | mantBits;
        return new byte[] {
                (byte) ((raw >> 8) & 0xFF),
                (byte) (raw & 0xFF)
        };
    }

    public static boolean decodeDpt1(int apciSmall) {
        return (apciSmall & 0x01) != 0;
    }
}
