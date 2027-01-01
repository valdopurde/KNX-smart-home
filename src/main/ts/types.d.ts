type DayKey = "mon" | "tue" | "wed" | "thu" | "fri" | "sat" | "sun";

type AppMode = "live" | "demo";

type RoomTempLogRoomKey = "vannituba" | "elutuba" | "magamistuba";

type KnownRoomId = RoomTempLogRoomKey | "apartment";

type ValloxActionStatus = "DISABLED" | "ENABLED" | "RUNNING";

type Co2PauseReason = "offline" | "fireplace" | "cooling" | "manual";

type VacationPhase = "off" | "scheduled" | "active";

type TimerKind = "baos" | "valloxTemp";

type ValloxModeId = "home" | "away" | "boost" | "cooling" | "fireplace";

type ValloxModeFieldKey = "fanSpeedPct" | "extractFanPct" | "supplyFanPct" | "targetTempC";

type ValloxNumericSettingKey =
  | "homeSpeedPct"
  | "homeTargetTempC"
  | "awaySpeedPct"
  | "awayTargetTempC"
  | "boostSpeedPct"
  | "boostTargetTempC"
  | "extraExtractFanPct"
  | "extraSupplyFanPct"
  | "extraTargetTempC"
  | "fireplaceExtractFanPct"
  | "fireplaceSupplyFanPct";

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

type StateChangedFlags = {
  all?: boolean;
} & Partial<Record<StoreKey, boolean>>;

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
  flush(): void;
}

interface RoomColorInfo {
  slot: number | null;
  color: string;
  colorClass: string;
}

interface RoomGroupAddresses {
  airTemp: string;
  setpoint: string;
  home: string;
  heating: string;
  floorTemp?: string;
  setpointMirror?: string;
  status?: string;
}

interface RoomState {
  id: string;
  name: string;
  englishName?: string;
  controllerPa?: string;
  hasFloorSensor?: boolean;
  airTemp?: number | null;
  setpoint?: number | null;
  home?: boolean | null;
  heating?: boolean | null;
  floorTemp?: number | null;
  floorUpdatedAt?: string | null;
  setpointMirror?: number | null;
  controllerStatus?: boolean | null;
  gas?: RoomGroupAddresses;
  updatedAt?: string | null;
}

interface GroupAddressSnapshot {
  ga: string;
  key: string;
  room: string;
  roomName: string;
  dpt: string;
  unit: string;
  baosDps: number[];
  writable: boolean;
  busReadSafe: boolean;
  label: string;
  notes: string;
  value: unknown;
  formattedValue: string;
  lastSource: string | null;
  channel: string | null;
  updatedAt: string | null;
}

interface BoostState {
  state?: ValloxActionStatus;
  remainingMinutes?: number;
  indefinite?: boolean;
  buttonLabel?: string;
  disabledReason?: string | null;
  canExtend?: boolean;
  extendMinutes?: number;
}

interface CoolingState {
  state?: ValloxActionStatus;
  remainingMinutes?: number;
  indefinite?: boolean;
  buttonLabel?: string;
  disabledReasons?: string[];
  canExtend?: boolean;
  extendMinutes?: number;
}

interface FireplaceState {
  state?: ValloxActionStatus;
  remainingMinutes?: number;
  indefinite?: boolean;
  configuredMinutes?: number;
  buttonLabel?: string;
  disabledReason?: string | null;
  lastPlugWatts?: number | null;
  lastPlugPollAt?: string | null;
  lastPlugError?: string | null;
  fireplaceActive?: boolean;
}

interface Co2AutoState {
  enabled?: boolean;
  paused?: boolean;
  pauseReason?: Co2PauseReason | null;
  manualPauseRemainingMinutes?: number;
  manualPauseUntil?: string | null;
  pillLabel?: string | null;
}

interface FireplaceAutoState {
  enabled?: boolean;
}

interface VacationModeState {
  enabled?: boolean;
  startAt?: string | null;
  endAt?: string | null;
  startTriggered?: boolean;
  phase?: VacationPhase;
}

