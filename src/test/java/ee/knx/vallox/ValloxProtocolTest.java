package ee.knx.vallox;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class ValloxProtocolTest {

    @Test
    void encodesReadTablesAndWriteDataRequestsLittleEndian() {
        // [3, 246, 0, 249] -> 03 00 F6 00 00 00 F9 00
        byte[] readTables = ValloxProtocol.encodeReadTablesRequest();
        assertArrayEquals(new byte[] {
                0x03, 0x00, (byte) 0xF6, 0x00, 0x00, 0x00, (byte) 0xF9, 0x00
        }, readTables);

        // Single write: A_CYC_EXTRA_TIMER (4614) = 25 -> words [4, 249, 4614, 25, 4892]
        byte[] write25 = ValloxProtocol.encodeWriteRequest(Map.of(ValloxProtocol.A_CYC_EXTRA_TIMER, 25));
        assertEquals(10, write25.length);
        ByteBuffer le = ByteBuffer.wrap(write25).order(ByteOrder.LITTLE_ENDIAN);
        assertEquals(4, le.getShort() & 0xFFFF);
        assertEquals(249, le.getShort() & 0xFFFF);
        assertEquals(4614, le.getShort() & 0xFFFF);
        assertEquals(25, le.getShort() & 0xFFFF);
        assertEquals((4 + 249 + 4614 + 25) & 0xFFFF, le.getShort() & 0xFFFF);
    }

    @Test
    void mapsRegisterOffsetsAndDecodes705WordReadTablesFrame() throws Exception {
        assertEquals(64, ValloxProtocol.calculateOffset(ValloxProtocol.A_CYC_FAN_SPEED));
        assertEquals(107, ValloxProtocol.calculateOffset(ValloxProtocol.A_CYC_STATE));
        assertEquals(112, ValloxProtocol.calculateOffset(ValloxProtocol.A_CYC_EXTRA_TIMER));
        assertEquals(114, ValloxProtocol.calculateOffset(ValloxProtocol.A_CYC_CELL_STATE));
        assertEquals(142, ValloxProtocol.calculateOffset(ValloxProtocol.A_CYC_IO_HEATER));
        assertEquals(189, ValloxProtocol.calculateOffset(ValloxProtocol.A_CYC_FIREPLACE_EXTR_FAN));
        assertEquals(190, ValloxProtocol.calculateOffset(ValloxProtocol.A_CYC_FIREPLACE_SUPP_FAN));
        assertEquals(195, ValloxProtocol.calculateOffset(ValloxProtocol.A_CYC_EXTRA_AIR_TEMP_TARGET));
        assertEquals(203, ValloxProtocol.calculateOffset(ValloxProtocol.A_CYC_AWAY_SPEED_SETTING));
        assertEquals(209, ValloxProtocol.calculateOffset(ValloxProtocol.A_CYC_HOME_SPEED_SETTING));
        assertEquals(215, ValloxProtocol.calculateOffset(ValloxProtocol.A_CYC_BOOST_SPEED_SETTING));
        assertEquals(247, ValloxProtocol.calculateOffset(ValloxProtocol.A_CYC_FIREPLACE_TIME));
        assertEquals(251, ValloxProtocol.calculateOffset(ValloxProtocol.A_CYC_SUPPLY_HEATING_ADJUST_MODE));
        assertEquals(270, ValloxProtocol.calculateOffset(ValloxProtocol.A_CYC_EXTRA_TIMER_ENABLED));

        ByteBuffer buf = ByteBuffer.allocate(ValloxProtocol.READ_TABLES_BYTE_LEN).order(ByteOrder.BIG_ENDIAN);
        short[] words = new short[ValloxProtocol.READ_TABLES_WORD_COUNT];
        words[ValloxProtocol.calculateOffset(ValloxProtocol.A_CYC_FAN_SPEED)] = 49;
        words[ValloxProtocol.calculateOffset(ValloxProtocol.A_CYC_TEMP_EXTRACT_AIR)] = (short) 29535; // 22.2 C
        words[ValloxProtocol.calculateOffset(ValloxProtocol.A_CYC_TEMP_EXHAUST_AIR)] = (short) 28575; // 12.6 C
        words[ValloxProtocol.calculateOffset(ValloxProtocol.A_CYC_TEMP_OUTDOOR_AIR)] = (short) 27795; // 4.8 C
        words[ValloxProtocol.calculateOffset(ValloxProtocol.A_CYC_TEMP_SUPPLY_CELL_AIR)] = (short) 29465; // 21.5 C
        words[ValloxProtocol.calculateOffset(ValloxProtocol.A_CYC_TEMP_SUPPLY_AIR)] = (short) 29445; // 21.3 C
        words[ValloxProtocol.calculateOffset(ValloxProtocol.A_CYC_RH_VALUE)] = 58;
        words[ValloxProtocol.calculateOffset(ValloxProtocol.A_CYC_STATE)] = ValloxProtocol.STATE_AWAY;
        words[ValloxProtocol.calculateOffset(ValloxProtocol.A_CYC_FIREPLACE_TIMER)] = 12;
        words[ValloxProtocol.calculateOffset(ValloxProtocol.A_CYC_EXTRA_TIMER)] = 19;
        words[ValloxProtocol.calculateOffset(ValloxProtocol.A_CYC_CELL_STATE)] = ValloxProtocol.CELL_BYPASS;
        words[ValloxProtocol.calculateOffset(ValloxProtocol.A_CYC_IO_HEATER)] = 1;
        words[ValloxProtocol.calculateOffset(ValloxProtocol.A_CYC_FIREPLACE_EXTR_FAN)] = 35;
        words[ValloxProtocol.calculateOffset(ValloxProtocol.A_CYC_FIREPLACE_SUPP_FAN)] = 75;
        words[ValloxProtocol.calculateOffset(ValloxProtocol.A_CYC_FIREPLACE_TIME)] = 15;
        words[ValloxProtocol.calculateOffset(ValloxProtocol.A_CYC_HOME_SPEED_SETTING)] = 49;
        words[ValloxProtocol.calculateOffset(ValloxProtocol.A_CYC_AWAY_SPEED_SETTING)] = 15;
        words[ValloxProtocol.calculateOffset(ValloxProtocol.A_CYC_BOOST_SPEED_SETTING)] = 74;
        words[ValloxProtocol.calculateOffset(ValloxProtocol.A_CYC_HOME_AIR_TEMP_TARGET)] = (short) 29115; // 18.0 C
        words[ValloxProtocol.calculateOffset(ValloxProtocol.A_CYC_AWAY_AIR_TEMP_TARGET)] = (short) 29015; // 17.0 C
        words[ValloxProtocol.calculateOffset(ValloxProtocol.A_CYC_BOOST_AIR_TEMP_TARGET)] = (short) 28815; // 15.0 C
        words[ValloxProtocol.calculateOffset(ValloxProtocol.A_CYC_EXTRA_AIR_TEMP_TARGET)] = (short) 27815; // 5.0 C
        words[ValloxProtocol.calculateOffset(ValloxProtocol.A_CYC_EXTRA_EXTR_FAN)] = 54;
        words[ValloxProtocol.calculateOffset(ValloxProtocol.A_CYC_EXTRA_SUPP_FAN)] = 46;
        words[ValloxProtocol.calculateOffset(ValloxProtocol.A_CYC_EXTRA_TIMER_ENABLED)] = 1;
        for (short w : words) {
            buf.putShort(w);
        }

        ValloxProtocol.ValloxData data = ValloxProtocol.decodeReadTablesResponse(buf.array());
        assertEquals(ValloxProtocol.STATE_AWAY, data.state());
        assertEquals(19, data.extraTimerMinutes());
        assertEquals(ValloxProtocol.CELL_BYPASS, data.cellState());
        assertTrue(data.isBypass());
        assertEquals("Bypass", data.cellStateLabel());
        assertEquals(49, data.fanSpeedPct());
        assertEquals(22.2, data.extractAirTempC(), 0.05);
        assertEquals(4.8, data.outdoorAirTempC(), 0.05);
        assertEquals(21.3, data.supplyAirTempC(), 0.05);
        assertEquals(49, data.homeSpeedPct());
        assertEquals(15, data.awaySpeedPct());
        assertEquals(74, data.boostSpeedPct());
        assertEquals(18.0, data.homeTargetTempC(), 0.05);
        assertEquals(17.0, data.awayTargetTempC(), 0.05);
        assertEquals(15.0, data.boostTargetTempC(), 0.05);
        assertEquals(5.0, data.extraTargetTempC(), 0.05);
        assertEquals(5.0, data.activeTargetTempC(), 0.05); // extraTimer > 0 takes precedence
        assertEquals(54, data.extraExtractFanPct());
        assertEquals(46, data.extraSupplyFanPct());
        assertTrue(data.extraTimerEnabled());
        assertEquals(1, data.ioHeater());
        assertTrue(data.isHeaterOn());
        assertEquals(12, data.fireplaceTimerMinutes());
        assertTrue(data.isFireplaceActive());
        assertFalse(data.isFireplaceIndefinite());
        assertEquals(35, data.fireplaceExtractFanPct());
        assertEquals(75, data.fireplaceSupplyFanPct());
        assertEquals(15, data.fireplaceTimeMinutes());
        assertEquals(58, data.rhPct());
        // extraTimer > 0 takes precedence -> average of extraExtractFanPct (54) and extraSupplyFanPct (46) = 50
        assertEquals(50, data.averageFanPct());
    }

    @Test
    void computesAverageFanPctAcrossAllModes() throws Exception {
        // Fireplace mode: (supply - extract) * 1.3 -> (60 - 0) * 1.3 = 78%
        assertEquals(78, decodeFireplaceFanPct(0, 60));
        // Fireplace mode: (70 - 40) * 1.3 = 39%
        assertEquals(39, decodeFireplaceFanPct(40, 70));
        // Fireplace mode overflow: (90 - 0) * 1.3 = 117 -> capped at 100%
        assertEquals(100, decodeFireplaceFanPct(0, 90));
        // Fireplace mode negative difference: (20 - 50) * 1.3 = -39 -> clamped to 0%
        assertEquals(0, decodeFireplaceFanPct(50, 20));

        // Boost mode: uses boostSpeedPct even if live A_CYC_FAN_SPEED lags at Home speed
        ByteBuffer boostBuf = ByteBuffer.allocate(ValloxProtocol.READ_TABLES_BYTE_LEN).order(ByteOrder.BIG_ENDIAN);
        short[] boostWords = new short[ValloxProtocol.READ_TABLES_WORD_COUNT];
        boostWords[ValloxProtocol.calculateOffset(ValloxProtocol.A_CYC_STATE)] = ValloxProtocol.STATE_HOME;
        boostWords[ValloxProtocol.calculateOffset(ValloxProtocol.A_CYC_BOOST_TIMER)] = 25;
        boostWords[ValloxProtocol.calculateOffset(ValloxProtocol.A_CYC_FAN_SPEED)] = 48;
        boostWords[ValloxProtocol.calculateOffset(ValloxProtocol.A_CYC_BOOST_SPEED_SETTING)] = 60;
        for (short w : boostWords) boostBuf.putShort(w);
        ValloxProtocol.ValloxData boostData = ValloxProtocol.decodeReadTablesResponse(boostBuf.array());
        assertEquals(60, boostData.averageFanPct());
        assertEquals(60, boostData.activeSupplyFanPct());

        // Home mode (including RH boost): follows live A_CYC_FAN_SPEED
        ByteBuffer homeBuf = ByteBuffer.allocate(ValloxProtocol.READ_TABLES_BYTE_LEN).order(ByteOrder.BIG_ENDIAN);
        short[] homeWords = new short[ValloxProtocol.READ_TABLES_WORD_COUNT];
        homeWords[ValloxProtocol.calculateOffset(ValloxProtocol.A_CYC_STATE)] = ValloxProtocol.STATE_HOME;
        homeWords[ValloxProtocol.calculateOffset(ValloxProtocol.A_CYC_FAN_SPEED)] = 64;
        homeWords[ValloxProtocol.calculateOffset(ValloxProtocol.A_CYC_HOME_SPEED_SETTING)] = 48;
        for (short w : homeWords) homeBuf.putShort(w);
        assertEquals(64, ValloxProtocol.decodeReadTablesResponse(homeBuf.array()).averageFanPct());
    }

    private static int decodeFireplaceFanPct(int extractPct, int supplyPct) throws Exception {
        ByteBuffer buf = ByteBuffer.allocate(ValloxProtocol.READ_TABLES_BYTE_LEN).order(ByteOrder.BIG_ENDIAN);
        short[] words = new short[ValloxProtocol.READ_TABLES_WORD_COUNT];
        words[ValloxProtocol.calculateOffset(ValloxProtocol.A_CYC_FAN_SPEED)] = (short) supplyPct;
        words[ValloxProtocol.calculateOffset(ValloxProtocol.A_CYC_FIREPLACE_TIMER)] = 15;
        words[ValloxProtocol.calculateOffset(ValloxProtocol.A_CYC_FIREPLACE_EXTR_FAN)] = (short) extractPct;
        words[ValloxProtocol.calculateOffset(ValloxProtocol.A_CYC_FIREPLACE_SUPP_FAN)] = (short) supplyPct;
        for (short w : words) buf.putShort(w);
        return ValloxProtocol.decodeReadTablesResponse(buf.array()).averageFanPct();
    }

    @Test
    void verifiesShortControlRepliesAndRejectsErrorCodes() throws Exception {
        // Big-endian ACK: [2, 245, 247]
        byte[] beAck = ByteBuffer.allocate(6).order(ByteOrder.BIG_ENDIAN)
                .putShort((short) 2).putShort((short) 245).putShort((short) 247).array();
        assertDoesNotThrow(() -> ValloxProtocol.verifyWriteReply(beAck));

        // Little-endian DATA_SEND_REPLY: [2, 248, 250]
        byte[] leAck = ByteBuffer.allocate(6).order(ByteOrder.LITTLE_ENDIAN)
                .putShort((short) 2).putShort((short) 248).putShort((short) 250).array();
        assertDoesNotThrow(() -> ValloxProtocol.verifyWriteReply(leAck));

        // Error reply 251 (checksum error)
        byte[] errReply = ByteBuffer.allocate(6).order(ByteOrder.BIG_ENDIAN)
                .putShort((short) 2).putShort((short) 251).putShort((short) 253).array();
        assertThrows(IOException.class, () -> ValloxProtocol.verifyWriteReply(errReply));

        // Truncated reply, invalid checksum, and unknown reply code are rejected
        assertThrows(IOException.class, () -> ValloxProtocol.verifyWriteReply(new byte[] {0x00, 0x02}));
        byte[] badChecksum = ByteBuffer.allocate(6).order(ByteOrder.BIG_ENDIAN)
                .putShort((short) 2).putShort((short) 245).putShort((short) 999).array();
        assertThrows(IOException.class, () -> ValloxProtocol.verifyWriteReply(badChecksum));
        byte[] unknownCode = ByteBuffer.allocate(6).order(ByteOrder.BIG_ENDIAN)
                .putShort((short) 2).putShort((short) 100).putShort((short) 102).array();
        assertThrows(IOException.class, () -> ValloxProtocol.verifyWriteReply(unknownCode));
        assertThrows(IllegalArgumentException.class, () -> ValloxProtocol.celsiusToCentiKelvin(Double.NaN));

        // Multi-register write preserves insertion order
        Map<Integer, Integer> multi = new LinkedHashMap<>();
        multi.put(ValloxProtocol.A_CYC_EXTRA_TIMER, 0);
        multi.put(ValloxProtocol.A_CYC_STATE, ValloxProtocol.STATE_AWAY);
        byte[] multiBytes = ValloxProtocol.encodeWriteRequest(multi);
        assertEquals(14, multiBytes.length);
    }

    @Test
    void preservesIndefiniteBoostAndDemoExtraTimers() throws Exception {
        ByteBuffer buf = ByteBuffer.allocate(ValloxProtocol.READ_TABLES_BYTE_LEN).order(ByteOrder.BIG_ENDIAN);
        short[] words = new short[ValloxProtocol.READ_TABLES_WORD_COUNT];
        words[ValloxProtocol.calculateOffset(ValloxProtocol.A_CYC_STATE)] = ValloxProtocol.STATE_HOME;
        words[ValloxProtocol.calculateOffset(ValloxProtocol.A_CYC_BOOST_TIMER)] = (short) ValloxProtocol.TIMER_INDEFINITE;
        words[ValloxProtocol.calculateOffset(ValloxProtocol.A_CYC_HOME_AIR_TEMP_TARGET)] = (short) 29115; // 18.0 C
        words[ValloxProtocol.calculateOffset(ValloxProtocol.A_CYC_BOOST_AIR_TEMP_TARGET)] = (short) 28815; // 15.0 C
        for (short w : words) {
            buf.putShort(w);
        }
        ValloxProtocol.ValloxData data = ValloxProtocol.decodeReadTablesResponse(buf.array());
        assertEquals(ValloxProtocol.TIMER_INDEFINITE, data.boostTimerMinutes());
        assertTrue(data.isBoostIndefinite());
        assertEquals(15.0, data.activeTargetTempC(), 0.05);

        DemoValloxClient demo = new DemoValloxClient("127.0.0.1", 80);
        demo.writeRegisters(Map.of(ValloxProtocol.A_CYC_EXTRA_TIMER, ValloxProtocol.TIMER_INDEFINITE));
        assertFalse(demo.tickMinute(), "Indefinite extra timer must not decrement on tickMinute");
        assertEquals(ValloxProtocol.TIMER_INDEFINITE, demo.readTables().extraTimerMinutes());
        assertTrue(demo.readTables().isExtraIndefinite());
    }

    @Test
    void estimatesHeaterWattsFromSupplyCellDeltaAndActiveSupplyFan() {
        java.time.Instant now = java.time.Instant.now();

        // Heater OFF -> 0 W even if supplyAir > supplyCellAir
        ValloxProtocol.ValloxData heaterOff = valloxDataForHeater(
                0, 50, 0.0, 14.0, 18.0, 0, now);
        assertEquals(0, heaterOff.estimatedHeaterWatts());

        // Heater ON, Home mode 50% fan, supplyCell=14.0 -> supply=18.0 (ΔT=4.0 °C)
        // Q = 81.0 * 0.50 = 40.5 l/s; P = 1.22 * 40.5 * 4.0 = 197.64 -> 198 W
        ValloxProtocol.ValloxData homeHeating = valloxDataForHeater(
                0, 50, -5.0, 14.0, 18.0, 1, now);
        assertEquals(50, homeHeating.activeSupplyFanPct());
        assertEquals(198, homeHeating.estimatedHeaterWatts());

        // Fireplace mode: extract=0%, supply=70% (fanSpeedPct may be lower/average, must use fireplaceSupplyFanPct)
        // supplyCell=10.0 -> supply=18.0 (ΔT=8.0 °C); Q = 81.0 * 0.70 = 56.7 l/s; P = 1.22 * 56.7 * 8.0 = 553.39 -> 553 W
        ValloxProtocol.ValloxData fireplaceHeating = valloxDataForHeater(
                15, 35, 2.0, 10.0, 18.0, 1, now);
        assertEquals(70, fireplaceHeating.activeSupplyFanPct());
        assertEquals(553, fireplaceHeating.estimatedHeaterWatts());

        // Fireplace cell cools further (supplyCell=2.0 -> supply=18.0, ΔT=16.0 °C): clamped to 900 W
        ValloxProtocol.ValloxData clampedHeating = valloxDataForHeater(
                10, 35, -5.0, 2.0, 18.0, 1, now);
        assertEquals(ValloxProtocol.POST_HEATER_MAX_WATTS, clampedHeating.estimatedHeaterWatts());

        // Negative/zero deltaT with heater on -> 0 W
        ValloxProtocol.ValloxData zeroDelta = valloxDataForHeater(
                15, 35, 10.0, 18.5, 18.0, 1, now);
        assertEquals(0, zeroDelta.estimatedHeaterWatts());
    }

    private static ValloxProtocol.ValloxData valloxDataForHeater(
            int fireplaceTimer,
            int fanSpeedPct,
            double outdoorC,
            double supplyCellC,
            double supplyC,
            int ioHeater,
            java.time.Instant now
    ) {
        return new ValloxProtocol.ValloxData(
                ValloxProtocol.STATE_HOME, 0, 0, fireplaceTimer, ValloxProtocol.CELL_HEAT_RECOVERY,
                fanSpeedPct, 22.0, 12.0, outdoorC, supplyCellC, supplyC, 45,
                50, 15, 74, 18.0, 18.0, 15.0, 5.0,
                48, 48, true, 0, 70, 15, ioHeater,
                ValloxProtocol.SUPPLY_HEATING_ADJUST_SUPPLY,
                57, 90, ValloxProtocol.FILTER_REMINDER_ENABLED,
                LocalDate.of(2026, 11, 9), LocalDate.of(2026, 12, 12),
                false, 0, List.of(), now);
    }

    @Test
    void decodesFilterReminderRegistersAndEvaluatesDueDate() throws Exception {
        assertEquals(118, ValloxProtocol.calculateOffset(ValloxProtocol.A_CYC_REMAINING_TIME_FOR_FILTER));
        assertEquals(119, ValloxProtocol.calculateOffset(ValloxProtocol.A_CYC_LIMP_MODE));
        assertEquals(134, ValloxProtocol.calculateOffset(ValloxProtocol.A_CYC_DAY));
        assertEquals(205, ValloxProtocol.calculateOffset(ValloxProtocol.A_CYC_FILTER_REMINDER_DISABLED));
        assertEquals(239, ValloxProtocol.calculateOffset(ValloxProtocol.A_CYC_FILTER_CHANGE_INTERVAL));
        assertEquals(248, ValloxProtocol.calculateOffset(ValloxProtocol.A_CYC_FILTER_CHANGED_DAY));
        assertEquals(298, ValloxProtocol.calculateOffset(ValloxProtocol.A_CYC_TOTAL_FAULT_COUNT));
        assertEquals(299, ValloxProtocol.calculateOffset(ValloxProtocol.A_CYC_FAULT_CODE));

        // Upcoming filter change: changed 2026-11-09, interval 90d -> next 2027-02-07, today 2026-12-12, 57d left
        short[] words = new short[ValloxProtocol.READ_TABLES_WORD_COUNT];
        words[ValloxProtocol.calculateOffset(ValloxProtocol.A_CYC_FILTER_CHANGED_DAY)] = 9;
        words[ValloxProtocol.calculateOffset(ValloxProtocol.A_CYC_FILTER_CHANGED_MONTH)] = 11;
        words[ValloxProtocol.calculateOffset(ValloxProtocol.A_CYC_FILTER_CHANGED_YEAR)] = 26;
        words[ValloxProtocol.calculateOffset(ValloxProtocol.A_CYC_FILTER_CHANGE_INTERVAL)] = 90;
        words[ValloxProtocol.calculateOffset(ValloxProtocol.A_CYC_FILTER_REMINDER_DISABLED)] = 0;
        words[ValloxProtocol.calculateOffset(ValloxProtocol.A_CYC_REMAINING_TIME_FOR_FILTER)] = 57;
        words[ValloxProtocol.calculateOffset(ValloxProtocol.A_CYC_DAY)] = 12;
        words[ValloxProtocol.calculateOffset(ValloxProtocol.A_CYC_MONTH)] = 12;
        words[ValloxProtocol.calculateOffset(ValloxProtocol.A_CYC_YEAR)] = 26;

        ValloxProtocol.ValloxData upcoming = decodeWords(words);
        assertEquals(LocalDate.of(2026, 11, 9), upcoming.filterChangedDate());
        assertEquals(LocalDate.of(2027, 2, 7), upcoming.filterNextChangeDate());
        assertEquals(57, upcoming.remainingFilterDays());
        assertTrue(upcoming.isFilterReminderEnabled());
        assertFalse(upcoming.isFilterChangeDue());

        // Overdue filter change: remaining days = 0 and device date past next change date
        words[ValloxProtocol.calculateOffset(ValloxProtocol.A_CYC_REMAINING_TIME_FOR_FILTER)] = 0;
        words[ValloxProtocol.calculateOffset(ValloxProtocol.A_CYC_DAY)] = 10;
        words[ValloxProtocol.calculateOffset(ValloxProtocol.A_CYC_MONTH)] = 2;
        words[ValloxProtocol.calculateOffset(ValloxProtocol.A_CYC_YEAR)] = 27;
        ValloxProtocol.ValloxData overdue = decodeWords(words);
        assertTrue(overdue.isFilterChangeDue());

        // Disabled reminder suppresses due status
        words[ValloxProtocol.calculateOffset(ValloxProtocol.A_CYC_FILTER_REMINDER_DISABLED)] =
                ValloxProtocol.FILTER_REMINDER_DISABLED;
        ValloxProtocol.ValloxData disabled = decodeWords(words);
        assertFalse(disabled.isFilterReminderEnabled());
        assertFalse(disabled.isFilterChangeDue());

        // DemoValloxClient defaults to overdue filter reminder
        DemoValloxClient demo = new DemoValloxClient("127.0.0.1", 80);
        ValloxProtocol.ValloxData demoData = demo.readTables();
        assertTrue(demoData.isFilterChangeDue(), "Demo mode must default to filter change due");
        assertFalse(demoData.hasActiveFault(), "Demo mode must default to no active faults");
    }

    @Test
    void decodesFaultLogEntriesSeverityStatusAndLimpMode() throws Exception {
        short[] words = new short[ValloxProtocol.READ_TABLES_WORD_COUNT];
        words[ValloxProtocol.calculateOffset(ValloxProtocol.A_CYC_LIMP_MODE)] = 1;
        words[ValloxProtocol.calculateOffset(ValloxProtocol.A_CYC_TOTAL_FAULT_COUNT)] = 2;

        // Slot 0: Code 1 (Extract air fan), Severe (1), Active (1), 3 occurrences
        int slot0 = ValloxProtocol.A_CYC_FAULT_CODE;
        LocalDate first0 = LocalDate.of(2026, 12, 10);
        LocalDate last0 = LocalDate.of(2026, 12, 12);
        words[ValloxProtocol.calculateOffset(slot0)] = 1;
        words[ValloxProtocol.calculateOffset(slot0 + 1)] = ValloxProtocol.FAULT_SEVERITY_SEVERE;
        words[ValloxProtocol.calculateOffset(slot0 + 2)] = (short) ValloxProtocol.encodeFaultDate(first0);
        words[ValloxProtocol.calculateOffset(slot0 + 3)] = (short) ValloxProtocol.encodeFaultDate(last0);
        words[ValloxProtocol.calculateOffset(slot0 + 4)] = 3;
        words[ValloxProtocol.calculateOffset(slot0 + 5)] = ValloxProtocol.FAULT_STATUS_ACTIVE;

        // Slot 1: Code 23 (Low supply air temperature), Mild (2), Solved (2), 1 occurrence
        int slot1 = ValloxProtocol.A_CYC_FAULT_CODE + ValloxProtocol.FAULT_SLOT_WORDS;
        LocalDate first1 = LocalDate.of(2026, 11, 25);
        words[ValloxProtocol.calculateOffset(slot1)] = 23;
        words[ValloxProtocol.calculateOffset(slot1 + 1)] = 2;
        words[ValloxProtocol.calculateOffset(slot1 + 2)] = (short) ValloxProtocol.encodeFaultDate(first1);
        words[ValloxProtocol.calculateOffset(slot1 + 3)] = (short) ValloxProtocol.encodeFaultDate(first1);
        words[ValloxProtocol.calculateOffset(slot1 + 4)] = 1;
        words[ValloxProtocol.calculateOffset(slot1 + 5)] = ValloxProtocol.FAULT_STATUS_SOLVED;

        ValloxProtocol.ValloxData data = decodeWords(words);
        assertTrue(data.limpMode());
        assertEquals(2, data.totalFaultCount());
        assertEquals(1, data.activeFaultCount());
        assertTrue(data.hasActiveFault());
        assertEquals(2, data.faults().size());

        ValloxProtocol.ValloxFault f0 = data.faults().get(0);
        assertEquals(1, f0.code());
        assertEquals("Extract air fan", f0.message());
        assertTrue(f0.isSevere());
        assertEquals("Severe", f0.severityLabel());
        assertTrue(f0.isActive());
        assertEquals("Active", f0.statusLabel());
        assertEquals(3, f0.count());
        assertEquals(first0, f0.firstDate());
        assertEquals(last0, f0.lastDate());

        ValloxProtocol.ValloxFault f1 = data.faults().get(1);
        assertEquals(23, f1.code());
        assertEquals("Low supply air temperature", f1.message());
        assertFalse(f1.isSevere());
        assertEquals("Mild", f1.severityLabel());
        assertFalse(f1.isActive());
        assertTrue(f1.isSolved());
        assertEquals("Solved", f1.statusLabel());
        assertEquals(first1, f1.firstDate());

        // Only solved faults with limpMode=0 -> hasActiveFault is false
        words[ValloxProtocol.calculateOffset(ValloxProtocol.A_CYC_LIMP_MODE)] = 0;
        words[ValloxProtocol.calculateOffset(slot0 + 5)] = ValloxProtocol.FAULT_STATUS_SOLVED;
        ValloxProtocol.ValloxData solvedOnly = decodeWords(words);
        assertFalse(solvedOnly.limpMode());
        assertEquals(0, solvedOnly.activeFaultCount());
        assertFalse(solvedOnly.hasActiveFault());
        assertEquals(2, solvedOnly.faults().size());
    }

    @Test
    void decodesSupplyHeatingAdjustModeRegister() throws Exception {
        short[] words = new short[ValloxProtocol.READ_TABLES_WORD_COUNT];

        words[ValloxProtocol.calculateOffset(ValloxProtocol.A_CYC_SUPPLY_HEATING_ADJUST_MODE)] =
                ValloxProtocol.SUPPLY_HEATING_ADJUST_SUPPLY;
        ValloxProtocol.ValloxData supply = decodeWords(words);
        assertEquals(0, supply.supplyHeatingAdjustMode());
        assertTrue(supply.isSupplyHeatingAdjustSupplyAir());
        assertEquals("Supply air", supply.supplyHeatingAdjustModeLabel());

        words[ValloxProtocol.calculateOffset(ValloxProtocol.A_CYC_SUPPLY_HEATING_ADJUST_MODE)] =
                ValloxProtocol.SUPPLY_HEATING_ADJUST_EXTRACT;
        ValloxProtocol.ValloxData extract = decodeWords(words);
        assertEquals(1, extract.supplyHeatingAdjustMode());
        assertFalse(extract.isSupplyHeatingAdjustSupplyAir());
        assertEquals("Extract air", extract.supplyHeatingAdjustModeLabel());

        words[ValloxProtocol.calculateOffset(ValloxProtocol.A_CYC_SUPPLY_HEATING_ADJUST_MODE)] =
                ValloxProtocol.SUPPLY_HEATING_ADJUST_COOLING;
        ValloxProtocol.ValloxData cooling = decodeWords(words);
        assertEquals(2, cooling.supplyHeatingAdjustMode());
        assertFalse(cooling.isSupplyHeatingAdjustSupplyAir());
        assertEquals("Cooling", cooling.supplyHeatingAdjustModeLabel());

        words[ValloxProtocol.calculateOffset(ValloxProtocol.A_CYC_SUPPLY_HEATING_ADJUST_MODE)] = 3;
        ValloxProtocol.ValloxData other = decodeWords(words);
        assertEquals(3, other.supplyHeatingAdjustMode());
        assertFalse(other.isSupplyHeatingAdjustSupplyAir());
        assertEquals("Mode 3", other.supplyHeatingAdjustModeLabel());
    }

    private static ValloxProtocol.ValloxData decodeWords(short[] words) throws IOException {
        ByteBuffer buf = ByteBuffer.allocate(ValloxProtocol.READ_TABLES_BYTE_LEN).order(ByteOrder.BIG_ENDIAN);
        for (short w : words) {
            buf.putShort(w);
        }
        return ValloxProtocol.decodeReadTablesResponse(buf.array());
    }
}
