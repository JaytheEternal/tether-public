// End-to-end test: the whole Claude-style connection, the phone's check-ins and every tool, against `wrangler dev`
// and the fake weather server. Usage: npm run test:e2e   (starts both servers itself)
import assert from 'node:assert/strict';
import crypto from 'node:crypto';

const BASE = process.env.WORKER_URL || 'http://localhost:8787';
const FAKE = process.env.FAKE_WEATHER_URL || "http://127.0.0.1:8791";
const REDIRECT = 'https://claude.ai/api/mcp/auth_callback';
const PASS = 'correct-horse-battery-staple';

const b64url = (buf) => Buffer.from(buf).toString('base64url');
const cookieOf = (res) => (res.headers.getSetCookie?.() ?? []).map((c) => c.split(';')[0]).join('; ');
let step = 0;
const ok = (msg) => console.log(`  ✓ ${++step}. ${msg}`);

// 1. Unauthenticated MCP request is challenged, pointing at resource metadata.
let res = await fetch(`${BASE}/mcp`, { method: 'POST', headers: { 'Content-Type': 'application/json' }, body: '{}' });
assert.equal(res.status, 401);
const challenge = res.headers.get('www-authenticate') || '';
const prm = await (await fetch(challenge.match(/resource_metadata="([^"]+)"/)[1])).json();
assert.equal(prm.resource, `${BASE}/mcp`);
const asMeta = await (await fetch(`${prm.authorization_servers[0]}/.well-known/oauth-authorization-server`)).json();
ok('unauthenticated /mcp gets 401; discovery documents are served');

res = await fetch(asMeta.registration_endpoint, {
  method: 'POST',
  headers: { 'Content-Type': 'application/json' },
  body: JSON.stringify({ client_name: 'Claude', redirect_uris: [REDIRECT], token_endpoint_auth_method: 'none' }),
});
assert.equal(res.status, 201, await res.clone().text());
const client = await res.json();
ok('client registered');

async function consent() {
  const verifier = b64url(crypto.randomBytes(32));
  const authUrl = new URL(asMeta.authorization_endpoint);
  Object.entries({
    response_type: 'code', client_id: client.client_id, redirect_uri: REDIRECT,
    code_challenge: b64url(crypto.createHash('sha256').update(verifier).digest()), code_challenge_method: 'S256',
    state: 'claude-state-123', resource: prm.resource,
  }).forEach(([k, v]) => authUrl.searchParams.set(k, v));
  const r = await fetch(authUrl, { redirect: 'manual' });
  assert.equal(r.status, 200, await r.clone().text());
  const html = await r.text();
  return { html, verifier, handle: html.match(/name="handle" value="([^"]+)"/)[1], cookie: cookieOf(r), origin: authUrl.origin };
}
const post = (c, body) =>
  fetch(c.origin + '/authorize', {
    method: 'POST', redirect: 'manual',
    headers: { Cookie: c.cookie, 'Content-Type': 'application/x-www-form-urlencoded', Origin: c.origin },
    body: new URLSearchParams({ handle: c.handle, ...body }),
  });

// 2. Consent page asks for the passphrase; a wrong one is refused.
let c = await consent();
assert.match(c.html, /Allow Claude to reach your phone through Tether/);
assert.match(c.html, /type="password" name="passphrase"/);
res = await post(c, { decision: 'approve', passphrase: 'wrong-guess-wrong-guess' });
assert.equal(res.status, 403);
assert.match(await res.text(), /passphrase is wrong/);
ok('consent page asks for the passphrase and refuses a wrong one');

// 3. Right passphrase -> code -> tokens.
res = await post(c, { decision: 'approve', passphrase: PASS });
assert.equal(res.status, 302, await res.clone().text());
const back = new URL(res.headers.get('location'));
assert.equal(back.origin + back.pathname, REDIRECT);
assert.equal(back.searchParams.get('state'), 'claude-state-123');
res = await fetch(asMeta.token_endpoint, {
  method: 'POST',
  headers: { 'Content-Type': 'application/x-www-form-urlencoded' },
  body: new URLSearchParams({ grant_type: 'authorization_code', code: back.searchParams.get('code'), redirect_uri: REDIRECT, client_id: client.client_id, code_verifier: c.verifier, resource: prm.resource }),
});
assert.equal(res.status, 200, await res.clone().text());
const tokens = await res.json();
assert.ok(tokens.access_token && tokens.refresh_token);
ok('right passphrase returns a code to Claude, and tokens are issued');

// 4. Deny goes back to Claude with access_denied.
c = await consent();
res = await post(c, { decision: 'deny' });
assert.equal(new URL(res.headers.get('location')).searchParams.get('error'), 'access_denied');
ok('Deny returns access_denied');

// 5. MCP calls.
let id = 0;
async function mcp(method, params, token = tokens.access_token) {
  const r = await fetch(`${BASE}/mcp`, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json', Accept: 'application/json, text/event-stream', Authorization: `Bearer ${token}`, 'MCP-Protocol-Version': '2025-06-18' },
    body: JSON.stringify({ jsonrpc: '2.0', id: ++id, method, params }),
  });
  const text = await r.text();
  assert.equal(r.status, 200, text);
  const msg = JSON.parse(text);
  assert.ok(!msg.error, JSON.stringify(msg.error));
  return msg.result;
}
const call = async (name, args = {}) => {
  const r = await mcp('tools/call', { name, arguments: args });
  return { text: r.content.map((x) => x.text).join('\n'), isError: !!r.isError };
};

