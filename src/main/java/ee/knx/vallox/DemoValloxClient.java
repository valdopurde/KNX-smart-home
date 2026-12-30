package ee.knx.vallox;

import ee.knx.model.ConnectionState;
import org.jspecify.annotations.Nullable;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

/**
 * In-memory simulated Vallox 096 MV L client for --demo mode and deterministic unit testing.
 */
public final class DemoValloxClient implements ValloxClient {

    private final String host;
    private final int port;

    private volatile ConnectionState connectionState = ConnectionState.CONNECTED;
    private volatile int state = ValloxProtocol.STATE_HOME;
    private volatile int extraTimerMinutes = 0;
    private volatile int boostTimerMinutes = 0;
    private volatile int fireplaceTimerMinutes = 0;
    private volatile int cellState = ValloxProtocol.CELL_HEAT_RECOVERY;
    private volatile int homeSpeedPct = 49;
    private volatile int awaySpeedPct = 15;
    private volatile int boostSpeedPct = 74;
    private volatile double homeTargetTempC = 18.0;
    private volatile double awayTargetTempC = 18.0;
    private volatile double boostTargetTempC = 15.0;
    private volatile double extraTargetTempC = 5.0;
    private volatile int extraExtractFanPct = 48;
    private volatile int extraSupplyFanPct = 48;
    private volatile boolean extraTimerEnabled = true;
    private volatile int fireplaceExtractFanPct = 40;
    private volatile int fireplaceSupplyFanPct = 70;
    private volatile int fireplaceTimeMinutes = 15;
    private volatile double outdoorAirTempC = 11.5;
    private @Nullable Double supplyCellAirTempOverrideC = null;
    private @Nullable Double supplyAirTempOverrideC = null;
    private volatile int ioHeater = 0;
    private volatile int supplyHeatingAdjustMode = ValloxProtocol.SUPPLY_HEATING_ADJUST_SUPPLY;
    private volatile int filterChangeIntervalDays = 180;
    private volatile int filterReminderDisabled = ValloxProtocol.FILTER_REMINDER_ENABLED;
    private @Nullable LocalDate filterChangedDate = LocalDate.now().minusDays(195);
    private volatile int remainingFilterDays = 0;
    private @Nullable LocalDate deviceDate = LocalDate.now();
    private volatile boolean limpMode = false;
    private volatile List<ValloxProtocol.ValloxFault> faults = List.of();
    private boolean fireplaceDemoHeaterActive = false;
    private boolean fireplaceDemoAdjustActive = false;
    private volatile Consumer<Boolean> onFireplaceActiveChanged = active -> {};

    public DemoValloxClient(String host, int port) {
        this.host = host;
        this.port = port;
    }

    @Override
    public synchronized ValloxProtocol.ValloxData readTables() {
        int effectiveFan;
        if (extraTimerMinutes > 0) {
            effectiveFan = (int) Math.round((extraExtractFanPct + extraSupplyFanPct) / 2.0);
        } else if (boostTimerMinutes > 0) {
            effectiveFan = boostSpeedPct;
        } else if (fireplaceTimerMinutes > 0) {
            effectiveFan = (int) Math.round((fireplaceExtractFanPct + fireplaceSupplyFanPct) / 2.0);
        } else {
            effectiveFan = state == ValloxProtocol.STATE_AWAY ? awaySpeedPct : homeSpeedPct;
        }
        int effectiveHeater = extraTimerMinutes > 0 ? 0 : ioHeater;
        double supplyCellTemp = supplyCellAirTempOverrideC != null
                ? supplyCellAirTempOverrideC
                : (effectiveHeater > 0 ? 12.0 : 21.4);
        double supplyTemp = supplyAirTempOverrideC != null
                ? supplyAirTempOverrideC
                : (extraTimerMinutes > 0 ? 16.2 : (effectiveHeater > 0 ? 18.0 : 21.3));
        return new ValloxProtocol.ValloxData(
                state,
                extraTimerMinutes,
                boostTimerMinutes,
                fireplaceTimerMinutes,
                cellState,
                effectiveFan,
                22.2,
                12.6,
                outdoorAirTempC,
                supplyCellTemp,
                supplyTemp,
                52,
                homeSpeedPct,
                awaySpeedPct,
                boostSpeedPct,
                homeTargetTempC,
                awayTargetTempC,
                boostTargetTempC,
                extraTargetTempC,
                extraExtractFanPct,
                extraSupplyFanPct,
                extraTimerEnabled,
                fireplaceExtractFanPct,
                fireplaceSupplyFanPct,
                fireplaceTimeMinutes,
                effectiveHeater,
                supplyHeatingAdjustMode,
                remainingFilterDays,
                filterChangeIntervalDays,
                filterReminderDisabled,
                filterChangedDate,
                deviceDate,
                limpMode,
                faults.size(),
                faults,
                Instant.now()
        );
    }

    private enum FireplaceTransition {
        NONE,
        STARTED,
        STOPPED
    }

