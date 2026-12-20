package ee.knx.vallox;

import org.jspecify.annotations.Nullable;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.time.DateTimeException;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Binary wire codec and register offset mapping for Vallox MV WebSocket protocol (SW 2.0.x).
 */
public final class ValloxProtocol {

    public static final int CMD_READ_TABLES = 246;
    public static final int CMD_WRITE_DATA = 249;

    public static final int REPLY_ACK = 245;
    public static final int REPLY_DATA_SEND = 248;

    public static final int READ_TABLES_WORD_COUNT = 705;
    public static final int READ_TABLES_BYTE_LEN = READ_TABLES_WORD_COUNT * 2;

    // Key register addresses
    public static final int A_CYC_FAN_SPEED = 4353;
    public static final int A_CYC_TEMP_EXTRACT_AIR = 4354;
    public static final int A_CYC_TEMP_EXHAUST_AIR = 4355;
    public static final int A_CYC_TEMP_OUTDOOR_AIR = 4356;
    public static final int A_CYC_TEMP_SUPPLY_CELL_AIR = 4357;
    public static final int A_CYC_TEMP_SUPPLY_AIR = 4358;
    public static final int A_CYC_RH_VALUE = 4363;

    public static final int A_CYC_STATE = 4609; // 0 = Home, 1 = Away
    public static final int A_CYC_BOOST_TIMER = 4612;
    public static final int A_CYC_FIREPLACE_TIMER = 4613;
    public static final int A_CYC_EXTRA_TIMER = 4614;
    public static final int A_CYC_CELL_STATE = 4616; // 0=Heat recovery, 1=Cool recovery, 2=Bypass, 3=Defrosting
    public static final int A_CYC_REMAINING_TIME_FOR_FILTER = 4620; // Remaining days until filter change reminder
    public static final int A_CYC_LIMP_MODE = 4621; // 0=normal, >0=critical fault / limp mode
    public static final int A_CYC_DAY = 4851;
    public static final int A_CYC_MONTH = 4852;
    public static final int A_CYC_YEAR = 4853; // Two-digit year (years since 2000)
    public static final int A_CYC_IO_HEATER = 4868; // g_cyclone_output: live post-heater output state (0=off, >0=on)

    public static final int A_CYC_FIREPLACE_EXTR_FAN = 20487;
    public static final int A_CYC_FIREPLACE_SUPP_FAN = 20488;
    public static final int A_CYC_EXTRA_AIR_TEMP_TARGET = 20493;
    public static final int A_CYC_EXTRA_EXTR_FAN = 20494;
    public static final int A_CYC_EXTRA_SUPP_FAN = 20495;
    public static final int A_CYC_AWAY_SPEED_SETTING = 20501;
    public static final int A_CYC_AWAY_AIR_TEMP_TARGET = 20502;
    public static final int A_CYC_FILTER_REMINDER_DISABLED = 20503; // 0=on, 1=off, 2=auto reset
    public static final int A_CYC_HOME_SPEED_SETTING = 20507;
    public static final int A_CYC_HOME_AIR_TEMP_TARGET = 20508;
    public static final int A_CYC_BOOST_SPEED_SETTING = 20513;
    public static final int A_CYC_BOOST_AIR_TEMP_TARGET = 20514;
    public static final int A_CYC_FILTER_CHANGE_INTERVAL = 20537; // Filter reminder interval in days (e.g. 90, 180)
    public static final int A_CYC_FIREPLACE_TIME = 20545;
    public static final int A_CYC_FILTER_CHANGED_DAY = 20546;
    public static final int A_CYC_FILTER_CHANGED_MONTH = 20547;
    public static final int A_CYC_FILTER_CHANGED_YEAR = 20548; // Two-digit year (years since 2000)
    public static final int A_CYC_SUPPLY_HEATING_ADJUST_MODE = 20549; // 0=Supply air, 1=Extract air, 2=Cooling
    public static final int A_CYC_EXTRA_TIMER_ENABLED = 21772;

    public static final int A_CYC_TOTAL_FAULT_COUNT = 36865; // Number of stored fault entries (0..33)
    public static final int A_CYC_FAULT_CODE = 36866; // Start of 33 fault slots x 6 registers (36866..37063)

