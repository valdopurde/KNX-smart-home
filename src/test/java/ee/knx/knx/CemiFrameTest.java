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
}
