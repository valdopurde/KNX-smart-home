package ee.knx.service;

import ee.knx.knx.CemiFrame;
import ee.knx.knx.DptCodec;
import ee.knx.knx.GroupAddress;
import ee.knx.knx.PhysicalAddress;
import ee.knx.model.DptType;
import ee.knx.model.GroupAddressRegistry;
import ee.knx.model.GroupAddressSpec;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class KnxValueCodecTest {

    @Test
    void decodesDpt1FromCompactAndExplicitPayloadBytes() {
        GroupAddressSpec bathHome = GroupAddressRegistry.byGa("5/1/5");

        CemiFrame compactTrue = new CemiFrame(
                CemiFrame.L_DATA_IND, false, PhysicalAddress.fromBytes((byte) 0x11, (byte) 0x0B),
                GroupAddress.parse("5/1/5"), CemiFrame.APCI_GROUP_WRITE, 1, new byte[0]);
        assertEquals(Boolean.TRUE, KnxValueCodec.decodeForSpec(bathHome, compactTrue));

        CemiFrame compactFalse = new CemiFrame(
                CemiFrame.L_DATA_IND, false, PhysicalAddress.fromBytes((byte) 0x11, (byte) 0x0B),
                GroupAddress.parse("5/1/5"), CemiFrame.APCI_GROUP_WRITE, 0, new byte[0]);
        assertEquals(Boolean.FALSE, KnxValueCodec.decodeForSpec(bathHome, compactFalse));

        CemiFrame extraByteTrue = new CemiFrame(
                CemiFrame.L_DATA_IND, false, PhysicalAddress.fromBytes((byte) 0x11, (byte) 0x0B),
                GroupAddress.parse("5/1/5"), CemiFrame.APCI_GROUP_RESPONSE, 0, new byte[] { 0x01 });
        assertEquals(Boolean.TRUE, KnxValueCodec.decodeForSpec(bathHome, extraByteTrue));
    }

    @Test
    void decodesDpt9AndRejectsTruncatedPayloads() {
        GroupAddressSpec bathTemp = GroupAddressRegistry.byGa("5/1/9");

        CemiFrame valid = new CemiFrame(
                CemiFrame.L_DATA_IND, false, PhysicalAddress.fromBytes((byte) 0x11, (byte) 0x0B),
                GroupAddress.parse("5/1/9"), CemiFrame.APCI_GROUP_WRITE, 0, DptCodec.encodeDpt9(22.4));
        assertEquals(22.4, (Double) KnxValueCodec.decodeForSpec(bathTemp, valid), 0.02);

        CemiFrame truncated = new CemiFrame(
                CemiFrame.L_DATA_IND, false, PhysicalAddress.fromBytes((byte) 0x11, (byte) 0x0B),
                GroupAddress.parse("5/1/9"), CemiFrame.APCI_GROUP_WRITE, 0, new byte[] { 0x0C });
        assertNull(KnxValueCodec.decodeForSpec(bathTemp, truncated));

        // 0x7FFF KNX DPT 9 invalid sentinel decodes to null rather than +670760.96
        CemiFrame invalidSentinel = new CemiFrame(
                CemiFrame.L_DATA_IND, false, PhysicalAddress.fromBytes((byte) 0x11, (byte) 0x0B),
                GroupAddress.parse("5/1/9"), CemiFrame.APCI_GROUP_WRITE, 0, new byte[] { 0x7F, (byte) 0xFF });
        assertNull(KnxValueCodec.decodeForSpec(bathTemp, invalidSentinel));
        assertNull(KnxValueCodec.normalizeValue(DptType.DPT_9_001, Double.NaN));
        assertNull(KnxValueCodec.normalizeValue(DptType.DPT_9_001, "not-a-number"));
    }

    @Test
    void normalizesAndFormatsValuesAndUnknownFrames() {
        assertEquals(Boolean.TRUE, KnxValueCodec.normalizeValue(DptType.DPT_1, 1));
        assertEquals(21.46, KnxValueCodec.normalizeValue(DptType.DPT_9_001, 21.456));
        assertNull(KnxValueCodec.normalizeValue(DptType.DPT_9_001, null));

        assertEquals("—", KnxValueCodec.formatValue(DptType.DPT_1, null));
        assertEquals("1 (ON / Home)", KnxValueCodec.formatValue(DptType.DPT_1, true));
        assertEquals("0 (OFF / Away)", KnxValueCodec.formatValue(DptType.DPT_1, false));
        assertEquals("23.5 °C", KnxValueCodec.formatValue(DptType.DPT_9_001, 23.5));

        CemiFrame f0 = new CemiFrame(CemiFrame.L_DATA_IND, false,
                PhysicalAddress.fromBytes((byte) 0x11, (byte) 0x01), GroupAddress.parse("1/2/3"),
                CemiFrame.APCI_GROUP_WRITE, 1, new byte[0]);
        assertEquals("1", KnxValueCodec.formatUnknownPayload(f0));

        CemiFrame f2 = new CemiFrame(CemiFrame.L_DATA_IND, false,
                PhysicalAddress.fromBytes((byte) 0x11, (byte) 0x01), GroupAddress.parse("1/2/3"),
                CemiFrame.APCI_GROUP_WRITE, 0, new byte[] { 0x0C, 0x33 });
        assertEquals("21.50 (2B)", KnxValueCodec.formatUnknownPayload(f2));

        CemiFrame f3 = new CemiFrame(CemiFrame.L_DATA_IND, false,
                PhysicalAddress.fromBytes((byte) 0x11, (byte) 0x01), GroupAddress.parse("1/2/3"),
                CemiFrame.APCI_GROUP_WRITE, 0, new byte[] { 0x0A, (byte) 0xFF, 0x10 });
        assertEquals("0a ff 10", KnxValueCodec.formatUnknownPayload(f3));
    }
}