    public static final int MAX_FAULT_SLOTS = 33;
    public static final int FAULT_SLOT_WORDS = 6;

    public static final int FILTER_REMINDER_ENABLED = 0;
    public static final int FILTER_REMINDER_DISABLED = 1;
    public static final int FILTER_REMINDER_AUTO_RESET = 2;

    public static final int FAULT_SEVERITY_SEVERE = 1;
    public static final int FAULT_STATUS_INACTIVE = 0;
    public static final int FAULT_STATUS_ACTIVE = 1;
    public static final int FAULT_STATUS_SOLVED = 2;

    public static final int TIMER_INDEFINITE = 65535;
    public static final double MIN_TARGET_TEMP_C = 5.0;
    public static final double MAX_TARGET_TEMP_C = 18.0;

    public static final int STATE_HOME = 0;
    public static final int STATE_AWAY = 1;

    public static final int CELL_HEAT_RECOVERY = 0;
    public static final int CELL_COOL_RECOVERY = 1;
    public static final int CELL_BYPASS = 2;
    public static final int CELL_DEFROSTING = 3;

    public static final int SUPPLY_HEATING_ADJUST_SUPPLY = 0;
    public static final int SUPPLY_HEATING_ADJUST_EXTRACT = 1;
    public static final int SUPPLY_HEATING_ADJUST_COOLING = 2;

    // Vallox 096 MV L post-heater power estimation constants:
    // P = rho * cp * Q_supply * (T_supply - T_supply_cell), clamped to 0..900 W
    public static final double VALLOX_096_MAX_SUPPLY_AIRFLOW_LPS = 81.0; // Rated max supply airflow @ 100 Pa (l/s)
    public static final double AIR_VOLUMETRIC_HEAT_CAPACITY_W_PER_LPS_C = 1.22; // rho * cp (~1.22 W / (l/s * °C))
    public static final int POST_HEATER_MAX_WATTS = 900; // Rated electric post-heater capacity (W)

    private static final int[][] TABLE_BLOCKS = {
            {0, 35, 0},
            {256, 282, 36},
            {4352, 4394, 63},
            {4608, 4632, 106},
            {4848, 4854, 131},
            {4864, 4870, 138},
            {5120, 5126, 145},
            {8192, 8221, 152},
            {20480, 20555, 182},
            {21760, 21782, 258},
            {32768, 32783, 281},
            {36864, 37063, 297},
            {40960, 41128, 497}
    };

    public record ValloxFault(
            int slot,
            int code,
            int severity,
            @Nullable LocalDate firstDate,
            @Nullable LocalDate lastDate,
            int count,
            int status
    ) {
        public boolean isActive() {
            return status == FAULT_STATUS_ACTIVE;
        }

        public boolean isSolved() {
            return status == FAULT_STATUS_SOLVED;
        }

        public boolean isSevere() {
            return severity == FAULT_SEVERITY_SEVERE;
        }

        public String message() {
            return ValloxProtocol.faultCodeLabel(code);
        }

        public String severityLabel() {
            return ValloxProtocol.faultSeverityLabel(severity);
        }

        public String statusLabel() {
            return ValloxProtocol.faultStatusLabel(status);
        }
    }