const DEVICE = 'test-device-token-0123456789abcdef0123';
const sync = (body, token = DEVICE) =>
  fetch(`${BASE}/device/sync`, { method: 'POST', headers: { 'Content-Type': 'application/json', Authorization: `Bearer ${token}` }, body: JSON.stringify(body) });

const init = await mcp('initialize', { protocolVersion: '2025-06-18', capabilities: {}, clientInfo: { name: 'e2e', version: '1' } });
assert.equal(init.serverInfo.name, 'tether');
const { tools } = await mcp('tools/list', {});
const TOOLS = ['clear_notifications', 'clear_shared', 'control_media', 'forget_phone_data', 'get_driving_status', 'get_location', 'get_missed_calls',
  'get_notifications', 'get_now_playing', 'get_phone_status', 'get_screen_time', 'get_shared', 'get_shift_recap', 'get_weather', 'list_shared',
  'reply_to_notification', 'set_alarm', 'set_do_not_disturb', 'set_driving_mode', 'set_timer', 'set_widget_text',
  'get_parked_location', 'get_shift_log', 'ring_phone', 'send_to_phone', 'set_lost_mode', 'set_ringer', 'set_stream_mode', 'set_volume',
  'get_notification_log', 'clear_notification_log', 'list_alarms', 'add_alarm', 'change_alarm', 'delete_alarm', 'stop_alarm'];
assert.deepEqual(tools.map((t) => t.name).sort(), [...TOOLS].sort());
ok(`${TOOLS.length} tools listed`);

let r = await call('get_notifications');
assert.match(r.text, /never checked in/);
ok('before the first check-in, tools say so');

// 6. The phone's door: wrong token refused, Claude's token refused, right one works.
res = await sync({}, 'wrong-token-wrong-token-wrong-token-xx');
assert.equal(res.status, 401);
res = await sync({}, tokens.access_token);
assert.equal(res.status, 401);
res = await fetch(`${BASE}/mcp`, { method: 'POST', headers: { 'Content-Type': 'application/json', Authorization: `Bearer ${DEVICE}` }, body: '{}' });
assert.equal(res.status, 401);
ok("the phone's token and Claude's token each open only their own door");

