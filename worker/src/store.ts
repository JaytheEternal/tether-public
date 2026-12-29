// Everything the phone sends lives in one SQLite Durable Object. Kept small on purpose:
// - notifications: 48 hours at most, deleted as soon as they leave the phone's shade
// - notification log: a copy of every notification that came in, kept 48 hours even after it is swiped away
// - location: the latest point only, no history
// - battery: one sample per sync for 24 hours (for drain trends)
// - screen time: today's top apps, plus 7 daily totals
// - commands: what Claude asked the phone to do, kept 24 hours
// - driving shifts: start and end, plus a copy of the notifications that came in during each one, 48 hours
// - driving hours (the shift log): each shift's start, end and what started it, 400 days, no notifications
// - where the user parked: the latest spot only, precise, sent once when a drive ends
// - the Tether app's settings backup: the latest only (never the device token)
// - shared items (links, text, pictures the user sends from a Share menu): 48 hours, 30 at most
// - missed calls: the phone's own list for the last 48 hours, replaced at every report
// - what's playing: the latest report only
// - the home screen widget's text: the latest only
import { DurableObject } from 'cloudflare:workers';

export const NOTE_KEEP_MS = 48 * 3600_000;
export const LOG_KEEP_MS = 48 * 3600_000;
const MAX_LOG = 1500;
const CMD_KEEP_MS = 24 * 3600_000;
const BATTERY_KEEP_MS = 24 * 3600_000;
const MAX_NOTES = 400;
const MAX_TEXT = 600;
export const SHARE_KEEP_MS = 48 * 3600_000;
const MAX_SHARES = 30;
/** Base64 characters, about 1.1 MB of picture. The phone shrinks pictures well under this. */
/** One phone per deployment; this names its Durable Object. Changing it starts a new, empty store. */
export const PHONE_ID = 'jay';
export const MAX_IMAGE_B64 = 1_500_000;
export const MAX_SETTINGS_BYTES = 128 * 1024;
const SHIFT_LOG_KEEP_MS = 400 * 24 * 3600_000;
const SHIFT_KEEP_MS = 48 * 3600_000;

export interface NoteIn {
  key: string;
  pkg: string;
  app: string;
  title?: string;
  text?: string;
  postedAt: number;
  conversation?: boolean;
  canReply?: boolean;
}

export interface DeviceIn {
  appVersion?: string;
  battery?: number; // 0-100
  charging?: boolean;
  batteryTempC?: number;
  dnd?: string; // off | priority | alarms | total | unknown
  nextAlarm?: number | null; // ms
  listener?: boolean;
  permissions?: Record<string, boolean>;
  driving?: DrivingIn;
  /** Whether the phone's live link (instant commands) is on in the app. */
  live?: boolean;
  /** Wake word: off | always | charging, plus whether it's listening right now and when it last heard "Hey Claude". */
  wake?: {
    mode?: string;
    listening?: boolean;
    heardAt?: number | null;
    ready?: boolean;
    /** What the last wake did (opened Claude voice, couldn't open, ...). */
    result?: string | null;
    /** Android handing the listener only silence (another app has the mic, or Tether lost it). */
    silenced?: boolean;
    micHeld?: boolean;
    frames?: number;
    /** Highest wake score in the last 10 minutes. */
    peak?: { score: number; at: number } | null;
    error?: string | null;
    voiceCheck?: { trained?: boolean; on?: boolean; trainedAt?: number | null; clips?: number; turnedAway?: number };
  };
  /** Lost mode: on makes the phone listen for "Hey Claude" whatever the wake word setting, and ring when it hears it. */
  lost?: { on: boolean; since?: number | null };
  /** Stream mode: the phone silenced for a stream, and when it goes back. */
  stream?: { on: boolean; until?: number | null };
  /** Ringer: normal | vibrate | silent, and volumes in percent. */
  ringer?: string;
  volumes?: Record<string, number>;
  /** The check the phone runs when driving starts: what it found (low battery, mobile data off). */
  preShift?: { at: number; problems: string[] } | null;
}

export interface DrivingIn {
  on: boolean;
  /** When this stretch of driving started (ms). */
  since?: number | null;
  /** When the last stretch ended (ms), sent once it's over. */
  endedAt?: number | null;
  /** uber (Uber Driver was online or open), motion (the phone sensed it's in a vehicle), car (the car's
   * Bluetooth connected) or manual (the user or Claude turned it on). */
  source?: string;
  /** auto, on or off: the setting in the app. */
  mode?: string;
}

export interface MediaIn {
  app: string;
  pkg?: string;
  title?: string;
  artist?: string;
  album?: string;
  state?: string; // playing | paused | stopped | buffering | other
  positionMs?: number | null;
  durationMs?: number | null;
}

export interface CallIn {
  name?: string;
  number?: string;
  at: number;
  isNew?: boolean;
}

export interface ShareIn {
  kind: 'text' | 'link' | 'image';
  text?: string;
  subject?: string;
  url?: string;
  mime?: string;
  /** Base64 picture, for kind image. */
  data?: string;
  fromApp?: string;
  at?: number;
}

export interface Share {
  id: number;
  kind: 'text' | 'link' | 'image';
  text: string;
  subject: string;
  url: string;
  mime: string;
  fromApp: string;
  at: number;
  seen: boolean;
  bytes: number;
}

export interface Widget {
  title: string;
  text: string;
  at: number;
}

export interface Shift {
  id: number;
  start: number;
  end: number | null;
  source: string;
  recapped: boolean;
  count: number;
}

export interface LocationIn {
  lat: number;
  lon: number;
  accuracyM?: number;
  place?: string;
  at: number;
}