interface HeatingFinetuneState {
  enabled?: boolean;
  controlMode?: boolean;
  targetTempC?: number | null;
  waitingForCycle?: boolean;
  excludeCurrentDay?: boolean;
  predictionDate?: string | null;
  predictedEndMin?: number | null;
  predictedEndTime?: string | null;
  currentScheduledEndMin?: number | null;
  currentScheduledEndTime?: string | null;
  deltaMinutes?: number | null;
  controlCutoffMin?: number | null;
  controlCutoffTime?: string | null;
  controlCutoffTriggered?: boolean;
  controlCutoffExecutedTime?: string | null;
  startTempElutubaC?: number | null;
  forecastOutTempC?: number | null;
  calibratedOutTempC?: number | null;
  valloxOffsetC?: number;
  valloxOffsetSamples?: number;
  forecastOutRhPct?: number | null;
  startInRhPct?: number | null;
  forecastSolarSouthKwh?: number | null;
  trainedDays?: number;
  excludedDays?: number;
  maeC?: number | null;
  lastError?: string | null;
}

interface ApartmentState {
  title?: string;
  comfortMode?: boolean | null;
  ventilationHome?: boolean | null;
  statusFlag?: boolean | null;
  roomsHomeCount?: number;
  roomsKnownCount?: number;
  allRoomsHome?: boolean;
  allRoomsAway?: boolean;
  anyHeating?: boolean;
  valloxConnected?: boolean;
  cooling?: CoolingState;
  boost?: BoostState;
  fireplace?: FireplaceState;
  co2Auto?: Co2AutoState;
  fireplaceAuto?: FireplaceAutoState;
  vacationMode?: VacationModeState;
  heatingFinetune?: HeatingFinetuneState;
  ventilationHeating?: boolean | null;
}

interface BaosRestState {
  connected?: boolean;
  host?: string;
  error?: string | null;
  deviceName?: string;
  buildVersion?: string;
  systemTime?: string;
  timeMode?: string;
  timezone?: string;
  busConnected?: boolean;
  configuredDatapoints?: number;
  maxDatapoints?: number;
}

interface KnxTunnelState {
  connected?: boolean;
  host?: string;
  port?: number;
  channelId?: number | null;
  tunnelAddress?: string | null;
  error?: string | null;
  heatingMinutesMonth?: string | null;
  heatingMinutesCurrentMonth?: number | null;
  heatingMinutesByMonth?: Record<string, number>;
}

interface ValloxFault {
  slot?: number;
  code?: number;
  message?: string;
  severity?: number;
  severityLabel?: string;
  severe?: boolean;
  status?: number;
  statusLabel?: string;
  active?: boolean;
  solved?: boolean;
  count?: number | null;
  firstDate?: string | null;
  lastDate?: string | null;
}

interface ValloxState {
  connected?: boolean;
  host?: string;
  port?: number;
  error?: string | null;
  smartPlugUrl?: string | null;
  smartPlugWatts?: number | null;
  smartPlugError?: string | null;
  state?: number | null;
  profile?: string | null;
  extraTimerMinutes?: number | null;
  extraIndefinite?: boolean;
  boostTimerMinutes?: number | null;
  boostIndefinite?: boolean;
  boostActive?: boolean;
  fireplaceTimerMinutes?: number | null;
  fireplaceIndefinite?: boolean;
  fireplaceActive?: boolean;
  fireplaceExtractFanPct?: number | null;
  fireplaceSupplyFanPct?: number | null;
  fireplaceTimeMinutes?: number | null;
  cellState?: number | null;
  cellStateLabel?: string | null;
  ioHeater?: number | null;
  heaterOn?: boolean | null;
  estimatedHeaterWatts?: number | null;
  supplyHeatingAdjustMode?: number | null;
  supplyHeatingAdjustModeLabel?: string | null;
  fanSpeedPct?: number | null;
  extractAirTempC?: number | null;
  exhaustAirTempC?: number | null;
  outdoorAirTempC?: number | null;
  supplyCellAirTempC?: number | null;
  supplyAirTempC?: number | null;
  rhPct?: number | null;
  targetTempC?: number | null;
  homeSpeedPct?: number | null;
  awaySpeedPct?: number | null;
  boostSpeedPct?: number | null;
  homeTargetTempC?: number | null;
  awayTargetTempC?: number | null;
  boostTargetTempC?: number | null;
  extraTargetTempC?: number | null;
  extraExtractFanPct?: number | null;
  extraSupplyFanPct?: number | null;
  remainingFilterDays?: number | null;
  filterChangeIntervalDays?: number | null;
  filterReminderEnabled?: boolean;
  filterChangedDate?: string | null;
  filterNextChangeDate?: string | null;
  filterChangeDue?: boolean;
  limpMode?: boolean;
  totalFaultCount?: number;
  activeFaultCount?: number;
  hasActiveFault?: boolean;
  faults?: ValloxFault[];
  updatedAt?: string | null;
  heatingWattMinutesMonth?: string | null;
  heatingWattMinutesCurrentMonth?: number | null;
  heatingWattMinutesByMonth?: Record<string, number>;
}

