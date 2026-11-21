package ee.knx.knx;

/**
 * KNX Individual / Physical Address (area.line.device, 4/4/8 bits).
 */
public record PhysicalAddress(int area, int line, int device) {

    public PhysicalAddress {
        if (area < 0 || area > 15) throw new IllegalArgumentException("Area out of range 0..15: " + area);
        if (line < 0 || line > 15) throw new IllegalArgumentException("Line out of range 0..15: " + line);
        if (device < 0 || device > 255) throw new IllegalArgumentException("Device out of range 0..255: " + device);
    }

    public static PhysicalAddress fromRaw(int raw16) {
        return new PhysicalAddress(
                (raw16 >> 12) & 0x0F,
                (raw16 >> 8) & 0x0F,
                raw16 & 0xFF
        );
    }

    public static PhysicalAddress fromBytes(byte hi, byte lo) {
        return fromRaw(((hi & 0xFF) << 8) | (lo & 0xFF));
    }

    @Override
    public String toString() {
        return area + "." + line + "." + device;
    }
}