export interface UsageIn {
  day: string; // YYYY-MM-DD, phone's local day
  totalMin: number;
  unlocks?: number;
  apps: { app: string; min: number }[];
}

export interface UsageDay {
  day: string;
  totalMin: number;
  unlocks: number | null;
  apps: { app: string; min: number }[];
  at: number;
}

export interface CommandResult {
  id: number;
  ok: boolean;
  error?: string;
}

export interface SyncIn {
  device?: DeviceIn;
  location?: LocationIn;
  posted?: NoteIn[];
  removed?: string[];
  /** When present, every notification key the phone still shows; anything else is dropped. */
  activeKeys?: string[];
  results?: CommandResult[];
  usage?: UsageIn;
  /** What's playing, newest first. An empty list means nothing is (or the user turned this off). */
  media?: MediaIn[];
  /** Missed calls from the last 48 hours, newest first. Replaces the last list. */
  calls?: CallIn[];
  /** Where the user parked, sent once when a drive ends (precise, unlike location). */
  parked?: LocationIn;
  /** Tether's own alarms. Apps before 1.1.0 don't send this. */
  alarms?: AlarmsIn;
}

/** One of Tether's own alarms, as the phone keeps it. days: 1 = Monday ... 7 = Sunday; empty with a date for once. */
export interface PhoneAlarm {
  id: string;
  label: string;
  hour: number;
  minute: number;
  days: number[];
  date: string;
  on: boolean;
  stop: 'hold' | 'sum';
  flash: boolean;
  /** When the phone has it set for. 0 when off. */
  nextAt?: number;
}

export interface AlarmEvent {
  what: string;
  label: string;
  due: number;
  at: number;
  how?: string | null;
}

/** The phone's own list, which is the one that rings. */
export interface AlarmsIn {
  list?: PhoneAlarm[];
  /** Ids of the changes below that the phone has carried out. */
  applied?: string[];
  events?: AlarmEvent[];
  ringing?: { label: string; since: number; due: number } | null;
  zone?: string;
  exact?: boolean;
  fullScreen?: boolean;
  notifications?: boolean;
  silenced?: boolean;
}

/** A change to the phone's alarms, kept until the phone says it has it, however long that takes. */
export type AlarmChange =
  | { op: 'put'; alarm: PhoneAlarm }
  | { op: 'delete'; alarmId: string }
  | { op: 'stop'; since: number };

export type CommandKind =
  | 'dismiss' | 'reply' | 'dnd' | 'alarm' | 'timer' | 'media' | 'driving'
  | 'ring' | 'ringer' | 'volume' | 'notify' | 'stream' | 'lost';

export interface ShiftDay {
  day: string;
  minutes: number;
  shifts: { start: number; end: number | null; source: string }[];
}
export interface Command {
  id: number;
  kind: CommandKind;
  args: any;
  createdAt: number;
}

export interface LogNote {
  id: number;
  key: string;
  pkg: string;
  app: string;
  title: string;
  text: string;
  postedAt: number;
  /** When it left the phone's shade (swiped away, opened or answered), or null while it's still there. */
  clearedAt: number | null;
  /** The id get_notifications uses, while it's still on the phone. */
  liveId: number | null;
}

export interface Note {
  id: number;
  key: string;
  pkg: string;
  app: string;
  title: string;
  text: string;
  postedAt: number;
  conversation: boolean;
  canReply: boolean;
}

const clip = (s: unknown, n = MAX_TEXT) => String(s ?? '').slice(0, n);
const num = (v: unknown) => (typeof v === 'number' && Number.isFinite(v) ? v : null);

// The phone already hides sign-in codes, card-like numbers and links with secrets before it sends anything.
// The log keeps text longer, so it runs the same rules again here in case an older app version missed one.
const CODE_HINT = /(code|otp|passcode|pass code|verif|one[- ]?time|2fa|two[- ]factor|pin\b|sign[- ]?in|log[- ]?in|security|confirm|authori[sz])/i;
const CODE = /\b\d{3,4}[- ]\d{3,4}\b|\b\d{4,10}\b|\b(?=[A-Za-z0-9]*\d)(?=[A-Za-z0-9]*[A-Za-z])[A-Za-z0-9]{6,10}\b/g;
const LONG_NUMBER = /\b(?:\d[ -]?){12,19}\b/g;
const LINK_SECRET = /(https?:\/\/\S*?[?&](?:token|code|key|sig|auth)[^\s]*)/gi;
export function redact(text: string): string {
  let out = text.replace(LONG_NUMBER, '[number hidden]').replace(LINK_SECRET, '[link hidden]');
  if (out.includes('[code hidden]')) return out;
  if (CODE_HINT.test(out)) out = out.replace(CODE, '[code hidden]');
  return out;
}

export class PhoneStore extends DurableObject<Env> {
  private sql: SqlStorage;

