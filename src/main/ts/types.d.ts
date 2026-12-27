type DayKey = "mon" | "tue" | "wed" | "thu" | "fri" | "sat" | "sun";

type StoreKey =
  | "rooms"
  | "apartment"
  | "server"
  | "timers"
  | "connections"
  | "connKnx"
  | "connVallox"
  | "connCo2"
  | "roomTempLog"
  | "tz"
  | "mode";

interface StateChangedFlags {
  all?: boolean;
  rooms?: boolean;
  apartment?: boolean;
  server?: boolean;
  timers?: boolean;
  connections?: boolean;
  connKnx?: boolean;
  connVallox?: boolean;
  connCo2?: boolean;
  roomTempLog?: boolean;
  tz?: boolean;
  mode?: boolean;
  [key: string]: boolean | undefined;
}

interface Store {
  getState(): AppState | null;
  getVersion(): number;
  subscribe(
    keys: readonly StoreKey[] | "*",
    fn: (state: AppState, changed: StateChangedFlags) => void
  ): () => void;
  setState(nextState: AppState | null): void;
  patchState(patch: StatePatch | null | undefined): boolean;
  update(
    updater: (prev: AppState) => AppState | null | undefined,
    keys?: readonly StoreKey[]
  ): boolean;
}

interface RoomColorInfo {
  slot: number | null;
  color: string;
  colorClass: string;
}

interface RoomState {
  id: string;
  name: string;
  airTemp?: number | null;
  floorTemp?: number | null;
  hasFloorSensor?: boolean;
  setpoint?: number | null;
  heating?: boolean | null;
  home?: boolean | null;
  roomId?: string;
}

interface BoostState {
  active?: boolean;
  state?: string;
  remainingMinutes?: number;
  canExtend?: boolean;
  extendMinutes?: number;
  buttonLabel?: string;
  disabledReason?: string;
  [key: string]: unknown;
}

interface CoolingState {
  active?: boolean;
  state?: string;
  remainingMinutes?: number;
  maxMinutes?: number;
  canExtend?: boolean;
  extendMinutes?: number;
  buttonLabel?: string;
  disabledReasons?: string[];
  [key: string]: unknown;
}

interface FireplaceState {
  active?: boolean;
  state?: string;
  remainingMinutes?: number;
  buttonLabel?: string;
  disabledReason?: string;
  [key: string]: unknown;
}

interface Co2AutoState {
  enabled?: boolean;
  paused?: boolean;
  pauseReason?: string | null;
  pillLabel?: string | null;
  boostActive?: boolean;
  manualPauseRemainingMinutes?: number;
  [key: string]: unknown;
}

interface FireplaceAutoState {
  enabled?: boolean;
  [key: string]: unknown;
}

interface VacationModeState {
  enabled?: boolean;
  startAt?: string | null;
  endAt?: string | null;
  startTriggered?: boolean;
  phase?: string;
  [key: string]: unknown;
}

interface HeatingFinetuneState {
  enabled?: boolean;
  controlMode?: boolean;
  waitingForCycle?: boolean;
  predictedEndTime?: string | null;
  predictedEndMin?: number | null;
  currentScheduledEndTime?: string | null;
  currentScheduledEndMin?: number | null;
  deltaMinutes?: number | null;
  controlCutoffMin?: number | null;
  controlCutoffTime?: string | null;
  controlCutoffTriggered?: boolean;
  controlCutoffExecutedTime?: string | null;
  excludeCurrentDay?: boolean;
  targetTempC?: number | null;
  startTempElutubaC?: number | null;
  calibratedOutTempC?: number | null;
  forecastSolarSouthKwh?: number | null;
  trainedDays?: number;
  excludedDays?: number;
  maeC?: number | null;
  lastError?: string | null;
  predictionDate?: string | null;
  [key: string]: unknown;
}

interface ApartmentState {
  title?: string;
  home?: boolean | null;
  valloxConnected?: boolean;
  ventilationHome?: boolean | null;
  ventilationHeating?: boolean | null;
  boost?: BoostState;
  cooling?: CoolingState;
  fireplace?: FireplaceState;
  co2Auto?: Co2AutoState;
  fireplaceAuto?: FireplaceAutoState;
  vacationMode?: VacationModeState;
  heatingFinetune?: HeatingFinetuneState;
  [key: string]: unknown;
}

interface BaosRestState {
  connected?: boolean;
  host?: string;
  buildVersion?: string;
  systemTime?: string;
  timeMode?: string;
  timezone?: string;
  error?: string | null;
  [key: string]: unknown;
}

interface KnxTunnelState {
  connected?: boolean;
  host?: string;
  port?: number;
  channelId?: number | null;
  error?: string | null;
  heatingMinutesByMonth?: Record<string, number>;
  heatingMinutesMonth?: string | null;
  heatingMinutesCurrentMonth?: number | null;
  [key: string]: unknown;
}

interface ValloxFault {
  slot?: number;
  code?: number;
  active?: boolean;
  solved?: boolean;
  severe?: boolean;
  status?: number;
  severity?: number;
  statusLabel?: string;
  severityLabel?: string;
  message?: string;
  count?: number | null;
  firstDate?: string | null;
  lastDate?: string | null;
}