interface ShellyState {
  connected?: boolean;
  url?: string | null;
  polling?: boolean;
  watts?: number | null;
  thresholdWatts?: number | null;
  lastPollAt?: string | null;
  error?: string | null;
}

interface Co2SensorState {
  connected?: boolean;
  source?: string | null;
  co2Ppm?: number | null;
  tempC?: number | null;
  rhPct?: number | null;
  lastReadAt?: string | null;
  error?: string | null;
}

interface ConnectionsState {
  baosRest?: BaosRestState;
  knxTunnel?: KnxTunnelState;
  vallox?: ValloxState;
  shelly?: ShellyState;
  co2?: Co2SensorState;
}

interface ServerState {
  bootId?: string;
  endpoint?: string | null;
  clients?: number;
  uiHash?: string;
  cpuTempC?: number | null;
  uptimeSeconds?: number | null;
  freeMemoryMb?: number | null;
  totalMemoryMb?: number | null;
  timeZone?: string;
}

interface TimerDatapoint {
  kind?: "valloxTemp";
  dpId: number | string;
  ga?: string;
  label: string;
  dpt: string;
  unit?: string;
  trueLabel?: string;
  falseLabel?: string;
  minTemp?: number;
  maxTemp?: number;
}

interface WeeklyTimer {
  id: number | string;
  kind?: TimerKind;
  description?: string;
  enabled?: boolean;
  triggerType?: string;
  schedule?: string;
  daysOfWeek?: string[];
  hour?: number | null;
  minute?: number | null;
  second?: number | null;
  timeFormatted?: string | null;
  targetDpId?: number | null;
  targetValue?: number | boolean | string | null;
  targetLabel?: string | null;
  targetGa?: string | null;
  roomId?: string | null;
  roomName?: string | null;
  dpt?: string | null;
  formattedValue?: string | null;
  targetTempC?: number | null;
  lastTriggeredAt?: string | null;
  lastTriggerStarted?: boolean;
  lastTriggerMessage?: string | null;
}

interface TimerTarget {
  roomId: string;
  name: string;
  englishName?: string;
  datapoints?: TimerDatapoint[];
}

interface RoomTempLogEntry {
  ts: number;
  vannituba?: number;
  elutuba?: number;
  magamistuba?: number;
  cellBypass?: boolean;
  valloxHeating?: boolean;
  fanPct?: number;
  co2Ppm?: number;
}

interface RoomTempLogCursor {
  bootId: string;
  tempRev: number;
}

interface RoomTempLogFullEvent {
  roomTempLog: RoomTempLogEntry[];
  rev?: number;
}

interface RoomTempLogSingleEvent {
  sample: RoomTempLogEntry;
  rev?: number;
}

interface RoomTempLogBatchEvent {
  samples: RoomTempLogEntry[];
  rev?: number;
}

type RoomTempLogEvent =
  | RoomTempLogFullEvent
  | RoomTempLogSingleEvent
  | RoomTempLogBatchEvent;

