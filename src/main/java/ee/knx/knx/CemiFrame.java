package ee.knx.knx;

import org.jspecify.annotations.Nullable;

import java.util.Arrays;
import java.util.Objects;

/**
 * KNX cEMI L_Data frame builder and parser (L_Data.req=0x11, L_Data.ind=0x29, L_Data.con=0x2E).
 */
public record CemiFrame(
        int messageCode,
        boolean confirmError,
        PhysicalAddress source,
        GroupAddress destination,
        int apci,
        int apciSmall,
        byte[] payload
) {
    public CemiFrame {
        payload = payload != null ? payload.clone() : new byte[0];
    }

    @Override
    public byte[] payload() {
        return payload.clone();
    }

    @Override
    public boolean equals(Object o) {
        return o instanceof CemiFrame other
                && messageCode == other.messageCode
                && confirmError == other.confirmError
                && Objects.equals(source, other.source)
                && Objects.equals(destination, other.destination)
                && apci == other.apci
                && apciSmall == other.apciSmall
                && Arrays.equals(payload, other.payload);
    }

    @Override
    public int hashCode() {
        int h = Objects.hash(messageCode, confirmError, source, destination, apci, apciSmall);
        return 31 * h + Arrays.hashCode(payload);
    }

    @Override
    public String toString() {
        return "CemiFrame["
                + "messageCode=" + messageCode
                + ", confirmError=" + confirmError
                + ", source=" + source
                + ", destination=" + destination
                + ", apci=" + apci
                + ", apciSmall=" + apciSmall
                + ", payload=" + Arrays.toString(payload)
                + ']';
    }
    public static final int L_DATA_REQ = 0x11;
    public static final int L_DATA_IND = 0x29;
    public static final int L_DATA_CON = 0x2E;

    public static final int APCI_GROUP_READ = 0x000;
    public static final int APCI_GROUP_RESPONSE = 0x040;
    public static final int APCI_GROUP_WRITE = 0x080;

    public boolean isIndication() {
        return messageCode == L_DATA_IND;
    }

    public boolean isConfirmation() {
        return messageCode == L_DATA_CON;
    }

    public String apciName() {
        return switch (apci) {
            case APCI_GROUP_READ -> "GroupValueRead";
            case APCI_GROUP_RESPONSE -> "GroupValueResponse";
            case APCI_GROUP_WRITE -> "GroupValueWrite";
            default -> String.format("APCI(0x%03x)", apci);
        };
    }

    public String kindName() {
        return switch (messageCode) {
            case L_DATA_IND -> "IND";
            case L_DATA_CON -> "CON";
            case L_DATA_REQ -> "REQ";
            default -> String.format("0x%02x", messageCode);
        };
    }

    /**
     * Parse a cEMI buffer starting at offset. Returns null if not a group-addressed L_Data.ind/L_Data.con frame.
     */
    public static @Nullable CemiFrame parse(byte @Nullable [] buf, int offset, int length) {
        if (buf == null || offset < 0 || length < 11 || offset + length > buf.length) {
            return null;
        }
        int msgCode = buf[offset] & 0xFF;
        if (msgCode != L_DATA_IND && msgCode != L_DATA_CON) {
            return null;
        }
        int addLen = buf[offset + 1] & 0xFF;
        int tpduOffset = offset + 2 + addLen;
        if (tpduOffset + 9 > offset + length) {
            return null;
        }
        int ctrl1 = buf[tpduOffset] & 0xFF;
        int ctrl2 = buf[tpduOffset + 1] & 0xFF;
        boolean isGroup = (ctrl2 & 0x80) != 0;
        if (!isGroup) {
            return null;
        }
        boolean confirmError = (msgCode == L_DATA_CON) && ((ctrl1 & 0x01) != 0);
        PhysicalAddress src = PhysicalAddress.fromBytes(buf[tpduOffset + 2], buf[tpduOffset + 3]);
        int dstRaw = ((buf[tpduOffset + 4] & 0xFF) << 8) | (buf[tpduOffset + 5] & 0xFF);
        GroupAddress dst = GroupAddress.fromRaw(dstRaw);
        int npduLen = buf[tpduOffset + 6] & 0xFF;
        if (npduLen < 1) {
            return null;
        }
        int extraEnd = tpduOffset + 8 + npduLen;
        if (extraEnd > offset + length) {
            return null;
        }
        int tpciApci = ((buf[tpduOffset + 7] & 0xFF) << 8) | (buf[tpduOffset + 8] & 0xFF);
        // Require T_Data_Group TPCI (top 6 bits must be 0)
        if ((tpciApci & 0xFC00) != 0) {
            return null;
        }
        int apci = tpciApci & 0x03C0;
        int apciSmall = tpciApci & 0x003F;

        int extraStart = tpduOffset + 9;
        byte[] extra = (extraEnd > extraStart)
                ? Arrays.copyOfRange(buf, extraStart, extraEnd)
                : new byte[0];

        return new CemiFrame(msgCode, confirmError, src, dst, apci, apciSmall, extra);
    }

    /**
     * Build cEMI L_Data.req for GroupValueRead.
     */
    public static byte[] buildGroupRead(GroupAddress dst) {
        return new byte[] {
                (byte) L_DATA_REQ,
                0x00,             // additional info length
                (byte) 0xBC,      // ctrl1: standard frame, low priority, no repeat
                (byte) 0xE0,      // ctrl2: group address, hop count 6
                0x00, 0x00,       // source PA (filled by gateway)
                dst.highByte(),
                dst.lowByte(),
                0x01,             // NPDU length = 1
                0x00,             // TPCI/APCI high
                0x00              // APCI GroupValueRead
        };
    }

    /**
     * Build cEMI L_Data.req for 1-bit GroupValueWrite (DPT 1.xxx).
     */
    public static byte[] buildGroupWriteBit(GroupAddress dst, boolean value) {
        byte apciLo = (byte) (0x80 | (value ? 0x01 : 0x00));
        return new byte[] {
                (byte) L_DATA_REQ,
                0x00,
                (byte) 0xBC,
                (byte) 0xE0,
                0x00, 0x00,
                dst.highByte(),
                dst.lowByte(),
                0x01,
                0x00,
                apciLo
        };
    }

    /**
     * Build cEMI L_Data.req for multi-byte GroupValueWrite (e.g. 2-byte DPT 9.001).
     */
    public static byte[] buildGroupWriteBytes(GroupAddress dst, byte[] data) {
        if (data == null || data.length == 0 || data.length > 14) {
            throw new IllegalArgumentException("Payload length must be 1..14 bytes");
        }
        byte[] frame = new byte[11 + data.length];
        frame[0] = (byte) L_DATA_REQ;
        frame[1] = 0x00;
        frame[2] = (byte) 0xBC;
        frame[3] = (byte) 0xE0;
        frame[4] = 0x00;
        frame[5] = 0x00;
        frame[6] = dst.highByte();
        frame[7] = dst.lowByte();
        frame[8] = (byte) (1 + data.length);
        frame[9] = 0x00;
        frame[10] = (byte) 0x80; // APCI GroupValueWrite
        System.arraycopy(data, 0, frame, 11, data.length);
        return frame;
    }
}