  constructor(ctx: DurableObjectState, env: Env) {
    super(ctx, env);
    this.sql = ctx.storage.sql;
    ctx.blockConcurrencyWhile(async () => {
      this.sql.exec(`CREATE TABLE IF NOT EXISTS notes(
        id INTEGER PRIMARY KEY AUTOINCREMENT, key TEXT UNIQUE NOT NULL, pkg TEXT, app TEXT, title TEXT, text TEXT,
        posted_at INTEGER, seen_at INTEGER, conversation INTEGER DEFAULT 0, can_reply INTEGER DEFAULT 0)`);
      this.sql.exec(`CREATE TABLE IF NOT EXISTS commands(
        id INTEGER PRIMARY KEY AUTOINCREMENT, kind TEXT NOT NULL, args TEXT, created_at INTEGER,
        sent_at INTEGER, done_at INTEGER, ok INTEGER, error TEXT)`);
      this.sql.exec(`CREATE TABLE IF NOT EXISTS battery(t INTEGER PRIMARY KEY, level INTEGER, charging INTEGER)`);
      this.sql.exec(`CREATE TABLE IF NOT EXISTS usage(day TEXT PRIMARY KEY, total_min INTEGER, unlocks INTEGER, apps TEXT, at INTEGER)`);
      this.sql.exec(`CREATE TABLE IF NOT EXISTS kv(k TEXT PRIMARY KEY, v TEXT)`);
      this.sql.exec(`CREATE TABLE IF NOT EXISTS shifts(
        id INTEGER PRIMARY KEY AUTOINCREMENT, start INTEGER NOT NULL, end_at INTEGER, source TEXT, recapped INTEGER DEFAULT 0)`);
      this.sql.exec(`CREATE TABLE IF NOT EXISTS shift_notes(
        shift_id INTEGER NOT NULL, key TEXT NOT NULL, app TEXT, title TEXT, text TEXT, posted_at INTEGER, PRIMARY KEY(shift_id, key))`);
      this.sql.exec(`CREATE TABLE IF NOT EXISTS shares(
        id INTEGER PRIMARY KEY AUTOINCREMENT, kind TEXT NOT NULL, text TEXT, subject TEXT, url TEXT, mime TEXT, data TEXT,
        from_app TEXT, at INTEGER, seen INTEGER DEFAULT 0)`);
      this.sql.exec(`CREATE TABLE IF NOT EXISTS calls(id INTEGER PRIMARY KEY AUTOINCREMENT, name TEXT, number TEXT, at INTEGER, is_new INTEGER)`);
      // Driving hours, kept long after the shift's notifications are gone. Same id as the shift.
      this.sql.exec(`CREATE TABLE IF NOT EXISTS shift_log(id INTEGER PRIMARY KEY, start INTEGER NOT NULL, end_at INTEGER, source TEXT)`);
      // Every notification that came in, for 48 hours, whether or not it's still on the phone. A notification
      // that updates in place (a chat thread with a new message) gets a new row when its time changes.
      this.sql.exec(`CREATE TABLE IF NOT EXISTS note_log(
        id INTEGER PRIMARY KEY AUTOINCREMENT, key TEXT NOT NULL, pkg TEXT, app TEXT, title TEXT, text TEXT,
        posted_at INTEGER NOT NULL, cleared_at INTEGER, UNIQUE(key, posted_at))`);
      // Changes to Tether's own alarms that the phone hasn't confirmed. Not in commands, which are dropped after a day.
      this.sql.exec(`CREATE TABLE IF NOT EXISTS alarm_changes(n INTEGER PRIMARY KEY AUTOINCREMENT, id TEXT UNIQUE NOT NULL, change TEXT NOT NULL, created_at INTEGER NOT NULL)`);
      // First run after this update: start the log from what's on the phone now.
      this.sql.exec(`INSERT OR IGNORE INTO note_log(key, pkg, app, title, text, posted_at) SELECT key, pkg, app, title, text, posted_at FROM notes`);
    });
  }

  private get<T>(k: string): T | null {
    const row = this.sql.exec<{ v: string }>('SELECT v FROM kv WHERE k = ?', k).toArray()[0];
    return row ? (JSON.parse(row.v) as T) : null;
  }
  private put(k: string, v: unknown) {
    this.sql.exec('INSERT INTO kv(k, v) VALUES(?, ?) ON CONFLICT(k) DO UPDATE SET v = excluded.v', k, JSON.stringify(v));
  }

  private purge(now = Date.now()) {
    this.sql.exec('DELETE FROM notes WHERE seen_at < ?', now - NOTE_KEEP_MS);
    this.sql.exec('DELETE FROM commands WHERE created_at < ?', now - CMD_KEEP_MS);
    // A stop is for the alarm ringing now; anything else waits for the phone (a month at most).
    this.sql.exec(`DELETE FROM alarm_changes WHERE created_at < ? OR (created_at < ? AND change LIKE '{"op":"stop"%')`, now - 30 * 86400_000, now - 5 * 60_000);
    this.sql.exec('DELETE FROM battery WHERE t < ?', now - BATTERY_KEEP_MS);
    this.sql.exec("DELETE FROM usage WHERE day NOT IN (SELECT day FROM usage ORDER BY day DESC LIMIT 7)");
    this.sql.exec('DELETE FROM shift_notes WHERE shift_id IN (SELECT id FROM shifts WHERE end_at IS NOT NULL AND end_at < ?)', now - SHIFT_KEEP_MS);
    this.sql.exec('DELETE FROM shifts WHERE end_at IS NOT NULL AND end_at < ?', now - SHIFT_KEEP_MS);
    // A shift still open after 48 hours keeps its newest 48 hours of notifications only.
    this.sql.exec('DELETE FROM shift_notes WHERE posted_at < ?', now - SHIFT_KEEP_MS);
    this.sql.exec('DELETE FROM shares WHERE at < ?', now - SHARE_KEEP_MS);
    this.sql.exec('DELETE FROM shares WHERE id NOT IN (SELECT id FROM shares ORDER BY id DESC LIMIT ?)', MAX_SHARES);
    this.sql.exec('DELETE FROM calls WHERE at < ?', now - 48 * 3600_000);
    this.sql.exec('DELETE FROM shift_log WHERE end_at IS NOT NULL AND end_at < ?', now - SHIFT_LOG_KEEP_MS);
    this.sql.exec('DELETE FROM note_log WHERE posted_at < ?', now - LOG_KEEP_MS);
    this.sql.exec('DELETE FROM note_log WHERE id NOT IN (SELECT id FROM note_log ORDER BY posted_at DESC LIMIT ?)', MAX_LOG);
    // Never more than MAX_NOTES: the oldest go first.
    this.sql.exec('DELETE FROM notes WHERE id NOT IN (SELECT id FROM notes ORDER BY posted_at DESC LIMIT ?)', MAX_NOTES);
  }