    public record ValloxData(
            int state,
            int extraTimerMinutes,
            int boostTimerMinutes,
            int fireplaceTimerMinutes,
            int cellState,
            int fanSpeedPct,
            double extractAirTempC,
            double exhaustAirTempC,
            double outdoorAirTempC,
            double supplyCellAirTempC,
            double supplyAirTempC,
            int rhPct,
            int homeSpeedPct,
            int awaySpeedPct,
            int boostSpeedPct,
            double homeTargetTempC,
            double awayTargetTempC,
            double boostTargetTempC,
            double extraTargetTempC,
            int extraExtractFanPct,
            int extraSupplyFanPct,
            boolean extraTimerEnabled,
            int fireplaceExtractFanPct,
            int fireplaceSupplyFanPct,
            int fireplaceTimeMinutes,
            int ioHeater,
            int supplyHeatingAdjustMode,
            int remainingFilterDays,
            int filterChangeIntervalDays,
            int filterReminderDisabled,
            @Nullable LocalDate filterChangedDate,
            @Nullable LocalDate deviceDate,
            boolean limpMode,
            int totalFaultCount,
            List<ValloxFault> faults,
            Instant updatedAt
    ) {
        public ValloxData {
            faults = faults != null ? List.copyOf(faults) : List.of();
        }

        public @Nullable LocalDate filterNextChangeDate() {
            if (filterChangedDate == null || filterChangeIntervalDays <= 0) {
                return null;
            }
            return filterChangedDate.plusDays(filterChangeIntervalDays);
        }

        public boolean isFilterReminderEnabled() {
            return filterReminderDisabled != FILTER_REMINDER_DISABLED;
        }

        public boolean isFilterChangeDue() {
            LocalDate ref = (deviceDate != null && deviceDate.getYear() >= 2020)
                    ? deviceDate
                    : LocalDate.now();
            return isFilterChangeDue(ref);
        }

        public boolean isFilterChangeDue(@Nullable LocalDate referenceDate) {
            if (!isFilterReminderEnabled()) {
                return false;
            }
            LocalDate nextDate = filterNextChangeDate();
            if (nextDate == null) {
                return false;
            }
            if (remainingFilterDays <= 0) {
                return true;
            }
            return referenceDate != null && !referenceDate.isBefore(nextDate);
        }

        public int activeFaultCount() {
            int count = 0;
            for (ValloxFault f : faults) {
                if (f.isActive()) {
                    count++;
                }
            }
            return count;
        }

        public boolean hasActiveFault() {
            return limpMode || activeFaultCount() > 0;
        }
        public String cellStateLabel() {
            return ValloxProtocol.cellStateName(cellState);
        }

        public boolean isBypass() {
            return cellState == CELL_BYPASS;
        }

        public boolean isHeaterOn() {
            return ioHeater > 0;
        }

        public boolean isSupplyHeatingAdjustSupplyAir() {
            return supplyHeatingAdjustMode == SUPPLY_HEATING_ADJUST_SUPPLY;
        }

        public String supplyHeatingAdjustModeLabel() {
            return ValloxProtocol.supplyHeatingAdjustModeLabel(supplyHeatingAdjustMode);
        }

        public boolean isFireplaceActive() {
            return fireplaceTimerMinutes > 0;
        }

        public boolean isFireplaceIndefinite() {
            return fireplaceTimerMinutes == TIMER_INDEFINITE;
        }

        public boolean isExtraIndefinite() {
            return extraTimerMinutes == TIMER_INDEFINITE;
        }

        public boolean isBoostActive() {
            return boostTimerMinutes > 0;
        }

        public boolean isBoostIndefinite() {
            return boostTimerMinutes == TIMER_INDEFINITE;
        }

        public double activeTargetTempC() {
            if (extraTimerMinutes > 0) {
                return extraTargetTempC;
            }
            if (boostTimerMinutes > 0) {
                return boostTargetTempC;
            }
            return state == STATE_AWAY ? awayTargetTempC : homeTargetTempC;
        }

        /**
         * Effective fan percentage (0..100%) for logging and charting:
         * <ul>
         *   <li>Extra (Cooling): rounded average of supply and extract fan percentages.</li>
         *   <li>Boost: configured {@code boostSpeedPct} (falling back to {@code A_CYC_FAN_SPEED} if unset).</li>
         *   <li>Fireplace: {@code (supply - extract) * 1.3} clamped to {@code 0..100} to account for
         *       the stovetop hood running alongside Fireplace mode.</li>
         *   <li>Home / Away: live {@code A_CYC_FAN_SPEED} percentage (both fans share speed).</li>
         * </ul>
         */
        public int averageFanPct() {
            int pct;
            if (extraTimerMinutes > 0) {
                pct = (int) Math.round((extraExtractFanPct + extraSupplyFanPct) / 2.0);
            } else if (boostTimerMinutes > 0) {
                pct = boostSpeedPct > 0 ? boostSpeedPct : fanSpeedPct;
            } else if (fireplaceTimerMinutes > 0) {
                pct = (int) Math.round((fireplaceSupplyFanPct - fireplaceExtractFanPct) * 1.3);
            } else {
                pct = fanSpeedPct;
            }
            return Math.max(0, Math.min(100, pct));
        }

        /**
         * Active supply fan percentage (0..100%) for the current operating mode,
         * used to estimate supply volumetric airflow through the post-heater.
         */
        public int activeSupplyFanPct() {
            int pct;
            if (extraTimerMinutes > 0) {
                pct = extraSupplyFanPct;
            } else if (boostTimerMinutes > 0) {
                pct = boostSpeedPct > 0 ? boostSpeedPct : fanSpeedPct;
            } else if (fireplaceTimerMinutes > 0) {
                pct = fireplaceSupplyFanPct;
            } else {
                pct = fanSpeedPct;
            }
            return Math.max(0, Math.min(100, pct));
        }

        /**
         * Estimates live electric post-heater power in Watts (0..900 W) from the temperature
         * rise across the post-heater ({@code supplyAirTempC - supplyCellAirTempC}) and the
         * active supply fan airflow. Returns 0 when {@code A_CYC_IO_HEATER} is off, airflow is 0,
         * or {@code supplyAirTempC <= supplyCellAirTempC}.
         */
        public int estimatedHeaterWatts() {
            if (!isHeaterOn()) {
                return 0;
            }
            int supplyPct = activeSupplyFanPct();
            if (supplyPct <= 0) {
                return 0;
            }
            double deltaT = supplyAirTempC - supplyCellAirTempC;
            if (!Double.isFinite(deltaT) || deltaT <= 0.0) {
                return 0;
            }
            double airflowLps = VALLOX_096_MAX_SUPPLY_AIRFLOW_LPS * (supplyPct / 100.0);
            double watts = AIR_VOLUMETRIC_HEAT_CAPACITY_W_PER_LPS_C * airflowLps * deltaT;
            return Math.max(0, Math.min(POST_HEATER_MAX_WATTS, (int) Math.round(watts)));
        }
    }

