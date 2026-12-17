// A stand-in for Open-Meteo and weather.gov, for local end-to-end tests only.
import http from 'node:http';

const PORT = Number(process.env.FAKE_WEATHER_PORT || 8791);
const day = (i) => new Date(Date.now() + i * 86400000).toISOString().slice(0, 10);
const hours = Array.from({ length: 72 }, (_, i) => `${day(Math.floor(i / 24))}T${String(i % 24).padStart(2, '0')}:00`);

http
  .createServer((req, res) => {
    const url = new URL(req.url, `http://localhost:${PORT}`);
    res.setHeader('Content-Type', 'application/json');
    if (url.pathname === '/v1/forecast') {
      if (!url.searchParams.get('latitude') || url.searchParams.get('temperature_unit') !== 'fahrenheit') return res.writeHead(400).end('{}');
      return res.end(JSON.stringify({
        current_units: { temperature_2m: '°F', wind_speed_10m: 'mp/h' },
        current: { time: `${day(0)}T09:15`, temperature_2m: 41.2, apparent_temperature: 36.8, relative_humidity_2m: 70, weather_code: 61, wind_speed_10m: 8.4, wind_gusts_10m: 15 },
        hourly: { time: hours, temperature_2m: hours.map(() => 44), precipitation_probability: hours.map(() => 60), weather_code: hours.map(() => 63) },
        daily: {
          time: [0, 1, 2].map(day), weather_code: [61, 3, 0], temperature_2m_max: [48, 52, 55], temperature_2m_min: [38, 35, 33],
          precipitation_probability_max: [80, 10, 0], precipitation_sum: [0.4, 0, 0], sunrise: [], sunset: [],
        },
      }));
    }
    if (url.pathname === '/nws/alerts/active') {
      if (!req.headers['user-agent']) return res.writeHead(403).end('{}');
      return res.end(JSON.stringify({ features: [{ properties: { event: 'Wind Advisory', headline: 'Wind Advisory issued for testing', ends: new Date(Date.now() + 6 * 3600000).toISOString(), severity: 'Moderate' } }] }));
    }
    res.writeHead(404).end('{}');
  })
  .listen(PORT, '127.0.0.1', () => console.log(`fake weather on ${PORT}`));