  private async keepAlarm() {
    if ((await this.ctx.storage.getAlarm()) == null) await this.ctx.storage.setAlarm(Date.now() + 3600_000);
  }

  /** Hourly clean-up, so nothing outlives its limit even if the phone stops syncing. */
  async alarm() {
    this.purge();
    const left = this.sql
      .exec<{ n: number }>(
        'SELECT (SELECT COUNT(*) FROM notes) + (SELECT COUNT(*) FROM commands) + (SELECT COUNT(*) FROM battery) + (SELECT COUNT(*) FROM shares) + (SELECT COUNT(*) FROM shift_notes) + (SELECT COUNT(*) FROM calls) + (SELECT COUNT(*) FROM note_log) + (SELECT COUNT(*) FROM alarm_changes) AS n'
      )
      .one().n;
    if (left > 0) await this.ctx.storage.setAlarm(Date.now() + 3600_000);
  }

  /** The phone's check-in: takes what it sends, gives back the commands waiting for it. */
  async sync(input: SyncIn): Promise<{ commands: Command[]; alarmChanges: ({ id: string } & AlarmChange)[]; pollSeconds: number; widget: Widget | null }> {
    const now = Date.now();

    // Driving: a shift opens when the phone says driving started, and closes (below, after this
    // check-in's notifications are copied in) when it says driving stopped.
    const drive = input.device?.driving;
    let open = this.openShift();
    if (drive && drive.on && !open) {
      const start = Math.min(num(drive.since) ?? now, now);
      this.sql.exec('INSERT INTO shifts(start, source) VALUES(?, ?)', start, clip(drive.source || 'uber', 20));
      open = this.openShift();
      if (open) this.sql.exec('INSERT OR REPLACE INTO shift_log(id, start, source) VALUES(?, ?, ?)', open.id, start, clip(drive.source || 'uber', 20));
      // Notifications already held that came in after the shift started count toward it too.
      if (open) {
        this.sql.exec(
          'INSERT OR IGNORE INTO shift_notes(shift_id, key, app, title, text, posted_at) SELECT ?, key, app, title, text, posted_at FROM notes WHERE posted_at >= ?',
          open.id, open.start
        );
      }
    }

    for (const n of (input.posted ?? []).slice(0, 200)) {
      if (!n?.key || !n.pkg) continue;
      const postedAt = num(n.postedAt) ?? now;
      const endedAt = drive && !drive.on ? num(drive.endedAt) ?? now : Infinity;
      if (open && postedAt >= open.start && postedAt <= endedAt) {
        this.sql.exec(
          `INSERT INTO shift_notes(shift_id, key, app, title, text, posted_at) VALUES(?,?,?,?,?,?)
           ON CONFLICT(shift_id, key) DO UPDATE SET title=excluded.title, text=excluded.text, posted_at=excluded.posted_at`,
          open.id, clip(n.key, 300), clip(n.app || n.pkg, 100), clip(n.title, 200), clip(n.text), postedAt
        );
      }
      this.sql.exec(
        `INSERT INTO note_log(key, pkg, app, title, text, posted_at) VALUES(?,?,?,?,?,?)
         ON CONFLICT(key, posted_at) DO UPDATE SET app=excluded.app, title=excluded.title, text=excluded.text, cleared_at=NULL`,
        clip(n.key, 300), clip(n.pkg, 200), clip(n.app || n.pkg, 100), redact(clip(n.title, 200)), redact(clip(n.text)), postedAt
      );
      this.sql.exec(
        `INSERT INTO notes(key, pkg, app, title, text, posted_at, seen_at, conversation, can_reply) VALUES(?,?,?,?,?,?,?,?,?)
         ON CONFLICT(key) DO UPDATE SET app=excluded.app, title=excluded.title, text=excluded.text, posted_at=excluded.posted_at,
         seen_at=excluded.seen_at, conversation=excluded.conversation, can_reply=excluded.can_reply`,
        clip(n.key, 300), clip(n.pkg, 200), clip(n.app || n.pkg, 100), clip(n.title, 200), clip(n.text),
        num(n.postedAt) ?? now, now, n.conversation ? 1 : 0, n.canReply ? 1 : 0
      );
    }
    const gone = (key: string) => {
      this.sql.exec('DELETE FROM notes WHERE key = ?', key);
      // The log keeps it; it only notes when it left the phone.
      this.sql.exec('UPDATE note_log SET cleared_at = ? WHERE key = ? AND cleared_at IS NULL', now, key);
    };
    for (const key of (input.removed ?? []).slice(0, 500)) gone(String(key));
    if (Array.isArray(input.activeKeys)) {
      const keep = new Set(input.activeKeys.map(String));
      for (const { key } of this.sql.exec<{ key: string }>('SELECT key FROM notes').toArray()) {
        if (!keep.has(key)) gone(key);
      }
      // Log entries whose notification is no longer on the phone, even ones never held in notes.
      for (const { key } of this.sql.exec<{ key: string }>('SELECT DISTINCT key FROM note_log WHERE cleared_at IS NULL').toArray()) {
        if (!keep.has(key)) this.sql.exec('UPDATE note_log SET cleared_at = ? WHERE key = ? AND cleared_at IS NULL', now, key);
      }
    }

    for (const r of input.results ?? []) {
      if (typeof r?.id !== 'number') continue;
      this.sql.exec('UPDATE commands SET done_at = ?, ok = ?, error = ? WHERE id = ? AND done_at IS NULL', now, r.ok ? 1 : 0, r.ok ? null : clip(r.error, 200), r.id);
    }

    if (drive && !drive.on && open) {
      const end = Math.max(open.start, Math.min(num(drive.endedAt) ?? now, now));
      this.sql.exec('UPDATE shifts SET end_at = ? WHERE id = ?', end, open.id);
      this.sql.exec('UPDATE shift_log SET end_at = ? WHERE id = ?', end, open.id);
    }

    if (input.device) {
      const d = input.device;
      // Merged over the last report, so a check-in that leaves a field out keeps its last known value
      // (the app sends null, not nothing, for a field that is now empty, such as no next alarm).
      this.put('device', { ...(this.get<DeviceIn>('device') ?? {}), ...d, at: now });
      if (num(d.battery) != null) this.sql.exec('INSERT OR REPLACE INTO battery(t, level, charging) VALUES(?,?,?)', now, Math.round(d.battery!), d.charging ? 1 : 0);
    }
    if (input.location && num(input.location.lat) != null && num(input.location.lon) != null) {
      const l = input.location;
      // Rounded to about 1 km on the way in, whatever the phone sent.
      this.put('location', { lat: Math.round(l.lat * 100) / 100, lon: Math.round(l.lon * 100) / 100, accuracyM: num(l.accuracyM), place: clip(l.place, 120), at: num(l.at) ?? now });
    }
    if (input.parked && num(input.parked.lat) != null && num(input.parked.lon) != null) {
      const p = input.parked;
      this.put('parked', {
        lat: Math.round(p.lat * 1e5) / 1e5, lon: Math.round(p.lon * 1e5) / 1e5, accuracyM: num(p.accuracyM), place: clip(p.place, 120), at: Math.min(num(p.at) ?? now, now),
      });
    }
    if (input.usage?.day && /^\d{4}-\d{2}-\d{2}$/.test(input.usage.day)) {
      const u = input.usage;
      const apps = (u.apps ?? []).slice(0, 15).map((a) => ({ app: clip(a.app, 80), min: Math.round(num(a.min) ?? 0) }));
      this.sql.exec('INSERT OR REPLACE INTO usage(day, total_min, unlocks, apps, at) VALUES(?,?,?,?,?)', u.day, Math.round(num(u.totalMin) ?? 0), num(u.unlocks), JSON.stringify(apps), now);
    }

    if (Array.isArray(input.media)) {
      const media = input.media.slice(0, 5).map((m) => ({
        app: clip(m?.app, 80), pkg: clip(m?.pkg, 200), title: clip(m?.title, 200), artist: clip(m?.artist, 200), album: clip(m?.album, 200),
        state: clip(m?.state || 'other', 20), positionMs: num(m?.positionMs), durationMs: num(m?.durationMs),
      }));
      this.put('media', { sessions: media, at: now });
    }
    if (Array.isArray(input.calls)) {
      this.sql.exec('DELETE FROM calls');
      for (const c of input.calls.slice(0, 30)) {
        if (num(c?.at) == null) continue;
        this.sql.exec('INSERT INTO calls(name, number, at, is_new) VALUES(?,?,?,?)', clip(c.name, 80), clip(c.number, 40), c.at, c.isNew ? 1 : 0);
      }
    }

    if (input.alarms && Array.isArray(input.alarms.list)) {
      const a = input.alarms;
      for (const id of (a.applied ?? []).slice(-200)) this.sql.exec('DELETE FROM alarm_changes WHERE id = ?', String(id));
      this.put('alarms', {
        list: a.list!.slice(0, 60).map((x) => ({
          id: clip(x?.id, 40), label: clip(x?.label, 80), hour: num(x?.hour) ?? 0, minute: num(x?.minute) ?? 0,
          days: Array.isArray(x?.days) ? x.days.filter((d) => Number.isInteger(d) && d >= 1 && d <= 7) : [],
          date: clip(x?.date, 10), on: x?.on !== false, stop: x?.stop === 'sum' ? 'sum' : 'hold', flash: x?.flash !== false, nextAt: num(x?.nextAt) ?? 0,
        })),
        events: (a.events ?? []).slice(-30).map((e) => ({ what: clip(e?.what, 20), label: clip(e?.label, 80), due: num(e?.due) ?? 0, at: num(e?.at) ?? 0, how: e?.how ? clip(e.how, 120) : null })),
        ringing: a.ringing ? { label: clip(a.ringing.label, 80), since: num(a.ringing.since) ?? 0, due: num(a.ringing.due) ?? 0 } : null,
        zone: clip(a.zone, 60), exact: a.exact !== false, fullScreen: a.fullScreen !== false, notifications: a.notifications !== false, silenced: a.silenced === true, at: now,
      });
    }

    this.put('lastSync', now);
    this.purge(now);
    await this.keepAlarm();

    const pending = this.sql
      .exec<{ id: number; kind: CommandKind; args: string; created_at: number }>('SELECT id, kind, args, created_at FROM commands WHERE done_at IS NULL ORDER BY id')
      .toArray();
    const alarmChanges = this.alarmChanges();
    if (pending.length) this.sql.exec('UPDATE commands SET sent_at = ? WHERE done_at IS NULL', now);
    return {
      commands: pending.map((c) => ({ id: c.id, kind: c.kind, args: JSON.parse(c.args || '{}'), createdAt: c.created_at })),
      // While commands wait or the screen is on, the phone checks back sooner (it decides about the screen).
      alarmChanges,
      pollSeconds: pending.length || alarmChanges.length ? 30 : 60,
      widget: this.get<Widget>('widget'),
    };
  }