    private ValloxProtocol() {}

    /**
     * Build fixed 8-byte little-endian request frame for WS_WEB_UI_COMMAND_READ_TABLES (246).
     */
    public static byte[] encodeReadTablesRequest() {
        return packLittleEndianWords(new int[] {3, CMD_READ_TABLES, 0, 249});
    }

    /**
     * Build little-endian request frame for WS_WEB_UI_COMMAND_WRITE_DATA (249).
     * Words: [2 + 2*N, 249, addr_0, val_0, ..., checksum]
     */
    public static byte[] encodeWriteRequest(Map<Integer, Integer> registerValues) {
        if (registerValues == null || registerValues.isEmpty()) {
            throw new IllegalArgumentException("At least one register write is required");
        }
        int n = registerValues.size();
        int totalWords = 3 + 2 * n;
        if (totalWords * 2 > 65_535) {
            throw new IllegalArgumentException("Too many register writes in one frame: " + n);
        }
        int[] words = new int[totalWords];
        words[0] = (totalWords - 1) & 0xFFFF;
        words[1] = CMD_WRITE_DATA;
        int idx = 2;
        for (Map.Entry<Integer, Integer> entry : registerValues.entrySet()) {
            Integer addr = entry.getKey();
            Integer val = entry.getValue();
            if (addr == null || addr < 0 || addr > 0xFFFF) {
                throw new IllegalArgumentException("Register address out of uint16 range: " + addr);
            }
            if (val == null || val < 0 || val > 0xFFFF) {
                throw new IllegalArgumentException("Register value out of uint16 range: " + val);
            }
            words[idx++] = addr;
            words[idx++] = val;
        }
        int sum = 0;
        for (int i = 0; i < totalWords - 1; i++) {
            sum = (sum + words[i]) & 0xFFFF;
        }
        words[totalWords - 1] = sum;
        return packLittleEndianWords(words);
    }

