// Tether: the connector between your Android phone and Claude, on one Cloudflare Worker.
//
// Two doors, each with its own lock:
// - /mcp is Claude's. The first time, Claude is sent through this Worker's own OAuth sign-in, where the
//   lock is a passphrase only you know (CONNECT_PASSPHRASE), typed once on the consent page. Changing the
//   secret cuts off every connection made with the old one.
// - /device/* is the phone's: sync (check-ins), share (the Share menu), live (a WebSocket that only says "check in
//   now", so commands reach the phone in seconds) and settings (the app's settings backup). The Tether app sends
//   DEVICE_TOKEN as a bearer token on every one of them.
//   Claude's tokens don't open it, and the phone's token doesn't open /mcp.
import {
  AuthorizationError,
  CimdFetchError,
  OAuthProvider,
  type ConsentDescription,
  type OAuthHelpers,
} from '@cloudflare/workers-oauth-provider';
import { handleMcp } from './mcp';
import { MAX_IMAGE_B64, MAX_SETTINGS_BYTES, PHONE_ID, type ShareIn, type SyncIn } from './store';
export { PhoneStore } from './store';

type EnvWithHelpers = Env & { OAUTH_PROVIDER: OAuthHelpers };
interface TetherProps {
  owner: 'jay';
  /** First 16 hex of the passphrase's hash when this grant was made. */
  lock: string;
}