  // ---- reads for the tools ----

  notes(opts: { app?: string; sinceMs?: number; limit?: number; ids?: number[] } = {}): Note[] {
    this.purge();
    let rows = this.sql
      .exec<any>('SELECT id, key, pkg, app, title, text, posted_at, conversation, can_reply FROM notes WHERE posted_at >= ? ORDER BY posted_at DESC', opts.sinceMs ?? 0)
      .toArray();
    if (opts.ids) rows = rows.filter((r) => opts.ids!.includes(r.id));
    if (opts.app) {
      const q = opts.app.toLowerCase();
      rows = rows.filter((r) => String(r.app).toLowerCase().includes(q) || String(r.pkg).toLowerCase().includes(q));
    }
    return rows.slice(0, opts.limit ?? 500).map((r) => ({
      id: r.id, key: r.key, pkg: r.pkg, app: r.app, title: r.title ?? '', text: r.text ?? '', postedAt: r.posted_at,
      conversation: !!r.conversation, canReply: !!r.can_reply,
    }));
  }

  /** The 48-hour log, newest first: every notification that came in, swiped away or not. */
  log(opts: { app?: string; sinceMs?: number; limit?: number; clearedOnly?: boolean } = {}): { entries: LogNote[]; total: number } {
    this.purge();
    let rows = this.sql
      .exec<any>(
        `SELECT l.id, l.key, l.pkg, l.app, l.title, l.text, l.posted_at, l.cleared_at, n.id AS live_id
         FROM note_log l LEFT JOIN notes n ON n.key = l.key AND l.cleared_at IS NULL
         WHERE l.posted_at >= ? ${opts.clearedOnly ? 'AND l.cleared_at IS NOT NULL' : ''} ORDER BY l.posted_at DESC, l.id DESC`,
        opts.sinceMs ?? 0
      )
      .toArray();
    if (opts.app) {
      const q = opts.app.toLowerCase();
      rows = rows.filter((r) => String(r.app).toLowerCase().includes(q) || String(r.pkg).toLowerCase().includes(q));
    }
    const entries = rows.slice(0, opts.limit ?? 500).map((r) => ({
      id: r.id, key: r.key, pkg: r.pkg ?? '', app: r.app ?? '', title: r.title ?? '', text: r.text ?? '', postedAt: r.posted_at,
      clearedAt: r.cleared_at ?? null, liveId: r.live_id ?? null,
    }));
    return { entries, total: rows.length };
  }

