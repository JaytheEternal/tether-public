// Bindings, settings and secrets. `npm run cf-typegen` writes worker-configuration.d.ts from
// wrangler.jsonc; this file adds the secrets and test-only settings it doesn't list.
interface Env {
  OAUTH_KV: KVNamespace;
  PHONE: DurableObjectNamespace<import('./store').PhoneStore>;
  PUBLIC_URL: string;
  TIME_ZONE: string;
  TEMP_UNIT: string;
  /** At least 16 characters. Typed once on the consent page; changing it cuts off old connections. */
  CONNECT_PASSPHRASE: string;
  /** At least 32 characters. Only the phone app sends it; changing it cuts the phone off until re-pasted. */
  DEVICE_TOKEN: string;
  /** Local tests only: a fake Open-Meteo and weather.gov. Leave unset in production. */
  WEATHER_BASE?: string;
  NWS_BASE?: string;
}