    public static ValloxData decodeReadTablesResponse(byte[] payload) throws IOException {
        if (payload == null || payload.length < READ_TABLES_BYTE_LEN) {
            throw new IOException("Unexpected Vallox READ_TABLES length: "
                    + (payload == null ? 0 : payload.length) + " bytes (expected " + READ_TABLES_BYTE_LEN + ")");
        }
        ByteBuffer buf = ByteBuffer.wrap(payload, 0, READ_TABLES_BYTE_LEN).order(ByteOrder.BIG_ENDIAN);
        int[] words = new int[READ_TABLES_WORD_COUNT];
        for (int i = 0; i < READ_TABLES_WORD_COUNT; i++) {
            words[i] = buf.getShort() & 0xFFFF;
        }

        int extraTimer = readReg(words, A_CYC_EXTRA_TIMER);
        LocalDate filterChangedDate = decodeYmdDate(
                readReg(words, A_CYC_FILTER_CHANGED_YEAR),
                readReg(words, A_CYC_FILTER_CHANGED_MONTH),
                readReg(words, A_CYC_FILTER_CHANGED_DAY)
        );
        LocalDate deviceDate = decodeYmdDate(
                readReg(words, A_CYC_YEAR),
                readReg(words, A_CYC_MONTH),
                readReg(words, A_CYC_DAY)
        );
        int totalFaultCount = readReg(words, A_CYC_TOTAL_FAULT_COUNT);
        int faultSlots = Math.min(totalFaultCount, MAX_FAULT_SLOTS);
        List<ValloxFault> faults = new ArrayList<>(faultSlots);
        for (int i = 0; i < faultSlots; i++) {
            int base = A_CYC_FAULT_CODE + i * FAULT_SLOT_WORDS;
            int code = readReg(words, base);
            if (code <= 0 || code == 0xFFFF) {
                continue;
            }
            int severity = readReg(words, base + 1);
            LocalDate firstDate = decodeFaultDate(readReg(words, base + 2));
            LocalDate lastDate = decodeFaultDate(readReg(words, base + 3));
            int count = readReg(words, base + 4);
            int status = readReg(words, base + 5);
            faults.add(new ValloxFault(i, code, severity, firstDate, lastDate, count, status));
        }

        return new ValloxData(
                readReg(words, A_CYC_STATE),
                extraTimer,
                readReg(words, A_CYC_BOOST_TIMER),
                readReg(words, A_CYC_FIREPLACE_TIMER),
                readReg(words, A_CYC_CELL_STATE),
                readReg(words, A_CYC_FAN_SPEED),
                centiKelvinToCelsius(readReg(words, A_CYC_TEMP_EXTRACT_AIR)),
                centiKelvinToCelsius(readReg(words, A_CYC_TEMP_EXHAUST_AIR)),
                centiKelvinToCelsius(readReg(words, A_CYC_TEMP_OUTDOOR_AIR)),
                centiKelvinToCelsius(readReg(words, A_CYC_TEMP_SUPPLY_CELL_AIR)),
                centiKelvinToCelsius(readReg(words, A_CYC_TEMP_SUPPLY_AIR)),
                readReg(words, A_CYC_RH_VALUE),
                readReg(words, A_CYC_HOME_SPEED_SETTING),
                readReg(words, A_CYC_AWAY_SPEED_SETTING),
                readReg(words, A_CYC_BOOST_SPEED_SETTING),
                centiKelvinToCelsius(readReg(words, A_CYC_HOME_AIR_TEMP_TARGET)),
                centiKelvinToCelsius(readReg(words, A_CYC_AWAY_AIR_TEMP_TARGET)),
                centiKelvinToCelsius(readReg(words, A_CYC_BOOST_AIR_TEMP_TARGET)),
                centiKelvinToCelsius(readReg(words, A_CYC_EXTRA_AIR_TEMP_TARGET)),
                readReg(words, A_CYC_EXTRA_EXTR_FAN),
                readReg(words, A_CYC_EXTRA_SUPP_FAN),
                readReg(words, A_CYC_EXTRA_TIMER_ENABLED) != 0,
                readReg(words, A_CYC_FIREPLACE_EXTR_FAN),
                readReg(words, A_CYC_FIREPLACE_SUPP_FAN),
                readReg(words, A_CYC_FIREPLACE_TIME),
                readReg(words, A_CYC_IO_HEATER),
                readReg(words, A_CYC_SUPPLY_HEATING_ADJUST_MODE),
                readReg(words, A_CYC_REMAINING_TIME_FOR_FILTER),
                readReg(words, A_CYC_FILTER_CHANGE_INTERVAL),
                readReg(words, A_CYC_FILTER_REMINDER_DISABLED),
                filterChangedDate,
                deviceDate,
                readReg(words, A_CYC_LIMP_MODE) != 0,
                totalFaultCount,
                faults,
                Instant.now()
        );
    }