  /** Empties the notification log (all of it, or one app's), leaving the phone's current notifications alone. */
  clearLog(app?: string): number {
    const before = this.sql.exec<{ n: number }>('SELECT COUNT(*) AS n FROM note_log').one().n;
    if (app) {
      const q = `%${app.toLowerCase()}%`;
      this.sql.exec('DELETE FROM note_log WHERE LOWER(app) LIKE ? OR LOWER(pkg) LIKE ?', q, q);
    } else this.sql.exec('DELETE FROM note_log');
    return before - this.sql.exec<{ n: number }>('SELECT COUNT(*) AS n FROM note_log').one().n;
  }

  queue(kind: CommandKind, args: unknown): number {
    const row = this.sql.exec<{ id: number }>('INSERT INTO commands(kind, args, created_at) VALUES(?,?,?) RETURNING id', kind, JSON.stringify(args ?? {}), Date.now()).one();
    this.ctx.waitUntil(this.keepAlarm());
    this.nudge();
    return row.id;
  }

  // ---- Tether's own alarms ----

  private alarmChanges(): ({ id: string } & AlarmChange)[] {
    return this.sql
      .exec<{ id: string; change: string }>('SELECT id, change FROM alarm_changes ORDER BY n')
      .toArray()
      .map((r) => ({ id: r.id, ...(JSON.parse(r.change) as AlarmChange) }));
  }

  /** What the phone last said, and the changes it hasn't confirmed. phone is null for an app without own alarms. */
  alarms(): { phone: (Required<Omit<AlarmsIn, 'applied'>> & { at: number }) | null; waiting: ({ id: string } & AlarmChange)[] } {
    this.purge();
    return { phone: this.get('alarms'), waiting: this.alarmChanges() };
  }

  changeAlarms(changes: AlarmChange[]): string[] {
    const ids = changes.map((change) => {
      const id = crypto.randomUUID();
      this.sql.exec('INSERT INTO alarm_changes(id, change, created_at) VALUES(?,?,?)', id, JSON.stringify(change), Date.now());
      return id;
    });
    this.ctx.waitUntil(this.keepAlarm());
    this.nudge();
    return ids;
  }

  /** How many of these changes the phone hasn't confirmed. */
  alarmChangesLeft(ids: string[]): number {
    const waiting = new Set(this.alarmChanges().map((c) => c.id));
    return ids.filter((id) => waiting.has(id)).length;
  }

  // ---- the live link ----

