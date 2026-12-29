// The rules for Tether's own alarms on the server side: putting the phone's list together with changes it
// hasn't confirmed, spotting two alarms at the same time, and saying it all in words. No Cloudflare in here,
// so it can be tested with plain Node. The phone's copy is the one that rings; this is only a view of it.
import type { AlarmChange, PhoneAlarm } from './store';

export const DAY_NAMES = ['mon', 'tue', 'wed', 'thu', 'fri', 'sat', 'sun'] as const;
export type DayName = (typeof DAY_NAMES)[number];
export const toNumbers = (days: readonly DayName[]) => [...new Set(days.map((d) => DAY_NAMES.indexOf(d) + 1))].sort((a, b) => a - b);

export type ListedAlarm = PhoneAlarm & { waiting?: 'new' | 'changed' | 'deleting' };

/** The phone's list as it will be once every waiting change has reached it. */
export function merged(list: PhoneAlarm[], waiting: AlarmChange[]): ListedAlarm[] {
  const out: ListedAlarm[] = list.map((a) => ({ ...a }));
  for (const c of waiting) {
    if (c.op === 'put') {
      const i = out.findIndex((a) => a.id === c.alarm.id);
      if (i < 0) out.push({ ...c.alarm, nextAt: 0, waiting: 'new' });
      else out[i] = { ...c.alarm, nextAt: 0, waiting: out[i].waiting === 'new' ? 'new' : 'changed' };
    } else if (c.op === 'delete') {
      const i = out.findIndex((a) => a.id === c.alarmId);
      if (i >= 0) out[i] = { ...out[i], waiting: 'deleting' };
    }
  }
  return out.sort((a, b) => a.hour * 60 + a.minute - (b.hour * 60 + b.minute));
}

const weekday = (date: string) => new Date(`${date}T12:00:00Z`).getUTCDay() || 7;

/** Both on, same minute, and at least one day in common. */
export function clash(a: ListedAlarm, b: ListedAlarm): boolean {
  if (a.id === b.id || !a.on || !b.on || a.waiting === 'deleting' || b.waiting === 'deleting') return false;
  if (a.hour !== b.hour || a.minute !== b.minute) return false;
  if (a.days.length && b.days.length) return a.days.some((d) => b.days.includes(d));
  if (!a.days.length && !b.days.length) return a.date === b.date;
  const [often, once] = a.days.length ? [a, b] : [b, a];
  return often.days.includes(weekday(once.date));
}

export function clashes(list: ListedAlarm[]): [ListedAlarm, ListedAlarm][] {
  const out: [ListedAlarm, ListedAlarm][] = [];
  list.forEach((a, i) => list.slice(i + 1).forEach((b) => clash(a, b) && out.push([a, b])));
  return out;
}

/** Today's date and the minute of the day in a time zone. */
export function localNow(zone: string, now = Date.now()): { date: string; minute: number } {
  const p = Object.fromEntries(
    new Intl.DateTimeFormat('en-CA', { timeZone: zone, year: 'numeric', month: '2-digit', day: '2-digit', hour: '2-digit', minute: '2-digit', hourCycle: 'h23' })
      .formatToParts(new Date(now))
      .map((x) => [x.type, x.value])
  );
  return { date: `${p.year}-${p.month}-${p.day}`, minute: Number(p.hour) * 60 + Number(p.minute) };
}

export const plusDays = (date: string, n: number) => new Date(Date.parse(`${date}T12:00:00Z`) + n * 86400_000).toISOString().slice(0, 10);

/** The first day this time comes round again. */
export function nextDate(hour: number, minute: number, zone: string, now = Date.now()): string {
  const t = localNow(zone, now);
  return hour * 60 + minute > t.minute ? t.date : plusDays(t.date, 1);
}

/** A one-time alarm whose moment has gone. */
export function past(a: Pick<PhoneAlarm, 'days' | 'date' | 'hour' | 'minute'>, zone: string, now = Date.now()): boolean {
  if (a.days.length) return false;
  const t = localNow(zone, now);
  return a.date < t.date || (a.date === t.date && a.hour * 60 + a.minute <= t.minute);
}

export const clockText = (hour: number, minute: number) => `${hour % 12 || 12}:${String(minute).padStart(2, '0')} ${hour < 12 ? 'AM' : 'PM'}`;

export function daysText(a: Pick<PhoneAlarm, 'days' | 'date'>): string {
  const d = a.days.join('');
  if (d === '1234567') return 'every day';
  if (d === '12345') return 'weekdays';
  if (d === '67') return 'weekends';
  if (a.days.length) return a.days.map((n) => DAY_NAMES[n - 1][0].toUpperCase() + DAY_NAMES[n - 1].slice(1)).join(', ');
  return new Date(`${a.date}T12:00:00Z`).toLocaleDateString('en-US', { timeZone: 'UTC', weekday: 'short', month: 'short', day: 'numeric' }) + ', once';
}

export function alarmText(a: ListedAlarm): string {
  const parts = [`${clockText(a.hour, a.minute)}, ${daysText(a)}${a.label ? `, "${a.label}"` : ''}`];
  if (!a.on) parts.push('OFF');
  if (a.stop === 'sum') parts.push('a sum to stop it');
  if (!a.flash) parts.push('no flashing light');
  if (a.waiting === 'new') parts.push('NOT ON THE PHONE YET, it will not ring until the phone checks in');
  if (a.waiting === 'changed') parts.push('CHANGE NOT ON THE PHONE YET, the old version still rings until the phone checks in');
  if (a.waiting === 'deleting') parts.push('DELETE NOT ON THE PHONE YET, it still rings until the phone checks in');
  return `[${a.id}] ${parts.join('; ')}`;
}