    @Override
    public void writeRegisters(Map<Integer, Integer> registerValues) {
        FireplaceTransition fireplaceTransition = FireplaceTransition.NONE;
        synchronized (this) {
            boolean wasFireplaceActive = this.fireplaceTimerMinutes > 0;
            boolean explicitAdjustWrite = false;
            for (Map.Entry<Integer, Integer> entry : registerValues.entrySet()) {
                int addr = entry.getKey();
                int val = entry.getValue();
                if (addr == ValloxProtocol.A_CYC_EXTRA_TIMER) {
                    this.extraTimerMinutes = Math.max(0, val);
                    this.cellState = this.extraTimerMinutes > 0
                            ? ValloxProtocol.CELL_BYPASS
                            : ValloxProtocol.CELL_HEAT_RECOVERY;
                } else if (addr == ValloxProtocol.A_CYC_BOOST_TIMER) {
                    this.boostTimerMinutes = Math.max(0, val);
                } else if (addr == ValloxProtocol.A_CYC_FIREPLACE_TIMER) {
                    this.fireplaceTimerMinutes = Math.max(0, val);
                } else if (addr == ValloxProtocol.A_CYC_STATE) {
                    this.state = (val == ValloxProtocol.STATE_AWAY)
                            ? ValloxProtocol.STATE_AWAY
                            : ValloxProtocol.STATE_HOME;
                } else if (addr == ValloxProtocol.A_CYC_HOME_SPEED_SETTING) {
                    this.homeSpeedPct = val;
                } else if (addr == ValloxProtocol.A_CYC_AWAY_SPEED_SETTING) {
                    this.awaySpeedPct = val;
                } else if (addr == ValloxProtocol.A_CYC_BOOST_SPEED_SETTING) {
                    this.boostSpeedPct = val;
                } else if (addr == ValloxProtocol.A_CYC_HOME_AIR_TEMP_TARGET) {
                    this.homeTargetTempC = ValloxProtocol.centiKelvinToCelsius(val);
                } else if (addr == ValloxProtocol.A_CYC_AWAY_AIR_TEMP_TARGET) {
                    this.awayTargetTempC = ValloxProtocol.centiKelvinToCelsius(val);
                } else if (addr == ValloxProtocol.A_CYC_BOOST_AIR_TEMP_TARGET) {
                    this.boostTargetTempC = ValloxProtocol.centiKelvinToCelsius(val);
                } else if (addr == ValloxProtocol.A_CYC_EXTRA_AIR_TEMP_TARGET) {
                    this.extraTargetTempC = ValloxProtocol.centiKelvinToCelsius(val);
                } else if (addr == ValloxProtocol.A_CYC_EXTRA_EXTR_FAN) {
                    this.extraExtractFanPct = val;
                } else if (addr == ValloxProtocol.A_CYC_EXTRA_SUPP_FAN) {
                    this.extraSupplyFanPct = val;
                } else if (addr == ValloxProtocol.A_CYC_EXTRA_TIMER_ENABLED) {
                    this.extraTimerEnabled = val != 0;
                } else if (addr == ValloxProtocol.A_CYC_FIREPLACE_EXTR_FAN) {
                    this.fireplaceExtractFanPct = val;
                } else if (addr == ValloxProtocol.A_CYC_FIREPLACE_SUPP_FAN) {
                    this.fireplaceSupplyFanPct = val;
                } else if (addr == ValloxProtocol.A_CYC_FIREPLACE_TIME) {
                    this.fireplaceTimeMinutes = Math.max(1, val);
                } else if (addr == ValloxProtocol.A_CYC_SUPPLY_HEATING_ADJUST_MODE) {
                    this.supplyHeatingAdjustMode = val;
                    this.fireplaceDemoAdjustActive = false;
                    explicitAdjustWrite = true;
                }
            }
            boolean isFireplaceActive = this.fireplaceTimerMinutes > 0;
            if (!wasFireplaceActive && isFireplaceActive && !explicitAdjustWrite
                    && this.supplyHeatingAdjustMode == ValloxProtocol.SUPPLY_HEATING_ADJUST_SUPPLY) {
                this.supplyHeatingAdjustMode = ValloxProtocol.SUPPLY_HEATING_ADJUST_EXTRACT;
                this.fireplaceDemoAdjustActive = true;
            }
            if (!isFireplaceActive && this.fireplaceDemoHeaterActive) {
                this.ioHeater = 0;
                this.fireplaceDemoHeaterActive = false;
            }
            if (!isFireplaceActive && this.fireplaceDemoAdjustActive && !explicitAdjustWrite) {
                this.supplyHeatingAdjustMode = ValloxProtocol.SUPPLY_HEATING_ADJUST_SUPPLY;
                this.fireplaceDemoAdjustActive = false;
            }
            if (wasFireplaceActive != isFireplaceActive) {
                fireplaceTransition = isFireplaceActive
                        ? FireplaceTransition.STARTED
                        : FireplaceTransition.STOPPED;
            }
        }
        notifyFireplaceTransition(fireplaceTransition);
    }