  /** The phone's WebSocket (see handleLive). One at a time: a new one replaces the old. */
  async fetch(request: Request): Promise<Response> {
    if (request.headers.get('Upgrade')?.toLowerCase() !== 'websocket') return new Response('WebSocket only', { status: 426 });
    for (const old of this.ctx.getWebSockets('phone')) {
      try {
        old.close(1000, 'replaced');
      } catch {}
    }
    const pair = new WebSocketPair();
    this.ctx.acceptWebSocket(pair[1], ['phone']);
    // Answered by Cloudflare without waking this object, so a quiet link costs nothing.
    this.ctx.setWebSocketAutoResponse(new WebSocketRequestResponsePair('ping', 'pong'));
    this.put('liveSince', Date.now());
    // Anything already waiting goes now.
    const waiting = this.sql.exec<{ n: number }>('SELECT (SELECT COUNT(*) FROM commands WHERE done_at IS NULL) + (SELECT COUNT(*) FROM alarm_changes) AS n').one().n;
    if (waiting) pair[1].send('sync');
    return new Response(null, { status: 101, webSocket: pair[0] });
  }

  async webSocketMessage(ws: WebSocket, message: string | ArrayBuffer) {
    // The phone only says hello. Nothing it sends here is stored.
    if (message === 'hello') ws.send('ok');
  }

  async webSocketClose(ws: WebSocket, code: number) {
    try {
      ws.close(code === 1005 || code === 1006 ? 1000 : code, 'bye');
    } catch {}
  }

  private nudge() {
    for (const ws of this.ctx.getWebSockets('phone')) {
      try {
        ws.send('sync');
      } catch {}
    }
  }

  /** Whether the phone's live link is connected now. */
  liveNow(): boolean {
    return this.ctx.getWebSockets('phone').length > 0;
  }

  commands(limit = 20) {
    return this.sql
      .exec<any>('SELECT id, kind, args, created_at, sent_at, done_at, ok, error FROM commands ORDER BY id DESC LIMIT ?', limit)
      .toArray()
      .map((c) => ({ id: c.id, kind: c.kind as CommandKind, args: JSON.parse(c.args || '{}'), createdAt: c.created_at, sentAt: c.sent_at, doneAt: c.done_at, ok: c.ok == null ? null : !!c.ok, error: c.error }));
  }

  state() {
    return {
      device: this.get<DeviceIn & { at: number }>('device'),
      location: this.get<LocationIn>('location'),
      lastSync: this.get<number>('lastSync'),
      battery: this.sql.exec<{ t: number; level: number; charging: number }>('SELECT t, level, charging FROM battery ORDER BY t').toArray(),
      noteCount: this.sql.exec<{ n: number }>('SELECT COUNT(*) AS n FROM notes').one().n,
      logCount: this.sql.exec<{ n: number }>('SELECT COUNT(*) AS n FROM note_log').one().n,
      unseenShares: this.sql.exec<{ n: number }>('SELECT COUNT(*) AS n FROM shares WHERE seen = 0').one().n,
      newMissedCalls: this.sql.exec<{ n: number }>('SELECT COUNT(*) AS n FROM calls WHERE is_new = 1').one().n,
      pending: this.sql.exec<{ n: number }>('SELECT COUNT(*) AS n FROM commands WHERE done_at IS NULL').one().n,
      live: this.liveNow(),
      parked: this.get<LocationIn>('parked'),
    };
  }

  usage(days = 7): UsageDay[] {
    return this.sql
      .exec<any>('SELECT day, total_min, unlocks, apps, at FROM usage ORDER BY day DESC LIMIT ?', days)
      .toArray()
      .map((u) => ({ day: u.day as string, totalMin: u.total_min as number, unlocks: u.unlocks as number | null, apps: JSON.parse(u.apps || '[]') as { app: string; min: number }[], at: u.at as number }));
  }

  // ---- driving ----

  private openShift(): { id: number; start: number } | null {
    return this.sql.exec<{ id: number; start: number }>('SELECT id, start FROM shifts WHERE end_at IS NULL ORDER BY id DESC LIMIT 1').toArray()[0] ?? null;
  }

  /** The open shift, or else the newest finished one, or a given one. */
  shift(which: 'current' | 'last' | 'latest' = 'latest'): Shift | null {
    this.purge();
    const where = which === 'current' ? 'end_at IS NULL' : which === 'last' ? 'end_at IS NOT NULL' : '1=1';
    const r = this.sql.exec<any>(`SELECT id, start, end_at, source, recapped FROM shifts WHERE ${where} ORDER BY id DESC LIMIT 1`).toArray()[0];
    if (!r) return null;
    const count = this.sql.exec<{ n: number }>('SELECT COUNT(*) AS n FROM shift_notes WHERE shift_id = ?', r.id).one().n;
    return { id: r.id, start: r.start, end: r.end_at ?? null, source: r.source ?? '', recapped: !!r.recapped, count };
  }

  /** Driving hours per day, newest day first, for the last `days` days in the given time zone. */
  shiftLog(days: number, timeZone: string): ShiftDay[] {
    this.purge();
    const now = Date.now();
    const since = now - (days + 1) * 24 * 3600_000;
    const rows = this.sql
      .exec<any>('SELECT start, end_at, source FROM shift_log WHERE COALESCE(end_at, ?) >= ? ORDER BY start', now, since)
      .toArray();
    const dayOf = (ms: number) => new Intl.DateTimeFormat('en-CA', { timeZone, year: 'numeric', month: '2-digit', day: '2-digit' }).format(new Date(ms));
    const byDay = new Map<string, ShiftDay>();
    for (const r of rows) {
      const end = (r.end_at as number | null) ?? now;
      // A shift past midnight counts on the day it started.
      const day = dayOf(r.start);
      const d = byDay.get(day) ?? { day, minutes: 0, shifts: [] };
      d.minutes += Math.max(0, Math.round((end - r.start) / 60000));
      d.shifts.push({ start: r.start, end: r.end_at ?? null, source: r.source ?? '' });
      byDay.set(day, d);
    }
    const oldest = dayOf(now - (days - 1) * 24 * 3600_000);
    return [...byDay.values()].filter((d) => d.day >= oldest).sort((a, b) => (a.day < b.day ? 1 : -1));
  }

