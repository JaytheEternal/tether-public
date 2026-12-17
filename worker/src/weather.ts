// Weather for the phone's last location. Both sources are free and need no key or account:
// - Open-Meteo forecast API (free for non-commercial use, well under its 10,000 calls a day)
// - weather.gov active alerts (US National Weather Service; asks only for a User-Agent)
// Results are cached for 10 minutes per location, so repeated questions cost nothing.

const CODES: Record<number, string> = {
  0: 'clear', 1: 'mostly clear', 2: 'partly cloudy', 3: 'overcast', 45: 'fog', 48: 'freezing fog',
  51: 'light drizzle', 53: 'drizzle', 55: 'heavy drizzle', 56: 'freezing drizzle', 57: 'heavy freezing drizzle',
  61: 'light rain', 63: 'rain', 65: 'heavy rain', 66: 'freezing rain', 67: 'heavy freezing rain',
  71: 'light snow', 73: 'snow', 75: 'heavy snow', 77: 'snow grains', 80: 'light showers', 81: 'showers', 82: 'heavy showers',
  85: 'snow showers', 86: 'heavy snow showers', 95: 'thunderstorms', 96: 'thunderstorms with hail', 99: 'severe thunderstorms with hail',
};
export const sky = (code: number) => CODES[code] ?? `weather code ${code}`;

export class WeatherError extends Error {}

async function getJson(url: string, headers: Record<string, string> = {}): Promise<any> {
  const res = await fetch(url, { headers: { Accept: 'application/json', 'User-Agent': 'tether-mcp (personal weather lookup)', ...headers } });
  if (!res.ok) throw new WeatherError(`The weather service answered ${res.status}.`);
  return res.json();
}

export async function forecast(env: Env, lat: number, lon: number, days: number): Promise<any> {
  const base = env.WEATHER_BASE || 'https://api.open-meteo.com';
  const f = env.TEMP_UNIT === 'celsius' ? 'celsius' : 'fahrenheit';
  const q = new URLSearchParams({
    latitude: String(lat),
    longitude: String(lon),
    current: 'temperature_2m,apparent_temperature,relative_humidity_2m,precipitation,weather_code,wind_speed_10m,wind_gusts_10m',
    hourly: 'temperature_2m,precipitation_probability,weather_code',
    daily: 'weather_code,temperature_2m_max,temperature_2m_min,precipitation_probability_max,precipitation_sum,sunrise,sunset',
    temperature_unit: f,
    wind_speed_unit: f === 'fahrenheit' ? 'mph' : 'kmh',
    precipitation_unit: f === 'fahrenheit' ? 'inch' : 'mm',
    timezone: env.TIME_ZONE || 'America/New_York',
    forecast_days: String(Math.min(Math.max(days, 1), 7)),
  });
  const url = `${base}/v1/forecast?${q}`;
  const cache = caches.default;
  const hit = await cache.match(url);
  if (hit) return hit.json();
  const data = await getJson(url);
  await cache.put(url, new Response(JSON.stringify(data), { headers: { 'Cache-Control': 'max-age=600', 'Content-Type': 'application/json' } }));
  return data;
}

/** Active NWS alerts at a point. US only; anywhere else, or on any error, an empty list. */
export async function alerts(env: Env, lat: number, lon: number): Promise<{ event: string; headline: string; ends: string | null; severity: string }[]> {
  const base = env.NWS_BASE || 'https://api.weather.gov';
  try {
    const data = await getJson(`${base}/alerts/active?point=${lat},${lon}`, { Accept: 'application/geo+json' });
    return (data.features ?? []).slice(0, 5).map((f: any) => ({
      event: String(f.properties?.event ?? 'Alert'),
      headline: String(f.properties?.headline ?? ''),
      ends: f.properties?.ends ?? f.properties?.expires ?? null,
      severity: String(f.properties?.severity ?? ''),
    }));
  } catch {
    return [];
  }
}