interface TelegramLogEntry {
  time?: string;
  epochMs?: number;
  kind?: string;
  source?: string;
  destination?: string;
  apci?: string;
  decoded?: string;
  label?: string;
}

interface ValloxEventLogEntry {
  time?: string;
  epochMs?: number;
  kind?: string;
  command?: string;
  summary?: string;
  details?: string;
}

interface Co2EventLogEntry {
  time?: string;
  epochMs?: number;
  kind?: string;
  co2Ppm?: number | null;
  tempC?: number | null;
  rhPct?: number | null;
  summary?: string;
  details?: string;
}

interface AppLogEntry {
  time?: string;
  epochMs?: number;
  level?: string;
  logger?: string;
  message?: string;
}

interface LogsApiResponse {
  bootId?: string;
  tgSeq?: number;
  vxSeq?: number;
  co2Seq?: number;
  appSeq?: number;
  telegrams?: TelegramLogEntry[];
  valloxEvents?: ValloxEventLogEntry[];
  co2Events?: Co2EventLogEntry[];
  appLogs?: AppLogEntry[];
}

interface AppState {
  mode?: AppMode;
  timestamp?: string;
  connections?: ConnectionsState;
  server?: ServerState;
  apartment?: ApartmentState;
  rooms?: RoomState[];
  groupAddresses?: GroupAddressSnapshot[];
  timers?: WeeklyTimer[];
  valloxTempTimers?: WeeklyTimer[];
  timerTargets?: TimerTarget[];
  roomTempLog?: RoomTempLogEntry[];
  roomTempLogDelta?: RoomTempLogEntry[];
  roomTempLogRev?: number;
  telegrams?: TelegramLogEntry[];
  valloxEvents?: ValloxEventLogEntry[];
  co2Events?: Co2EventLogEntry[];
  appLogs?: AppLogEntry[];
}

interface StatePatch {
  timestamp?: string;
  mode?: AppMode;
  rooms?: RoomState[];
  apartment?: ApartmentState;
  server?: ServerState;
  timers?: WeeklyTimer[];
  valloxTempTimers?: WeeklyTimer[];
  timerTargets?: TimerTarget[];
  connections?: Partial<ConnectionsState>;
}

interface ApiOkResponse {
  ok?: boolean;
}

interface GaReadResponse extends ApiOkResponse {
  scope?: "all";
  ga?: string;
}

interface RoomModeResponse extends ApiOkResponse {
  room: string;
  home: boolean;
}

interface RoomSetpointResponse extends ApiOkResponse {
  room: string;
  setpoint: number;
}

interface VentilationModeResponse extends ApiOkResponse {
  home: boolean;
}

interface TimerCreateOrUpdateResponse extends ApiOkResponse {
  id: number;
}

interface TimerDeleteResponse extends ApiOkResponse {
  deletedId: number;
}

interface TimerEnabledResponse extends ApiOkResponse {
  id: number;
  enabled: boolean;
}

interface BaosTimerRequest {
  name: string;
  dpId: number | string;
  value: number | boolean;
  days: string[];
  hour: number;
  minute: number;
}

interface ValloxTempTimerRequest {
  name: string;
  targetTemp: number;
  days: string[];
  hour: number;
  minute: number;
}

interface ValloxModeSettingsRequest {
  mode: ValloxModeId;
  fanSpeedPct?: number;
  extractFanPct?: number;
  supplyFanPct?: number;
  targetTempC?: number;
}

interface ValloxModeSettingsResponse extends ApiOkResponse, Pick<ValloxState, ValloxNumericSettingKey> {
  mode?: ValloxModeId;
}

type BoostStatusResponse = BoostState & ApiOkResponse;
type CoolingStatusResponse = CoolingState & ApiOkResponse;
type FireplaceStatusResponse = FireplaceState & ApiOkResponse;
type Co2AutoResponse = Co2AutoState & ApiOkResponse;
type FireplaceAutoResponse = FireplaceAutoState & ApiOkResponse;
type VacationModeResponse = VacationModeState & ApiOkResponse;
type HeatingFinetuneResponse = HeatingFinetuneState & ApiOkResponse;
