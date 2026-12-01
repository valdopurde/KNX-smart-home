package ee.knx.knx;

/**
 * 3-level KNX Group Address (main/middle/sub, 5/3/8 bits).
 */
public record GroupAddress(int main, int middle, int sub) {

    public GroupAddress {
        if (main < 0 || main > 31) throw new IllegalArgumentException("Main group out of range 0..31: " + main);
        if (middle < 0 || middle > 7) throw new IllegalArgumentException("Middle group out of range 0..7: " + middle);
        if (sub < 0 || sub > 255) throw new IllegalArgumentException("Sub group out of range 0..255: " + sub);
    }

    public static GroupAddress parse(String ga) {
        if (ga == null) {
            throw new IllegalArgumentException("Group address must not be null");
        }
        String[] parts = ga.trim().split("/", -1);
        if (parts.length != 3) {
            throw new IllegalArgumentException("Invalid 3-level group address: " + ga);
        }
        return new GroupAddress(
                Integer.parseInt(parts[0].trim()),
                Integer.parseInt(parts[1].trim()),
                Integer.parseInt(parts[2].trim())
        );
    }

    public static GroupAddress fromRaw(int raw16) {
        int main = (raw16 >> 11) & 0x1F;
        int middle = (raw16 >> 8) & 0x07;
        int sub = raw16 & 0xFF;
        return new GroupAddress(main, middle, sub);
    }

    public int toRaw() {
        return ((main & 0x1F) << 11) | ((middle & 0x07) << 8) | (sub & 0xFF);
    }

    public byte highByte() {
        return (byte) ((toRaw() >> 8) & 0xFF);
    }

    public byte lowByte() {
        return (byte) (toRaw() & 0xFF);
    }

    @Override
    public String toString() {
        return main + "/" + middle + "/" + sub;
    }
}