  shiftNotes(shiftId: number) {
    return this.sql
      .exec<any>('SELECT key, app, title, text, posted_at FROM shift_notes WHERE shift_id = ? ORDER BY posted_at', shiftId)
      .toArray()
      .map((r) => ({ key: r.key as string, app: r.app as string, title: (r.title ?? '') as string, text: (r.text ?? '') as string, postedAt: r.posted_at as number }));
  }

  markRecapped(shiftId: number) {
    this.sql.exec('UPDATE shifts SET recapped = 1 WHERE id = ?', shiftId);
  }

  // ---- shared from the phone's Share menu ----

  addShare(s: ShareIn): number {
    const now = Date.now();
    const row = this.sql
      .exec<{ id: number }>(
        'INSERT INTO shares(kind, text, subject, url, mime, data, from_app, at) VALUES(?,?,?,?,?,?,?,?) RETURNING id',
        s.kind, clip(s.text, 4000), clip(s.subject, 200), clip(s.url, 2000), clip(s.mime, 40), s.kind === 'image' ? String(s.data ?? '') : null,
        clip(s.fromApp, 100), Math.min(num(s.at) ?? now, now)
      )
      .one();
    this.purge(now);
    this.ctx.waitUntil(this.keepAlarm());
    return row.id;
  }

  shares(opts: { unseenOnly?: boolean } = {}): Share[] {
    this.purge();
    return this.sql
      .exec<any>(`SELECT id, kind, text, subject, url, mime, from_app, at, seen, LENGTH(data) AS b64 FROM shares ${opts.unseenOnly ? 'WHERE seen = 0' : ''} ORDER BY id DESC`)
      .toArray()
      .map((r) => ({
        id: r.id, kind: r.kind, text: r.text ?? '', subject: r.subject ?? '', url: r.url ?? '', mime: r.mime ?? '', fromApp: r.from_app ?? '',
        at: r.at, seen: !!r.seen, bytes: r.b64 ? Math.floor((r.b64 * 3) / 4) : 0,
      }));
  }

  /** One shared item with its picture data (base64), and marks it seen. */
  share(id: number): (Share & { data: string | null }) | null {
    this.purge();
    const r = this.sql.exec<any>('SELECT id, kind, text, subject, url, mime, data, from_app, at, seen FROM shares WHERE id = ?', id).toArray()[0];
    if (!r) return null;
    this.sql.exec('UPDATE shares SET seen = 1 WHERE id = ?', id);
    return {
      id: r.id, kind: r.kind, text: r.text ?? '', subject: r.subject ?? '', url: r.url ?? '', mime: r.mime ?? '', fromApp: r.from_app ?? '',
      at: r.at, seen: true, bytes: r.data ? Math.floor((String(r.data).length * 3) / 4) : 0, data: r.data ?? null,
    };
  }

  markSharesSeen(ids: number[]) {
    for (const id of ids) this.sql.exec('UPDATE shares SET seen = 1 WHERE id = ?', id);
  }

  clearShares(ids: number[] | 'all'): number {
    const before = this.sql.exec<{ n: number }>('SELECT COUNT(*) AS n FROM shares').one().n;
    if (ids === 'all') this.sql.exec('DELETE FROM shares');
    else for (const id of ids) this.sql.exec('DELETE FROM shares WHERE id = ?', id);
    return before - this.sql.exec<{ n: number }>('SELECT COUNT(*) AS n FROM shares').one().n;
  }

  // ---- media, calls, widget ----

  media() {
    return this.get<{ sessions: Required<MediaIn>[]; at: number }>('media');
  }

  calls(sinceMs = 0) {
    this.purge();
    return this.sql
      .exec<any>('SELECT name, number, at, is_new FROM calls WHERE at >= ? ORDER BY at DESC', sinceMs)
      .toArray()
      .map((c) => ({ name: (c.name ?? '') as string, number: (c.number ?? '') as string, at: c.at as number, isNew: !!c.is_new }));
  }

  setWidget(title: string, text: string): Widget {
    const w = { title: clip(title, 40), text: clip(text, 400), at: Date.now() };
    this.put('widget', w);
    return w;
  }

  widget() {
    return this.get<Widget>('widget');
  }

  parked() {
    return this.get<LocationIn>('parked');
  }

  // ---- the app's settings backup ----

  settings() {
    return this.get<{ settings: Record<string, unknown>; savedAt: number }>('settings');
  }

  saveSettings(settings: Record<string, unknown>): number {
    // The token never belongs in a backup, whatever the app sends.
    const clean = { ...settings };
    for (const k of Object.keys(clean)) if (/token|secret|password/i.test(k)) delete clean[k];
    const savedAt = Date.now();
    this.put('settings', { settings: clean, savedAt });
    return savedAt;
  }

  /** Wipes everything the phone ever sent, the settings backup and driving hours included. Used by forget_phone_data. */
  wipe() {
    for (const t of ['notes', 'commands', 'battery', 'usage', 'kv', 'shifts', 'shift_notes', 'shift_log', 'shares', 'calls', 'note_log', 'alarm_changes']) this.sql.exec(`DELETE FROM ${t}`);
  }
}