const now = Date.now();
res = await sync({
  device: { appVersion: '0.1.0', battery: 80, charging: false, dnd: 'off', nextAlarm: now + 8 * 3600000, listener: true, permissions: { notifications: true, location: true, usage: false } },
  location: { lat: 39.73915, lon: -104.98470, accuracyM: 1200, place: 'Capitol Hill, Denver', at: now },
  posted: [
    { key: 'k1', pkg: 'com.discord', app: 'Discord', title: 'Sam', text: 'dinner at 7?', postedAt: now - 60000, conversation: true, canReply: true },
    { key: 'k2', pkg: 'com.google.android.youtube', app: 'YouTube', title: 'New video', text: 'Patch notes 26.24', postedAt: now - 120000 },
    { key: 'k3', pkg: 'com.google.android.youtube', app: 'YouTube', title: 'Live now', text: 'A streamer is live', postedAt: now - 180000 },
    { key: 'k4', pkg: 'com.weather', app: 'Weather', title: 'Rain soon', text: '', postedAt: now - 30 * 3600000 },
  ],
  usage: { day: '2026-12-17', totalMin: 135, unlocks: 42, apps: [{ app: 'Discord', min: 50 }, { app: 'YouTube', min: 40 }] },
});
assert.equal(res.status, 200);
let reply = await res.json();
assert.deepEqual(reply.commands, []);
ok('first check-in stored');

