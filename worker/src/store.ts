// Everything the phone sends lives in one SQLite Durable Object. Kept small on purpose:
// - notifications: 48 hours at most, deleted as soon as they leave the phone's shade
// - location: the latest point only, no history
// - battery: one sample per sync for 24 hours (for drain trends)
// - screen time: today's top apps, plus 7 daily totals
// - commands: what Claude asked the phone to do, kept 24 hours
// - driving shifts: start and end, plus a copy of the notifications that came in during each one, 48 hours
// - shared items (links, text, pictures the user sends from a Share menu): 48 hours, 30 at most
// - missed calls: the phone's own list for the last 48 hours, replaced at every report
// - what's playing: the latest report only
// - the home screen widget's text: the latest only
import { DurableObject } from 'cloudflare:workers';

export const NOTE_KEEP_MS = 48 * 3600_000;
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
}

export interface DrivingIn {
  on: boolean;
  /** When this stretch of driving started (ms). */
  since?: number | null;
  /** When the last stretch ended (ms), sent once it's over. */
  endedAt?: number | null;
  /** uber (Uber Driver was online or open) or manual (the user or Claude turned it on). */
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
}

export type CommandKind = 'dismiss' | 'reply' | 'dnd' | 'alarm' | 'timer' | 'media' | 'driving';
export interface Command {
  id: number;
  kind: CommandKind;
  args: any;
  createdAt: number;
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
    this.sql.exec('DELETE FROM battery WHERE t < ?', now - BATTERY_KEEP_MS);
    this.sql.exec("DELETE FROM usage WHERE day NOT IN (SELECT day FROM usage ORDER BY day DESC LIMIT 7)");
    this.sql.exec('DELETE FROM shift_notes WHERE shift_id IN (SELECT id FROM shifts WHERE end_at IS NOT NULL AND end_at < ?)', now - SHIFT_KEEP_MS);
    this.sql.exec('DELETE FROM shifts WHERE end_at IS NOT NULL AND end_at < ?', now - SHIFT_KEEP_MS);
    // A shift still open after 48 hours keeps its newest 48 hours of notifications only.
    this.sql.exec('DELETE FROM shift_notes WHERE posted_at < ?', now - SHIFT_KEEP_MS);
    this.sql.exec('DELETE FROM shares WHERE at < ?', now - SHARE_KEEP_MS);
    this.sql.exec('DELETE FROM shares WHERE id NOT IN (SELECT id FROM shares ORDER BY id DESC LIMIT ?)', MAX_SHARES);
    this.sql.exec('DELETE FROM calls WHERE at < ?', now - 48 * 3600_000);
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
        'SELECT (SELECT COUNT(*) FROM notes) + (SELECT COUNT(*) FROM commands) + (SELECT COUNT(*) FROM battery) + (SELECT COUNT(*) FROM shares) + (SELECT COUNT(*) FROM shift_notes) + (SELECT COUNT(*) FROM calls) AS n'
      )
      .one().n;
    if (left > 0) await this.ctx.storage.setAlarm(Date.now() + 3600_000);
  }

  /** The phone's check-in: takes what it sends, gives back the commands waiting for it. */
  async sync(input: SyncIn): Promise<{ commands: Command[]; pollSeconds: number; widget: Widget | null }> {
    const now = Date.now();

    // Driving: a shift opens when the phone says driving started, and closes (below, after this
    // check-in's notifications are copied in) when it says driving stopped.
    const drive = input.device?.driving;
    let open = this.openShift();
    if (drive && drive.on && !open) {
      const start = Math.min(num(drive.since) ?? now, now);
      this.sql.exec('INSERT INTO shifts(start, source) VALUES(?, ?)', start, clip(drive.source || 'uber', 20));
      open = this.openShift();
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
        `INSERT INTO notes(key, pkg, app, title, text, posted_at, seen_at, conversation, can_reply) VALUES(?,?,?,?,?,?,?,?,?)
         ON CONFLICT(key) DO UPDATE SET app=excluded.app, title=excluded.title, text=excluded.text, posted_at=excluded.posted_at,
         seen_at=excluded.seen_at, conversation=excluded.conversation, can_reply=excluded.can_reply`,
        clip(n.key, 300), clip(n.pkg, 200), clip(n.app || n.pkg, 100), clip(n.title, 200), clip(n.text),
        num(n.postedAt) ?? now, now, n.conversation ? 1 : 0, n.canReply ? 1 : 0
      );
    }
    for (const key of (input.removed ?? []).slice(0, 500)) this.sql.exec('DELETE FROM notes WHERE key = ?', String(key));
    if (Array.isArray(input.activeKeys)) {
      const keep = new Set(input.activeKeys.map(String));
      for (const { key } of this.sql.exec<{ key: string }>('SELECT key FROM notes').toArray()) {
        if (!keep.has(key)) this.sql.exec('DELETE FROM notes WHERE key = ?', key);
      }
    }

    for (const r of input.results ?? []) {
      if (typeof r?.id !== 'number') continue;
      this.sql.exec('UPDATE commands SET done_at = ?, ok = ?, error = ? WHERE id = ? AND done_at IS NULL', now, r.ok ? 1 : 0, r.ok ? null : clip(r.error, 200), r.id);
    }

    if (drive && !drive.on && open) {
      this.sql.exec('UPDATE shifts SET end_at = ? WHERE id = ?', Math.max(open.start, Math.min(num(drive.endedAt) ?? now, now)), open.id);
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

    this.put('lastSync', now);
    this.purge(now);
    await this.keepAlarm();

    const pending = this.sql
      .exec<{ id: number; kind: CommandKind; args: string; created_at: number }>('SELECT id, kind, args, created_at FROM commands WHERE done_at IS NULL ORDER BY id')
      .toArray();
    if (pending.length) this.sql.exec('UPDATE commands SET sent_at = ? WHERE done_at IS NULL', now);
    return {
      commands: pending.map((c) => ({ id: c.id, kind: c.kind, args: JSON.parse(c.args || '{}'), createdAt: c.created_at })),
      // While commands wait or the screen is on, the phone checks back sooner (it decides about the screen).
      pollSeconds: pending.length ? 30 : 60,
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

  queue(kind: CommandKind, args: unknown): number {
    const row = this.sql.exec<{ id: number }>('INSERT INTO commands(kind, args, created_at) VALUES(?,?,?) RETURNING id', kind, JSON.stringify(args ?? {}), Date.now()).one();
    this.ctx.waitUntil(this.keepAlarm());
    return row.id;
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
      unseenShares: this.sql.exec<{ n: number }>('SELECT COUNT(*) AS n FROM shares WHERE seen = 0').one().n,
      newMissedCalls: this.sql.exec<{ n: number }>('SELECT COUNT(*) AS n FROM calls WHERE is_new = 1').one().n,
      pending: this.sql.exec<{ n: number }>('SELECT COUNT(*) AS n FROM commands WHERE done_at IS NULL').one().n,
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

  /** Wipes everything the phone ever sent. Used by the forget_phone_data tool. */
  wipe() {
    for (const t of ['notes', 'commands', 'battery', 'usage', 'kv', 'shifts', 'shift_notes', 'shares', 'calls']) this.sql.exec(`DELETE FROM ${t}`);
  }
}