    public static void verifyWriteReply(byte[] reply) throws IOException {
        if (reply == null || reply.length == 0) {
            throw new IOException("Empty reply from Vallox on WRITE_DATA");
        }
        if (reply.length % 2 != 0) {
            throw new IOException("Odd byte length in Vallox reply: " + reply.length);
        }
        int wordCount = reply.length / 2;
        if (wordCount < 3) {
            throw new IOException("Truncated Vallox write reply: " + reply.length + " bytes");
        }
        int[] be = unpackWords(reply, ByteOrder.BIG_ENDIAN);
        int[] le = unpackWords(reply, ByteOrder.LITTLE_ENDIAN);

        int[] chosen;
        if (be[0] == wordCount - 1 && checksumValid(be)) {
            chosen = be;
        } else if (le[0] == wordCount - 1 && checksumValid(le)) {
            chosen = le;
        } else {
            throw new IOException("Invalid Vallox write reply checksum or length");
        }

        int code = chosen[1];
        if (code >= 251 && code <= 255) {
            throw new IOException("Vallox rejected write with error code " + code);
        }
        if (code != REPLY_ACK && code != REPLY_DATA_SEND) {
            throw new IOException("Unexpected Vallox write reply code: " + code);
        }
    }

    public static int calculateOffset(int registerAddress) {
        for (int[] block : TABLE_BLOCKS) {
            int start = block[0];
            int end = block[1];
            int base = block[2];
            if (registerAddress > start && registerAddress <= end) {
                return (registerAddress - start) + base;
            }
        }
        throw new IllegalArgumentException("Unsupported Vallox register address: " + registerAddress);
    }

    public static double centiKelvinToCelsius(int raw) {
        double c = (raw / 100.0) - 273.15;
        return Math.round(c * 10.0) / 10.0;
    }

    public static int celsiusToCentiKelvin(double celsius) {
        if (!Double.isFinite(celsius)) {
            throw new IllegalArgumentException("Invalid temperature: " + celsius);
        }
        long ck = Math.round((celsius + 273.15) * 100.0);
        if (ck < 0 || ck > 0xFFFF) {
            throw new IllegalArgumentException("Temperature out of centi-Kelvin uint16 range: " + celsius);
        }
        return (int) ck;
    }

    public static double validateAndRoundTargetTempC(double rawTempC) {
        if (!Double.isFinite(rawTempC) || rawTempC < MIN_TARGET_TEMP_C || rawTempC > MAX_TARGET_TEMP_C) {
            throw new IllegalArgumentException(String.format(java.util.Locale.ROOT,
                    "Vallox target temperature must be between %.1f and %.1f °C",
                    MIN_TARGET_TEMP_C, MAX_TARGET_TEMP_C));
        }
        return Math.round(rawTempC * 2.0) / 2.0;
    }

    public static String cellStateName(int cellState) {
        return switch (cellState) {
            case CELL_HEAT_RECOVERY -> "Heat recovery";
            case CELL_COOL_RECOVERY -> "Cool recovery";
            case CELL_BYPASS -> "Bypass";
            case CELL_DEFROSTING -> "Defrosting";
            default -> "State " + cellState;
        };
    }

    public static String supplyHeatingAdjustModeLabel(int mode) {
        return switch (mode) {
            case SUPPLY_HEATING_ADJUST_SUPPLY -> "Supply air";
            case SUPPLY_HEATING_ADJUST_EXTRACT -> "Extract air";
            case SUPPLY_HEATING_ADJUST_COOLING -> "Cooling";
            default -> "Mode " + mode;
        };
    }