r = await call('get_notifications');
assert.match(r.text, /3 notifications from 2 apps/);
assert.match(r.text, /## YouTube \(2\)/);
assert.match(r.text, /Sam: dinner at 7\? \(can reply\)/);
assert.doesNotMatch(r.text, /Rain soon/, '24 h window leaves out the 30 h old one');
r = await call('get_notifications', { hours: 48, app: 'weather' });
assert.match(r.text, /Rain soon/);
ok('get_notifications groups by app and honours the time window and app filter');

const idOf = (text, word) => Number(text.match(new RegExp(`\\[(\\d+)\\][^\\n]*${word}`))[1]);
r = await call('get_notifications', { hours: 48 });
const discordId = idOf(r.text, 'dinner');
const ytId = idOf(r.text, 'Patch notes');

r = await call('reply_to_notification', { id: ytId, text: 'hi' });
assert.ok(r.isError);
assert.match(r.text, /no Reply button/);
r = await call('reply_to_notification', { id: discordId, text: 'yes, see you then' });
assert.match(r.text, /Queued \(command \d+\): reply in Discord/);
r = await call('clear_notifications', { app: 'YouTube' });
assert.match(r.text, /clear 2 notifications from YouTube/);
await call('set_do_not_disturb', { mode: 'priority', minutes: 60 });
await call('set_alarm', { hour: 7, minute: 30, label: 'Work', days: ['mon', 'tue'] });
r = await call('set_timer', { minutes: 0, seconds: 0 });
assert.ok(r.isError);
await call('set_timer', { minutes: 10, label: 'Pizza' });
ok('replies need a Reply button; clears, replies, DND, alarm and timer queue');

res = await sync({ device: { battery: 70, charging: false } });
reply = await res.json();
assert.deepEqual(reply.commands.map((c) => c.kind), ['reply', 'dismiss', 'dnd', 'alarm', 'timer']);
assert.deepEqual(reply.commands[1].args.keys.sort(), ['k2', 'k3']);
assert.equal(reply.commands[0].args.key, 'k1');
assert.equal(reply.commands[2].args.minutes, 60);
assert.equal(reply.commands[4].args.seconds, 600);
assert.equal(reply.pollSeconds, 30);
ok('the phone receives the queued commands in order');

const [cReply, cDismiss, cDnd, cAlarm, cTimer] = reply.commands.map((c) => c.id);
res = await sync({
  removed: ['k2', 'k3'],
  results: [{ id: cReply, ok: true }, { id: cDismiss, ok: true }, { id: cDnd, ok: true }, { id: cAlarm, ok: false, error: 'clock app not found' }, { id: cTimer, ok: true }],
  device: { battery: 60, charging: false, dnd: 'priority' },
});
reply = await res.json();
assert.deepEqual(reply.commands, []);
r = await call('get_phone_status');
assert.match(r.text, /Battery: 60%, not charging/);
assert.match(r.text, /Do Not Disturb: priority/);
assert.match(r.text, /alarm \(.*\): failed: clock app not found/);
assert.match(r.text, /Not granted in Tether: usage|All Tether permissions/);
r = await call('get_notifications');
assert.doesNotMatch(r.text, /YouTube/);
ok('results come back; cleared notifications are deleted; status shows battery, DND and failures');

r = await call('get_notification_log', { hours: 48 });
assert.match(r.text, /4 notifications in the last 48 h/);
assert.match(r.text, /Patch notes 26\.24 \(cleared /, 'a swiped-away notification stays in the log');
assert.match(r.text, /dinner at 7\? \(still on phone, id \d+\)/);
r = await call('get_notification_log', { hours: 48, cleared_only: true });
assert.match(r.text, /2 cleared notifications/);
assert.doesNotMatch(r.text, /Discord/);
r = await call('get_notification_log', { hours: 2, app: 'weather' });
assert.match(r.text, /No notifications from "weather"/);
r = await call('get_notification_log', { hours: 2 });
assert.doesNotMatch(r.text, /Rain soon/, 'the time window applies');
ok('the notification log keeps swiped-away notifications, marks what is still on the phone, and filters');

res = await sync({ posted: [{ key: 'code1', pkg: 'com.google.android.apps.messaging', app: 'Messages', title: 'Acme', text: 'Your verification code is 482913', postedAt: Date.now() - 1000 }] });
r = await call('get_notification_log', { hours: 1, app: 'Messages' });
assert.match(r.text, /\[code hidden\]/);
assert.doesNotMatch(r.text, /482913/);
res = await sync({ removed: ['code1'] });
r = await call('clear_notification_log', { app: 'Messages' });
assert.match(r.text, /Deleted 1 log entry/);
ok('the log hides sign-in codes again, and clear_notification_log empties one app');

r = await call('get_location');
assert.match(r.text, /Near Capitol Hill, Denver/);
assert.match(r.text, /39\.74, -104\.98/, 'stored rounded to about 1 km');
r = await call('get_weather', { days: 3 });
assert.ok(!r.isError, r.text);
assert.match(r.text, /Now: light rain, 41°F \(feels like 37°F\)/);
assert.match(r.text, /ALERT: Wind Advisory/);
assert.match(r.text, /wind 8 mph, gusts 15 mph/, "mph, not Open-Meteo's mp/h");
assert.match(r.text, /high 48°, low 38°, rain chance 80%/);
ok('location is rough; weather and alerts come from the free sources');

r = await call('get_screen_time');
assert.match(r.text, /2026-12-17: 2 h 15 min on screen, 42 unlocks/);
assert.match(r.text, /- Discord: 50 min/);
ok('screen time');

// ---- driving mode and the shift recap ----
r = await call('get_driving_status');
assert.match(r.text, /Driving now: no/);
const shiftStart = Date.now() - 20000; // after the Discord note held since the first check-in
res = await sync({
  device: { driving: { on: true, since: shiftStart, source: 'uber', mode: 'auto' } },
  posted: [{ key: 'd1', pkg: 'com.discord', app: 'Discord', title: 'Sam', text: 'call me when you can', postedAt: Date.now() - 10000 }],
});
assert.equal(res.status, 200);
r = await call('get_driving_status');
assert.match(r.text, /Driving now: yes/);
assert.match(r.text, /1 notification so far/);
r = await call('get_notifications');
assert.match(r.text, /The user is driving \(because Uber Driver is online or open/);
res = await sync({ posted: [{ key: 'd2', pkg: 'com.google.android.youtube', app: 'YouTube', title: 'Live now', text: 'A friend is live', postedAt: Date.now() - 5000 }], removed: ['d1'] });
res = await sync({ device: { driving: { on: false, endedAt: Date.now(), source: 'uber', mode: 'auto' } } });
r = await call('get_phone_status');
assert.match(r.text, /driving shift ended at .* get_shift_recap lists the 2 notifications/);
r = await call('get_shift_recap');
assert.match(r.text, /2 notifications from 2 apps/);
assert.match(r.text, /Sam: call me when you can/, 'a notification cleared on the phone still counts in the recap');
r = await call('get_phone_status');
assert.doesNotMatch(r.text, /shift ended/, 'once read, the recap stops being announced');
ok('driving mode opens and closes a shift; the recap keeps what came in during it');

// ---- media, driving and widget commands ----
await call('control_media', { action: 'next', app: 'YouTube' });
await call('set_driving_mode', { mode: 'on' });
r = await call('set_widget_text', { text: 'Next: Safe Haven interview at 2 PM', title: 'Today' });
assert.match(r.text, /Today: Next: Safe Haven/);
res = await sync({ media: [{ app: 'YouTube', pkg: 'com.google.android.youtube', title: 'Patch notes 26.24', artist: 'Riot Games', state: 'playing', positionMs: 65000, durationMs: 600000 }] });
reply = await res.json();
assert.deepEqual(reply.commands.map((c) => [c.kind, c.args]), [['media', { action: 'next', app: 'YouTube' }], ['driving', { mode: 'on' }]]);
assert.equal(reply.widget.text, 'Next: Safe Haven interview at 2 PM');
assert.equal(reply.widget.title, 'Today');
await sync({ results: reply.commands.map((c) => ({ id: c.id, ok: true })) });
r = await call('get_now_playing');
assert.match(r.text, /YouTube: playing, Patch notes 26\.24 by Riot Games \(1:05 of 10:00\)/);
await sync({ media: [] });
r = await call('get_now_playing');
assert.match(r.text, /Nothing is playing/);
r = await call('get_phone_status');
assert.match(r.text, /widget shows .*Today: Next: Safe Haven/);
ok('media, driving and widget reach the phone; now playing is reported');

// ---- missed calls ----
await sync({ calls: [{ name: 'Mom', number: '+17045550100', at: Date.now() - 3600000, isNew: true }, { number: '+19805550199', at: Date.now() - 30 * 3600000 }] });
r = await call('get_missed_calls');
assert.match(r.text, /1 missed call in the last 24 h/);
assert.match(r.text, /Mom \(\+17045550100\) \(not looked at yet\)/);
r = await call('get_missed_calls', { hours: 48 });
assert.match(r.text, /\+19805550199/);
await sync({ calls: [] });
r = await call('get_missed_calls', { hours: 48 });
assert.match(r.text, /No missed calls/);
ok('missed calls: the newest list replaces the last');

// ---- Share to Claude ----
const share = (body, token = DEVICE) =>
  fetch(`${BASE}/device/share`, { method: 'POST', headers: { 'Content-Type': 'application/json', Authorization: `Bearer ${token}` }, body: JSON.stringify(body) });
res = await share({ kind: 'link', url: 'https://example.com/article' }, 'wrong-token-wrong-token-wrong-token-xx');
assert.equal(res.status, 401);
res = await share({ kind: 'link', url: 'https://example.com/article', text: 'Look at this', fromApp: 'Chrome' });
assert.equal(res.status, 200);
const PNG = 'iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mP8z8BQDwAEhQGAhKmMIQAAAABJRU5ErkJggg==';
res = await share({ kind: 'image', mime: 'image/png', data: PNG, fromApp: 'Gallery' });
const { id: picId } = await res.json();
res = await share({ kind: 'image', mime: 'image/png', data: 'not base64 !!' });
assert.equal(res.status, 413);
res = await share({ kind: 'text', text: '   ' });
assert.equal(res.status, 400);
r = await call('get_phone_status');
assert.match(r.text, /shared 2 new items/);
r = await call('list_shared');
assert.match(r.text, /from Chrome \(new\): link: https:\/\/example\.com\/article \(Look at this\)/);
assert.match(r.text, /from Gallery \(new\): picture/);
let raw = await mcp('tools/call', { name: 'get_shared', arguments: { id: picId } });
assert.equal(raw.content[1].type, 'image');
assert.equal(raw.content[1].data, PNG);
r = await call('list_shared', { onlyNew: true });
assert.match(r.text, /Nothing new/);
r = await call('clear_shared', { all: true });
assert.match(r.text, /Deleted 2 shared items/);
ok('Share to Claude: links and pictures arrive, a picture comes back as an image, and they clear');


// ---- 1.0: driving hours, parking, find my phone, sound, send to phone, live link, settings backup ----
r = await call('get_shift_log', { days: 7 });
assert.match(r.text, /Driving in the last 7 days: .* over 1 day/);
assert.match(r.text, /- \w{3}, \w{3} \d+: /);
ok('get_shift_log sums the driving hours by day');

r = await call('get_parked_location');
assert.match(r.text, /No parking spot saved yet/);
res = await sync({ parked: { lat: 39.739236, lon: -104.990251, accuracyM: 8, at: Date.now() - 1000 } });
assert.equal(res.status, 200);
r = await call('get_parked_location');
assert.match(r.text, /Parked at 39\.73924, -104\.99025 \(within about 8 m\)/, 'kept precise, unlike location');
assert.match(r.text, /google\.com\/maps\/search\/\?api=1&query=39\.73924,-104\.99025/);
ok('the parking spot is kept precise, with a map link');

// The live link: a WebSocket that gets "sync" when a command is queued.
res = await fetch(`${BASE}/device/live`, { headers: { Authorization: `Bearer ${DEVICE}` } });
assert.equal(res.status, 426, 'not a WebSocket');
const live = new WebSocket(`${BASE.replace(/^http/, 'ws')}/device/live`, { headers: { Authorization: `Bearer ${DEVICE}` } });
const got = [];
live.addEventListener('message', (e) => got.push(String(e.data)));
await new Promise((resolve, reject) => { live.addEventListener('open', resolve); live.addEventListener('error', reject); });
live.send('ping');
await new Promise((resolve) => setTimeout(resolve, 300));
assert.ok(got.includes('pong'), 'ping is answered');
r = await call('get_phone_status');
assert.match(r.text, /Live link \(instant commands\): connected/);
r = await call('ring_phone', { seconds: 45 });
assert.match(r.text, /ring for 45 s\. The live link is connected/);
await new Promise((resolve) => setTimeout(resolve, 300));
assert.ok(got.includes('sync'), 'queuing a command nudges the phone');
const bad = new WebSocket(`${BASE.replace(/^http/, 'ws')}/device/live`, { headers: { Authorization: 'Bearer nope' } });
await new Promise((resolve) => { bad.addEventListener('error', resolve); bad.addEventListener('close', resolve); });
assert.notEqual(bad.readyState, WebSocket.OPEN);
ok('the live link answers pings, nudges the phone when a command is queued, and needs the token');

await call('set_lost_mode', { on: true });
await call('set_ringer', { mode: 'vibrate' });
r = await call('set_volume', {});
assert.ok(r.isError);
await call('set_volume', { media: 40, alarm: 100 });
await call('set_stream_mode', { on: true, minutes: 120 });
r = await call('send_to_phone', { title: 'Bad', url: 'javascript:alert(1)' });
assert.ok(r.isError, 'only http(s) links');
r = await call('send_to_phone', { title: 'Both', url: 'https://a.example', address: '1 Main St' });
assert.ok(r.isError);
await call('send_to_phone', { title: 'Pickup', text: 'Rider at the side door', address: '1701 Wynkoop St, Denver' });
res = await sync({});
reply = await res.json();
const kinds = reply.commands.map((c) => c.kind);
for (const k of ['ring', 'lost', 'ringer', 'volume', 'stream', 'notify']) assert.ok(kinds.includes(k), k);
assert.deepEqual(reply.commands.find((c) => c.kind === 'volume').args, { media: 40, alarm: 100 });
assert.equal(reply.commands.find((c) => c.kind === 'stream').args.minutes, 120);
assert.equal(reply.commands.find((c) => c.kind === 'notify').args.address, '1701 Wynkoop St, Denver');
res = await sync({
  results: reply.commands.map((c) => ({ id: c.id, ok: true })),
  device: {
    live: true, ringer: 'vibrate', volumes: { media: 40, alarm: 100 }, lost: { on: true, since: Date.now() }, stream: { on: true, until: Date.now() + 7200_000 },
    wake: { mode: 'charging', listening: true, heardAt: Date.now() - 60000, ready: true }, preShift: { at: Date.now(), problems: ['battery 18% and not charging'] },
  },
});
r = await call('get_phone_status');
assert.match(r.text, /Ringer: vibrate; volumes media 40%, alarm 100%/);
assert.match(r.text, /Lost mode is on/);
assert.match(r.text, /heard "Hey Claude" at/);
assert.match(r.text, /Stream mode is on: the phone is silenced until/);
assert.match(r.text, /When driving started, the phone found: battery 18% and not charging/);
assert.match(r.text, /"Hey Claude" wake word: while charging, listening now/);
live.close();
ok('find my phone, lost mode, ringer, volume, stream mode and send to phone queue; the phone reports them back');

const settingsUrl = `${BASE}/device/settings`;
res = await fetch(settingsUrl, { headers: { Authorization: `Bearer ${DEVICE}` } });
assert.equal(res.status, 404);
res = await fetch(settingsUrl, { method: 'POST', headers: { Authorization: `Bearer ${DEVICE}`, 'Content-Type': 'application/json' }, body: JSON.stringify({ version: 1, apps: { 'com.discord': true }, token: 'must-not-be-kept' }) });
assert.equal(res.status, 200);
res = await fetch(settingsUrl, { headers: { Authorization: 'Bearer wrong' } });
assert.equal(res.status, 401);
res = await fetch(settingsUrl, { headers: { Authorization: `Bearer ${DEVICE}` } });
const saved = await res.json();
assert.deepEqual(saved.settings, { version: 1, apps: { 'com.discord': true } }, 'the token is never kept in a backup');
ok('settings backup saves and restores with the device token, without the token itself');

res = await sync({ activeKeys: [] });
r = await call('get_notifications', { hours: 48 });
assert.match(r.text, /No notifications/);
r = await call('get_notification_log', { hours: 48, app: 'Discord' });
assert.match(r.text, /dinner at 7\? \(cleared /);
ok('a full key list from the phone drops anything it no longer shows, and the log marks it cleared');

// Tether's own alarms: an app without them gets nothing queued; a newer one gets each change until it confirms it.
r = await call('add_alarm', { hour: 7 });
assert.ok(r.isError && /1\.1\.0/.test(r.text));
const own = { list: [], applied: [], events: [], ringing: null, zone: 'America/New_York', exact: true, fullScreen: true, notifications: true, silenced: false };
await sync({ alarms: own });
r = await call('add_alarm', { hour: 7, minute: 30, label: 'Work', days: ['mon', 'fri'] });
assert.match(r.text, /NOT ON THE PHONE YET/);
let change = (await (await sync({ alarms: own })).json()).alarmChanges;
assert.equal(change.length, 1);
assert.equal(change[0].op, 'put');
assert.deepEqual(change[0].alarm.days, [1, 5]);
own.list = [{ ...change[0].alarm, nextAt: Date.now() + 3600_000 }];
own.applied = [change[0].id];
assert.deepEqual((await (await sync({ alarms: own })).json()).alarmChanges, []);
r = await call('add_alarm', { hour: 7, minute: 30, days: ['fri'] });
assert.ok(r.isError && /already an alarm/.test(r.text));
r = await call('list_alarms');
assert.match(r.text, /7:30 AM, Mon, Fri, "Work"/);
assert.doesNotMatch(r.text, /NOT ON THE PHONE/);
r = await call('stop_alarm');
assert.ok(r.isError && /no Tether alarm is ringing/.test(r.text));
r = await call('delete_alarm', { ids: [own.list[0].id] });
change = (await (await sync({ alarms: own })).json()).alarmChanges;
assert.deepEqual([change[0].op, change[0].alarmId], ['delete', own.list[0].id]);
own.applied.push(change[0].id);
own.list = [];
await sync({ alarms: own });
r = await call('list_alarms');
assert.match(r.text, /No Tether alarms are set/);
ok("Tether's own alarms: added, listed, no duplicates, deleted, each confirmed by the phone");

r = await call('forget_phone_data');
assert.match(r.text, /Deleted everything/);
r = await call('get_location');
assert.match(r.text, /No location yet/);
r = await call('get_shift_recap');
assert.match(r.text, /No driving shift/);
r = await call('get_shift_log');
assert.match(r.text, /No driving/);
r = await call('get_parked_location');
assert.match(r.text, /No parking spot/);
r = await call('get_notification_log', { hours: 48 });
assert.match(r.text, /No notifications in the log/);
ok('forget_phone_data wipes it all');

console.log(`\nAll ${step} checks passed.`);
