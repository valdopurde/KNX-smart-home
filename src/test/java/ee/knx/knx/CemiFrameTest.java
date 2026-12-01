package ee.knx.knx;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class CemiFrameTest {

    @Test
    void groupAndPhysicalAddressRoundTrip() {
        GroupAddress ga = GroupAddress.parse("5/1/6");
        assertEquals(5, ga.main());
        assertEquals(1, ga.middle());
        assertEquals(6, ga.sub());
        assertEquals("5/1/6", GroupAddress.fromRaw(ga.toRaw()).toString());

        PhysicalAddress pa = PhysicalAddress.fromBytes((byte) 0x11, (byte) 0x0B);
        assertEquals("1.1.11", pa.toString());
    }

    @Test
    void buildsAndParses1BitWriteFrame() {
        GroupAddress ga = GroupAddress.parse("5/2/3");
        byte[] req = CemiFrame.buildGroupWriteBit(ga, true);
        assertEquals(11, req.length);
        assertEquals(CemiFrame.L_DATA_REQ, req[0] & 0xFF);

        // Simulate gateway L_Data.ind from 1.1.12
        byte[] ind = req.clone();
        ind[0] = (byte) CemiFrame.L_DATA_IND;
        ind[4] = 0x11;
        ind[5] = 0x0C;

        CemiFrame parsed = CemiFrame.parse(ind, 0, ind.length);
        assertNotNull(parsed);
        assertTrue(parsed.isIndication());
        assertEquals("1.1.12", parsed.source().toString());
        assertEquals("5/2/3", parsed.destination().toString());
        assertEquals(CemiFrame.APCI_GROUP_WRITE, parsed.apci());
        assertTrue(DptCodec.decodeDpt1(parsed.apciSmall()));
        assertEquals(0, parsed.payload().length);
    }

    @Test
    void buildsAndParsesDpt9WriteFrame() {
        GroupAddress ga = GroupAddress.parse("5/1/6");
        byte[] dpt9 = DptCodec.encodeDpt9(25.3);
        byte[] req = CemiFrame.buildGroupWriteBytes(ga, dpt9);
        assertEquals(13, req.length);

        byte[] ind = req.clone();
        ind[0] = (byte) CemiFrame.L_DATA_IND;
        ind[4] = 0x11;
        ind[5] = 0x01; // 1.1.1

        CemiFrame parsed = CemiFrame.parse(ind, 0, ind.length);
        assertNotNull(parsed);
        assertEquals("1.1.1", parsed.source().toString());
        assertEquals("5/1/6", parsed.destination().toString());
        assertEquals(CemiFrame.APCI_GROUP_WRITE, parsed.apci());
        assertEquals(2, parsed.payload().length);
        assertEquals(25.3, DptCodec.decodeDpt9(parsed.payload()), 0.02);
    }

    @Test
    void detectsConfirmErrorBit() {
        byte[] frame = CemiFrame.buildGroupRead(GroupAddress.parse("5/1/8"));
        frame[0] = (byte) CemiFrame.L_DATA_CON;
        frame[2] = (byte) 0xBD; // ctrl1 bit 0 set -> negative confirmation

        CemiFrame parsed = CemiFrame.parse(frame, 0, frame.length);
        assertNotNull(parsed);
        assertTrue(parsed.isConfirmation());
        assertTrue(parsed.confirmError());
        assertEquals(CemiFrame.APCI_GROUP_READ, parsed.apci());
    }

    @Test
    void rejectsOutOfRangeGroupAddressesAndInvalidCemiFrames() {
        assertThrows(IllegalArgumentException.class, () -> GroupAddress.parse("32/0/0"));
        assertThrows(IllegalArgumentException.class, () -> GroupAddress.parse("5/8/0"));
        assertThrows(IllegalArgumentException.class, () -> GroupAddress.parse("5/1/256"));
        assertThrows(IllegalArgumentException.class, () -> GroupAddress.parse("5/1"));

        // Truncated buffer, null buffer, negative offset
        assertNull(CemiFrame.parse(new byte[5], 0, 5));
        assertNull(CemiFrame.parse(null, 0, 11));
        byte[] valid = CemiFrame.buildGroupWriteBit(GroupAddress.parse("5/2/3"), true);
        valid[0] = (byte) CemiFrame.L_DATA_IND;
        assertNull(CemiFrame.parse(valid, -1, valid.length));

        // npduLen == 0 -> null
        byte[] zeroNpdu = valid.clone();
        zeroNpdu[8] = 0x00;
        assertNull(CemiFrame.parse(zeroNpdu, 0, zeroNpdu.length));

        // Declared npduLen exceeds available buffer bytes -> null (no silent truncation)
        byte[] truncatedPayload = valid.clone();
        truncatedPayload[8] = 0x03; // expects 2 extra payload bytes, none present
        assertNull(CemiFrame.parse(truncatedPayload, 0, truncatedPayload.length));

        // Non-T_Data_Group TPCI (top 6 bits non-zero) -> null
        byte[] badTpci = valid.clone();
        badTpci[9] = 0x04;
        assertNull(CemiFrame.parse(badTpci, 0, badTpci.length));

        // L_DATA_REQ is not an inbound frame -> null
        byte[] req = CemiFrame.buildGroupRead(GroupAddress.parse("5/1/8"));
        assertNull(CemiFrame.parse(req, 0, req.length));

        // Non-group destination address (ctrl2 bit 7 cleared) -> null
        byte[] phys = req.clone();
        phys[0] = (byte) CemiFrame.L_DATA_IND;
        phys[3] = 0x60;
        assertNull(CemiFrame.parse(phys, 0, phys.length));

        // Oversized payload > 14 bytes throws
        assertThrows(IllegalArgumentException.class,
                () -> CemiFrame.buildGroupWriteBytes(GroupAddress.parse("5/1/8"), new byte[15]));
    }
}