interface ValloxState {
  connected?: boolean;
  host?: string;
  port?: number;
  error?: string | null;
  state?: number | null;
  profile?: string | null;
  cellState?: number | null;
  cellStateLabel?: string | null;
  heaterOn?: boolean | null;
  estimatedHeaterWatts?: number | null;
  fanSpeedPct?: number | null;
  outdoorAirTempC?: number | null;
  supplyAirTempC?: number | null;
  supplyCellAirTempC?: number | null;
  extractAirTempC?: number | null;
  exhaustAirTempC?: number | null;
  rhPct?: number | null;
  homeSpeedPct?: number | null;
  homeTargetTempC?: number | null;
  awaySpeedPct?: number | null;
  awayTargetTempC?: number | null;
  boostSpeedPct?: number | null;
  boostTargetTempC?: number | null;
  boostActive?: boolean;
  boostTimerMinutes?: number | null;
  extraExtractFanPct?: number | null;
  extraSupplyFanPct?: number | null;
  extraTargetTempC?: number | null;
  extraTimerMinutes?: number | null;
  fireplaceExtractFanPct?: number | null;
  fireplaceSupplyFanPct?: number | null;
  fireplaceActive?: boolean;
  fireplaceTimerMinutes?: number | null;
  smartPlugUrl?: string | null;
  smartPlugWatts?: number | null;
  smartPlugError?: string | null;
  filterChangedDate?: string | null;
  filterNextChangeDate?: string | null;
  filterChangeIntervalDays?: number | null;
  remainingFilterDays?: number | null;
  filterReminderEnabled?: boolean;
  filterChangeDue?: boolean;
  supplyHeatingAdjustMode?: number | null;
  supplyHeatingAdjustModeLabel?: string | null;
  limpMode?: boolean;
  hasActiveFault?: boolean;
  faults?: ValloxFault[];
  heatingWattMinutesByMonth?: Record<string, number>;
  heatingWattMinutesMonth?: string | null;
  heatingWattMinutesCurrentMonth?: number | null;
  [key: string]: unknown;
}

interface ShellyState {
  connected?: boolean;
  polling?: boolean;
  url?: string | null;
  watts?: number | null;
  thresholdWatts?: number | null;
  lastPollAt?: string | null;
  error?: string | null;
  [key: string]: unknown;
}

interface Co2SensorState {
  connected?: boolean;
  co2Ppm?: number | null;
  tempC?: number | null;
  rhPct?: number | null;
  lastReadAt?: string | null;
  error?: string | null;
  [key: string]: unknown;
}

interface ConnectionsState {
  baosRest?: BaosRestState;
  knxTunnel?: KnxTunnelState;
  vallox?: ValloxState;
  shelly?: ShellyState;
  co2?: Co2SensorState;
}

interface ServerState {
  timeZone?: string;
  uiHash?: string;
  bootId?: string;
  endpoint?: string;
  clients?: number;
  cpuTempC?: number | null;
  uptimeSeconds?: number | null;
  freeMemoryMb?: number | null;
  totalMemoryMb?: number | null;
  [key: string]: unknown;
}

type TimerKind = "baos" | "local" | "cooling" | "valloxTemp";

interface TimerDatapoint {
  kind?: string;
  dpId: number | string;
  ga?: string;
  label: string;
  dpt: string;
  trueLabel?: string;
  falseLabel?: string;
  minMinutes?: number;
  maxMinutes?: number;
  minTemp?: number;
  maxTemp?: number;
}

interface WeeklyTimer {
  id: number | string;
  kind?: TimerKind;
  description?: string;
  enabled?: boolean;
  hour?: number;
  minute?: number;
  second?: number;
  dpt?: string;
  daysOfWeek?: string[];
  datapointId?: number | null;
  targetDpId?: number | null;
  targetGa?: string | null;
  targetName?: string | null;
  targetLabel?: string | null;
  roomId?: string | null;
  roomName?: string | null;
  timeFormatted?: string | null;
  formattedValue?: string | null;
  lastTriggerMessage?: string | null;
  targetValue?: unknown;
  value?: unknown;
  durationMinutes?: number | null;
  profile?: string | null;
  targetTempC?: number | null;
  [key: string]: unknown;
}

interface TimerTarget {
  id?: string;
  roomId: string;
  roomName?: string;
  datapointId?: number;
  name: string;
  englishName?: string;
  label?: string;
  kind?: TimerKind;
  datapoints?: TimerDatapoint[];
  [key: string]: unknown;
}

interface RoomTempLogEntry {
  ts: number;
  temps?: Record<string, number>;
  cellState?: number | null;
  heaterOn?: boolean | null;
  fanSpeedPct?: number | null;
  outdoorAirTempC?: number | null;
  supplyAirTempC?: number | null;
  co2Ppm?: number | null;
  [key: string]: unknown;
}

interface RoomTempLogCursor {
  bootId: string;
  tempRev: number;
}

interface RoomTempLogDelta {
  bootId?: string;
  tempRev?: number;
  rev?: number;
  full?: boolean;
  unchanged?: boolean;
  entries?: RoomTempLogEntry[];
  entry?: RoomTempLogEntry;
  minTs?: number;
  [key: string]: unknown;
}

interface AppState {
  timestamp?: string;
  mode?: string;
  rooms?: RoomState[];
  apartment?: ApartmentState;
  connections?: ConnectionsState;
  server?: ServerState;
  timers?: WeeklyTimer[];
  coolingTimers?: WeeklyTimer[];
  valloxTempTimers?: WeeklyTimer[];
  timerTargets?: TimerTarget[];
  roomTempLog?: RoomTempLogEntry[];
  roomTempLogDelta?: RoomTempLogDelta;
  roomTempLogBootId?: string;
  roomTempLogRev?: number;
  [key: string]: unknown;
}

interface StatePatch {
  timestamp?: string;
  mode?: string;
  rooms?: RoomState[];
  apartment?: ApartmentState;
  server?: ServerState;
  timers?: WeeklyTimer[];
  coolingTimers?: WeeklyTimer[];
  valloxTempTimers?: WeeklyTimer[];
  timerTargets?: TimerTarget[];
  connections?: Partial<ConnectionsState>;
}