    public boolean tickMinute() {
        boolean changed = false;
        FireplaceTransition fireplaceTransition = FireplaceTransition.NONE;
        synchronized (this) {
            boolean wasFireplaceActive = this.fireplaceTimerMinutes > 0;
            if (extraTimerMinutes > 0 && extraTimerMinutes != ValloxProtocol.TIMER_INDEFINITE) {
                extraTimerMinutes--;
                if (extraTimerMinutes == 0) {
                    cellState = ValloxProtocol.CELL_HEAT_RECOVERY;
                }
                changed = true;
            }
            if (boostTimerMinutes > 0 && boostTimerMinutes != ValloxProtocol.TIMER_INDEFINITE) {
                boostTimerMinutes--;
                changed = true;
            }
            if (fireplaceTimerMinutes > 0 && fireplaceTimerMinutes != ValloxProtocol.TIMER_INDEFINITE) {
                fireplaceTimerMinutes--;
                changed = true;
            }
            boolean isFireplaceActive = this.fireplaceTimerMinutes > 0;
            if (!isFireplaceActive && this.fireplaceDemoHeaterActive) {
                this.ioHeater = 0;
                this.fireplaceDemoHeaterActive = false;
            }
            if (!isFireplaceActive && this.fireplaceDemoAdjustActive) {
                this.supplyHeatingAdjustMode = ValloxProtocol.SUPPLY_HEATING_ADJUST_SUPPLY;
                this.fireplaceDemoAdjustActive = false;
            }
            if (wasFireplaceActive != isFireplaceActive) {
                fireplaceTransition = isFireplaceActive
                        ? FireplaceTransition.STARTED
                        : FireplaceTransition.STOPPED;
            }
        }
        notifyFireplaceTransition(fireplaceTransition);
        return changed;
    }

    public void setOnFireplaceActiveChanged(Consumer<Boolean> listener) {
        this.onFireplaceActiveChanged = listener;
    }

    public synchronized boolean activateFireplaceDemoHeater() {
        if (fireplaceTimerMinutes <= 0 || extraTimerMinutes > 0) {
            return false;
        }
        boolean changed = this.ioHeater == 0;
        this.ioHeater = 1;
        this.fireplaceDemoHeaterActive = true;
        return changed;
    }

    private void notifyFireplaceTransition(FireplaceTransition transition) {
        switch (transition) {
            case STARTED -> this.onFireplaceActiveChanged.accept(true);
            case STOPPED -> this.onFireplaceActiveChanged.accept(false);
            case NONE -> {}
        }
    }

    public synchronized void setBaseProfileHome(boolean home) {
        this.state = home ? ValloxProtocol.STATE_HOME : ValloxProtocol.STATE_AWAY;
    }

    public synchronized void setCellState(int cellState) {
        this.cellState = cellState;
    }

    public synchronized void setOutdoorAirTempC(double outdoorAirTempC) {
        this.outdoorAirTempC = outdoorAirTempC;
    }

    public synchronized void setSupplyCellAirTempC(@Nullable Double supplyCellAirTempC) {
        this.supplyCellAirTempOverrideC = supplyCellAirTempC;
    }

    public synchronized void setSupplyAirTempC(@Nullable Double supplyAirTempC) {
        this.supplyAirTempOverrideC = supplyAirTempC;
    }

    public synchronized void setIoHeater(int ioHeater) {
        this.ioHeater = Math.max(0, ioHeater);
        this.fireplaceDemoHeaterActive = false;
    }

    public synchronized void setSupplyHeatingAdjustMode(int mode) {
        this.supplyHeatingAdjustMode = Math.max(0, mode);
        this.fireplaceDemoAdjustActive = false;
    }

    public synchronized void setFilterState(
            @Nullable LocalDate changedDate,
            int intervalDays,
            int remainingDays,
            int reminderDisabled
    ) {
        this.filterChangedDate = changedDate;
        this.filterChangeIntervalDays = Math.max(0, intervalDays);
        this.remainingFilterDays = Math.max(0, remainingDays);
        this.filterReminderDisabled = Math.max(0, reminderDisabled);
    }

    public synchronized void setDeviceDate(@Nullable LocalDate deviceDate) {
        this.deviceDate = deviceDate;
    }

    public synchronized void setLimpMode(boolean limpMode) {
        this.limpMode = limpMode;
    }

    public synchronized void setFaults(@Nullable List<ValloxProtocol.ValloxFault> faults) {
        this.faults = faults != null ? List.copyOf(faults) : List.of();
    }

    public synchronized void setConnected(boolean connected, @Nullable String error) {
        this.connectionState = new ConnectionState(connected, error);
    }

    @Override
    public String host() {
        return host;
    }

    @Override
    public int port() {
        return port;
    }

    @Override
    public ConnectionState connectionState() {
        return connectionState;
    }

    @Override
    public boolean isConnected() {
        return connectionState.connected();
    }

    @Override
    public @Nullable String lastError() {
        return connectionState.lastError();
    }
}