    public static String faultCodeLabel(int code) {
        return switch (code) {
            case 1 -> "Extract air fan";
            case 2 -> "Supply air fan";
            case 3 -> "HR cell frozen";
            case 4 -> "Temp. sensor 1";
            case 5 -> "Temp. sensor 2";
            case 6 -> "Temp. sensor 3";
            case 7 -> "Temp. sensor 4";
            case 8 -> "Temp. sensor 5";
            case 9 -> "Filters dirty";
            case 10 -> "External sensor";
            case 11 -> "Post-heater";
            case 12 -> "Water radiator freeze protection";
            case 13 -> "Duct temperature sensor module 1";
            case 14 -> "STB 2 module 1";
            case 15 -> "Duct temperature sensor module 2";
            case 16 -> "STB 2 module 2";
            case 17 -> "STB 1 module 1";
            case 18 -> "STB 1 module 2";
            case 19 -> "Water temperature sensor module 1";
            case 20 -> "Water temperature sensor module 2";
            case 21 -> "Water temperature module 1";
            case 22 -> "Water temperature module 2";
            case 23 -> "Low supply air temperature";
            default -> "Fault code " + code;
        };
    }

    public static String faultSeverityLabel(int severity) {
        return switch (severity) {
            case FAULT_SEVERITY_SEVERE -> "Severe";
            case 2, 3 -> "Mild";
            default -> "Severity " + severity;
        };
    }

    public static String faultStatusLabel(int status) {
        return switch (status) {
            case FAULT_STATUS_INACTIVE -> "Not active";
            case FAULT_STATUS_ACTIVE -> "Active";
            case FAULT_STATUS_SOLVED -> "Solved";
            default -> "Status " + status;
        };
    }

    public static @Nullable LocalDate decodeFaultDate(int raw) {
        if (raw <= 0 || raw == 0xFFFF) {
            return null;
        }
        int day = raw & 0x1F;
        int month = (raw >> 5) & 0x0F;
        int year = 2000 + ((raw >> 9) & 0x7F);
        if (month < 1 || month > 12 || day < 1 || day > 31) {
            return null;
        }
        try {
            return LocalDate.of(year, month, day);
        } catch (DateTimeException ignored) {
            return null;
        }
    }

    public static int encodeFaultDate(@Nullable LocalDate date) {
        if (date == null) {
            return 0;
        }
        int yearOffset = Math.max(0, Math.min(127, date.getYear() - 2000));
        return (yearOffset << 9) | (date.getMonthValue() << 5) | date.getDayOfMonth();
    }

    public static @Nullable LocalDate decodeYmdDate(int yearRaw, int month, int day) {
        if (month < 1 || month > 12 || day < 1 || day > 31) {
            return null;
        }
        int year = yearRaw < 100 ? (2000 + yearRaw) : yearRaw;
        try {
            return LocalDate.of(year, month, day);
        } catch (DateTimeException ignored) {
            return null;
        }
    }

    private static int readReg(int[] words, int addr) {
        return words[calculateOffset(addr)];
    }

    private static byte[] packLittleEndianWords(int[] words) {
        ByteBuffer buf = ByteBuffer.allocate(words.length * 2).order(ByteOrder.LITTLE_ENDIAN);
        for (int w : words) {
            buf.putShort((short) (w & 0xFFFF));
        }
        return buf.array();
    }

    private static int[] unpackWords(byte[] bytes, ByteOrder order) {
        int count = bytes.length / 2;
        int[] out = new int[count];
        ByteBuffer buf = ByteBuffer.wrap(bytes).order(order);
        for (int i = 0; i < count; i++) {
            out[i] = buf.getShort() & 0xFFFF;
        }
        return out;
    }

    private static boolean checksumValid(int[] words) {
        int sum = 0;
        for (int i = 0; i < words.length - 1; i++) {
            sum = (sum + words[i]) & 0xFFFF;
        }
        return sum == words[words.length - 1];
    }
}