const escape = (value: string) => value.replace(/[&<>"']/g, (c) => `&#${c.charCodeAt(0)};`);
const enc = new TextEncoder();

async function sha256(text: string): Promise<ArrayBuffer> {
  return crypto.subtle.digest('SHA-256', enc.encode(text));
}
const hex = (buf: ArrayBuffer) => [...new Uint8Array(buf)].map((b) => b.toString(16).padStart(2, '0')).join('');
const lockOf = async (env: Env) => hex(await sha256('tether-lock:' + env.CONNECT_PASSPHRASE)).slice(0, 16);

/** Compares hashes in constant time, so timing says nothing about the passphrase. */
async function passphraseMatches(env: Env, typed: string): Promise<boolean> {
  const [a, b] = await Promise.all([sha256(typed), sha256(env.CONNECT_PASSPHRASE)]);
  return (crypto.subtle as any).timingSafeEqual(a, b);
}

// At most 10 wrong passphrases an hour, for everyone together.
const MAX_FAILS = 10;
const failKey = () => `gate:fails:${Math.floor(Date.now() / 3600000)}`;
const failCount = async (env: Env) => Number((await env.OAUTH_KV.get(failKey())) ?? 0);
const addFail = async (env: Env) => env.OAUTH_KV.put(failKey(), String((await failCount(env)) + 1), { expirationTtl: 7200 });

function page(title: string, body: string, status = 200, headers = new Headers()): Response {
  headers.set('Content-Type', 'text/html; charset=utf-8');
  const html = `<!doctype html><html><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">
<title>${escape(title)}</title>
<style>body{font-family:system-ui,sans-serif;max-width:32rem;margin:3rem auto;padding:0 1rem;line-height:1.5;color:#111}
input{font-size:1rem;padding:.5rem;width:100%;box-sizing:border-box;margin:.25rem 0 1rem}
button{font-size:1rem;padding:.6rem 1.2rem;border-radius:2rem;border:0;cursor:pointer;margin-right:.5rem}
.allow{background:#1d3b2a;color:#fff}.deny{background:#eee}.warn{background:#fff4d6;padding:.5rem .75rem;border-radius:.5rem}</style>
</head><body>${body}</body></html>`;
  return new Response(html, { status, headers });
}

function consentPage(details: ConsentDescription, handle: string, headers: Headers, error = ''): Response {
  const name = escape(details.clientName || 'An app');
  const origin = details.clientDomain
    ? `Published by <strong>${escape(details.clientDomain)}</strong>.`
    : 'This app registered itself, so its name is not verified.';
  return page(
    'Connect Tether',
    `<h1>Allow ${name} to reach your phone through Tether?</h1>
<p>${origin} Access will be sent to <strong>${escape(details.redirectHost)}</strong>.</p>
${details.redirectIsLoopback ? '<p class="warn">This sends access to an app on your computer. Continue only if you just started connecting from it.</p>' : ''}
<p>It will be able to read the notifications Tether passes on, your rough location and where you last parked, battery, screen time, missed calls, what's playing, whether you're driving and your driving hours, and what you share to Tether, and get weather. It can clear notifications, send replies you approve, set Do Not Disturb, the ringer, volume, alarms and timers, list, change, stop and delete the alarms made in Tether, ring your phone loudly to find it, turn on lost mode, send links and notes to your phone, press play, pause and skip, turn driving and stream mode on or off, and write on the home screen widget. Which apps it sees is set only in the Tether app on your phone.</p>
${error ? `<p class="warn">${error}</p>` : ''}
<form method="post">
<input type="hidden" name="handle" value="${escape(handle)}">
<input type="hidden" name="username" value="tether" autocomplete="username">
<label for="pass">Connector passphrase</label>
<input id="pass" type="password" name="passphrase" autocomplete="current-password">
<button class="allow" name="decision" value="approve">Allow</button>
<button class="deny" name="decision" value="deny">Deny</button>
</form>`,
    200,
    headers
  );
}

function errorPage(message: string, status = 400): Response {
  return page('Something went wrong', `<h1>Couldn't connect</h1><p>${message}</p><p>Go back to Claude and try connecting again.</p>`, status);
}

const publicOrigin = (request: Request, env: Env) => (env.PUBLIC_URL || new URL(request.url).origin).replace(/\/+$/, '');

// The authorization server's own route: /authorize.
const defaultHandler: ExportedHandler<EnvWithHelpers> = {
  async fetch(request, env) {
    const url = new URL(request.url);
    const oauth = env.OAUTH_PROVIDER;
    const origin = publicOrigin(request, env);

    try {
      if (url.pathname === '/authorize' && request.method === 'GET') {
        const authRequest = await oauth.parseAuthRequest(request);
        const details = await oauth.describeConsent(authRequest);
        const consent = await oauth.beginConsent(authRequest);
        return consentPage(details, consent.handle, consent.headers);
      }

      if (url.pathname === '/authorize' && request.method === 'POST') {
        const form = await request.formData();
        const handle = String(form.get('handle') ?? '');
        if (form.get('decision') !== 'approve') {
          const denied = await oauth.denyConsent(request, handle);
          return new Response(null, { status: 302, headers: denied.headers });
        }
        if ((await failCount(env)) >= MAX_FAILS) return errorPage('Too many wrong passphrases in the last hour. Wait an hour and try again.', 429);
        if (!(await passphraseMatches(env, String(form.get('passphrase') ?? '')))) {
          await addFail(env);
          return errorPage('That passphrase is wrong.', 403);
        }
        const approved = await oauth.approveConsent(request, handle);
        const props: TetherProps = { owner: 'jay', lock: await lockOf(env) };
        const { redirectTo } = await oauth.completeAuthorization({
          request: approved.request,
          userId: 'jay',
          metadata: { label: 'Tether' },
          scope: approved.request.scope,
          props,
        });
        approved.headers.set('Location', redirectTo);
        return new Response(null, { status: 302, headers: approved.headers });
      }
    } catch (error) {
      if (error instanceof AuthorizationError && error.redirectTo) return Response.redirect(error.redirectTo, 302);
      if (error instanceof AuthorizationError) return errorPage(escape(error.description));
      if (error instanceof CimdFetchError) return errorPage('This app could not be verified.');
      throw error;
    }

    if (url.pathname === '/') {
      return page('Tether', `<h1>Tether is running</h1><p>Add <code>${escape(origin)}/mcp</code> in Claude as a custom connector.</p>`);
    }
    return new Response('Not found', { status: 404 });
  },
};

// The MCP endpoint. Only reached with a valid token. Checked on every call: a grant made with an
// old passphrase stops working as soon as the secret changes.
const apiHandler: ExportedHandler<Env, unknown, unknown, TetherProps> = {
  async fetch(request, env, ctx) {
    if (ctx.props?.owner !== 'jay' || ctx.props.lock !== (await lockOf(env))) return new Response('Forbidden', { status: 403 });
    return handleMcp(request, env);
  },
};

// ---- The phone's door ----

const MAX_DEVICE_FAILS = 20;
const deviceFailKey = () => `device:fails:${Math.floor(Date.now() / 3600000)}`;
const json = (data: unknown, status = 200) => new Response(JSON.stringify(data), { status, headers: { 'Content-Type': 'application/json', 'Cache-Control': 'no-store' } });

async function tokenMatches(env: Env, header: string | null): Promise<boolean> {
  const typed = (header ?? '').replace(/^Bearer\s+/i, '');
  const [a, b] = await Promise.all([sha256('device:' + typed), sha256('device:' + env.DEVICE_TOKEN)]);
  return (crypto.subtle as any).timingSafeEqual(a, b);
}

/** Checks the phone's token. Returns null when it's right, or the Response to send back. */
async function deviceAuth(request: Request, env: Env): Promise<Response | null> {
  const fails = Number((await env.OAUTH_KV.get(deviceFailKey())) ?? 0);
  if (fails >= MAX_DEVICE_FAILS) return json({ error: 'Too many wrong tokens this hour.' }, 429);
  if (!(await tokenMatches(env, request.headers.get('Authorization')))) {
    await env.OAUTH_KV.put(deviceFailKey(), String(fails + 1), { expirationTtl: 7200 });
    return json({ error: 'Wrong device token.' }, 401);
  }
  return null;
}

/** Checks the phone's token and reads its JSON body. Returns the body, or the Response to send back. */
async function deviceBody<T>(request: Request, env: Env, maxBytes: number): Promise<T | Response> {
  if (request.method !== 'POST') return json({ error: 'POST only' }, 405);
  const denied = await deviceAuth(request, env);
  if (denied) return denied;
  const length = Number(request.headers.get('Content-Length') ?? 0);
  if (length > maxBytes) return json({ error: 'Too large.' }, 413);
  try {
    const text = await request.text();
    if (text.length > maxBytes) return json({ error: 'Too large.' }, 413);
    return JSON.parse(text || '{}') as T;
  } catch {
    return json({ error: 'Not JSON.' }, 400);
  }
}

async function handleDevice(request: Request, env: Env): Promise<Response> {
  const body = await deviceBody<SyncIn>(request, env, 512 * 1024);
  if (body instanceof Response) return body;
  // Nothing from the body is ever logged.
  const store = env.PHONE.get(env.PHONE.idFromName(PHONE_ID));
  return json(await store.sync(body));
}

/** Something the user sent from a Share menu: a link, text or one picture (already shrunk on the phone). */
async function handleShare(request: Request, env: Env): Promise<Response> {
  const body = await deviceBody<ShareIn>(request, env, MAX_IMAGE_B64 + 64 * 1024);
  if (body instanceof Response) return body;
  if (!body || !['text', 'link', 'image'].includes(body.kind)) return json({ error: 'kind must be text, link or image.' }, 400);
  if (body.kind === 'image') {
    if (typeof body.data !== 'string' || !body.data || body.data.length > MAX_IMAGE_B64 || !/^[A-Za-z0-9+/]+=*$/.test(body.data)) {
      return json({ error: 'The picture is missing or too large.' }, 413);
    }
    if (!['image/jpeg', 'image/png', 'image/webp'].includes(String(body.mime))) return json({ error: 'Pictures must be JPEG, PNG or WebP.' }, 400);
  } else if (!String(body.text ?? '').trim() && !String(body.url ?? '').trim()) {
    return json({ error: 'Nothing to share.' }, 400);
  }
  if (body.url && !/^https?:\/\//i.test(String(body.url))) body.url = '';
  const store = env.PHONE.get(env.PHONE.idFromName(PHONE_ID));
  return json({ id: await store.addShare(body) });
}

/**
 * The live link: a WebSocket the phone keeps open from its foreground service. It carries no data, only a
 * "sync" nudge when a command is queued, so commands still travel (and are acknowledged) through /device/sync.
 * The Durable Object hibernates between nudges, and answers the phone's "ping" without waking.
 */
async function handleLive(request: Request, env: Env): Promise<Response> {
  if (request.headers.get('Upgrade')?.toLowerCase() !== 'websocket') return json({ error: 'WebSocket only.' }, 426);
  const denied = await deviceAuth(request, env);
  if (denied) return denied;
  const store = env.PHONE.get(env.PHONE.idFromName(PHONE_ID));
  return store.fetch(new Request('https://phone/live', { headers: request.headers }));
}

/** The Tether app's settings backup (which apps are on, driving and wake word settings), never the token. */
async function handleSettings(request: Request, env: Env): Promise<Response> {
  const store = env.PHONE.get(env.PHONE.idFromName(PHONE_ID));
  if (request.method === 'GET') {
    const denied = await deviceAuth(request, env);
    if (denied) return denied;
    const saved = await store.settings();
    return saved ? json(saved) : json({ error: 'No settings saved yet.' }, 404);
  }
  const body = await deviceBody<Record<string, unknown>>(request, env, MAX_SETTINGS_BYTES);
  if (body instanceof Response) return body;
  if (!body || typeof body !== 'object' || Array.isArray(body)) return json({ error: 'Settings must be a JSON object.' }, 400);
  return json({ savedAt: await store.saveSettings(body) });
}

function makeProvider(origin: string) {
  return new OAuthProvider<Env>({
    apiRoute: '/mcp',
    apiHandler: apiHandler as any,
    defaultHandler: defaultHandler as any,
    authorizeEndpoint: '/authorize',
    tokenEndpoint: '/token',
    clientRegistrationEndpoint: '/register',
    clientIdMetadataDocumentEnabled: true,
    scopesSupported: ['tether', 'offline_access'],
    refreshTokenTTL: 90 * 24 * 3600,
    resourceMetadata: {
      resource: `${origin}/mcp`,
      authorization_servers: [origin],
      resource_name: 'Tether (phone)',
    },
  });
}

const providers = new Map<string, OAuthProvider<Env>>();

export default {
  fetch(request: Request, env: Env, ctx: ExecutionContext): Promise<Response> {
    const missing = ['CONNECT_PASSPHRASE', 'DEVICE_TOKEN'].filter((k) => !(env as any)[k]);
    if (missing.length) {
      return Promise.resolve(new Response(`Setup is not finished: add the ${missing.join(', ')} secret(s) in Cloudflare.`, { status: 500 }));
    }
    if (env.CONNECT_PASSPHRASE.length < 16 || env.DEVICE_TOKEN.length < 32 || env.CONNECT_PASSPHRASE === env.DEVICE_TOKEN) {
      return Promise.resolve(
        new Response('Setup is not finished: CONNECT_PASSPHRASE needs 16+ characters, DEVICE_TOKEN 32+, and they must differ.', { status: 500 })
      );
    }
    const path = new URL(request.url).pathname;
    if (path === '/device/sync') return handleDevice(request, env);
    if (path === '/device/share') return handleShare(request, env);
    if (path === '/device/live') return handleLive(request, env);
    if (path === '/device/settings') return handleSettings(request, env);
    const origin = publicOrigin(request, env);
    let provider = providers.get(origin);
    if (!provider) providers.set(origin, (provider = makeProvider(origin)));
    return provider.fetch(request, env, ctx);
  },
} satisfies ExportedHandler<Env>;
