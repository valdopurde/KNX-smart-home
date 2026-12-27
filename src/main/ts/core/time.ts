import { JS_DAY_TO_KEY } from "./dom.ts";

const WEEKDAY_TO_INDEX = {
  Sun: 0,
  Mon: 1,
  Tue: 2,
  Wed: 3,
  Thu: 4,
  Fri: 5,
  Sat: 6
};

let apartmentTimeZone = null;
const partsFormatterCache = new Map();

function pad2(n) {
  return String(n).padStart(2, "0");
}

function getPartsFormatter(timeZone) {
  let fmt = partsFormatterCache.get(timeZone);
  if (!fmt) {
    fmt = new Intl.DateTimeFormat("en-US", {
      timeZone,
      weekday: "short",
      year: "numeric",
      month: "2-digit",
      day: "2-digit",
      hour: "2-digit",
      minute: "2-digit",
      second: "2-digit",
      hourCycle: "h23"
    });
    partsFormatterCache.set(timeZone, fmt);
  }
  return fmt;
}

export function normalizeTimeZone(tz) {
  if (typeof tz !== "string") return null;
  const trimmed = tz.trim();
  if (!trimmed) return null;
  try {
    getPartsFormatter(trimmed);
    return trimmed;
  } catch {
    return null;
  }
}

export function setApartmentTimeZone(tz) {
  apartmentTimeZone = normalizeTimeZone(tz);
  return apartmentTimeZone;
}

export function getApartmentTimeZone() {
  return apartmentTimeZone;
}

export function resolveTimeZone(explicitTz) {
  if (explicitTz === undefined) {
    return apartmentTimeZone;
  }
  return normalizeTimeZone(explicitTz);
}

function toSafeDate(dateOrMs) {
  if (dateOrMs instanceof Date) {
    return Number.isNaN(dateOrMs.getTime()) ? new Date() : dateOrMs;
  }
  if (typeof dateOrMs === "number" && Number.isFinite(dateOrMs)) {
    return new Date(dateOrMs);
  }
  if (typeof dateOrMs === "string" && dateOrMs) {
    const parsed = new Date(dateOrMs);
    if (!Number.isNaN(parsed.getTime())) return parsed;
  }
  return new Date();
}

export function getZonedParts(dateOrMs: any = new Date(), timeZone?) {
  const d = toSafeDate(dateOrMs);
  const tz = resolveTimeZone(timeZone);
  if (!tz) {
    return {
      year: d.getFullYear(),
      month: d.getMonth() + 1,
      day: d.getDate(),
      dayOfWeek: d.getDay(),
      hour: d.getHours(),
      minute: d.getMinutes(),
      second: d.getSeconds(),
      millisecond: d.getMilliseconds()
    };
  }
  const parts = getPartsFormatter(tz).formatToParts(d);
  let year = 0;
  let month = 1;
  let day = 1;
  let dayOfWeek = 0;
  let hour = 0;
  let minute = 0;
  let second = 0;
  for (const part of parts) {
    switch (part.type) {
      case "year": year = Number(part.value); break;
      case "month": month = Number(part.value); break;
      case "day": day = Number(part.value); break;
      case "weekday": dayOfWeek = WEEKDAY_TO_INDEX[part.value] ?? 0; break;
      case "hour": hour = Number(part.value); break;
      case "minute": minute = Number(part.value); break;
      case "second": second = Number(part.value); break;
      default: break;
    }
  }
  if (hour === 24) hour = 0;
  return {
    year,
    month,
    day,
    dayOfWeek,
    hour,
    minute,
    second,
    millisecond: ((d.getTime() % 1000) + 1000) % 1000
  };
}

export function zonedDayKey(dateOrMs: any = new Date(), timeZone?) {
  return JS_DAY_TO_KEY[getZonedParts(dateOrMs, timeZone).dayOfWeek];
}

export function zonedMinutesOfDay(dateOrMs: any = new Date(), timeZone?) {
  const p = getZonedParts(dateOrMs, timeZone);
  return p.hour * 60 + p.minute;
}

export function shiftCalendarDate(year, month, day, deltaDays) {
  const d = new Date(Date.UTC(year, month - 1, day + deltaDays));
  return {
    year: d.getUTCFullYear(),
    month: d.getUTCMonth() + 1,
    day: d.getUTCDate()
  };
}

export function formatDateTimeInZone(dateOrMs: any = new Date(), timeZone?) {
  const p = getZonedParts(dateOrMs, timeZone);
  return `${p.year}-${pad2(p.month)}-${pad2(p.day)}T${pad2(p.hour)}:${pad2(p.minute)}`;
}

export function formatTimeInZone(dateOrMs, timeZone?) {
  const d = dateOrMs instanceof Date ? dateOrMs : new Date(dateOrMs);
  if (Number.isNaN(d.getTime())) return String(dateOrMs ?? "");
  const p = getZonedParts(d, timeZone);
  return `${pad2(p.hour)}:${pad2(p.minute)}:${pad2(p.second)}`;
}

export function parseWallDateTimeToUtcMs(raw) {
  if (typeof raw !== "string") return NaN;
  const m = /^(\d{4})-(\d{2})-(\d{2})T(\d{2}):(\d{2})$/.exec(raw.trim());
  if (!m) return NaN;
  const year = Number(m[1]);
  const month = Number(m[2]);
  const day = Number(m[3]);
  const hour = Number(m[4]);
  const minute = Number(m[5]);
  const d = new Date(Date.UTC(year, month - 1, day, hour, minute, 0, 0));
  if (
    d.getUTCFullYear() !== year
    || d.getUTCMonth() !== month - 1
    || d.getUTCDate() !== day
    || d.getUTCHours() !== hour
    || d.getUTCMinutes() !== minute
  ) {
    return NaN;
  }
  return d.getTime();
}

export function formatWallUtcMs(utcMs) {
  const d = new Date(utcMs);
  return `${d.getUTCFullYear()}-${pad2(d.getUTCMonth() + 1)}-${pad2(d.getUTCDate())}T${pad2(d.getUTCHours())}:${pad2(d.getUTCMinutes())}`;
}

export function instantToWallUtcMs(dateOrMs: any = new Date(), timeZone?) {
  const p = getZonedParts(dateOrMs, timeZone);
  return Date.UTC(p.year, p.month - 1, p.day, p.hour, p.minute, p.second, p.millisecond);
}

export function zonedDateTimeToEpochMs(raw, timeZone?) {
  const targetUtcMs = parseWallDateTimeToUtcMs(raw);
  if (Number.isNaN(targetUtcMs)) return NaN;
  const tz = resolveTimeZone(timeZone);
  const utc = new Date(targetUtcMs);
  if (!tz) {
    const d = new Date(
      utc.getUTCFullYear(),
      utc.getUTCMonth(),
      utc.getUTCDate(),
      utc.getUTCHours(),
      utc.getUTCMinutes(),
      0,
      0
    );
    if (
      d.getFullYear() !== utc.getUTCFullYear()
      || d.getMonth() !== utc.getUTCMonth()
      || d.getDate() !== utc.getUTCDate()
      || d.getHours() !== utc.getUTCHours()
      || d.getMinutes() !== utc.getUTCMinutes()
    ) {
      return NaN;
    }
    return d.getTime();
  }
  let guess = targetUtcMs;
  for (let i = 0; i < 2; i++) {
    const actualUtcMs = instantToWallUtcMs(guess, tz);
    const diff = targetUtcMs - actualUtcMs;
    if (diff === 0) break;
    guess += diff;
  }
  return guess;
}
