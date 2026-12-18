// Weather: Open-Meteo (no API key), ported from the original loadWeather().

export interface WmoInfo {
  icon: string;
  label: string;
}

/** WMO weather-code -> icon/label thresholds, identical to the original. */
export function wmoInfo(code: number): WmoInfo {
  if (code === 0) return { icon: '☀️', label: 'Clear' };
  if (code <= 2) return { icon: '⛅', label: 'Partly cloudy' };
  if (code === 3) return { icon: '☁️', label: 'Cloudy' };
  if (code <= 48) return { icon: '🌫️', label: 'Fog' };
  if (code <= 57) return { icon: '🌦️', label: 'Drizzle' };
  if (code <= 67) return { icon: '🌧️', label: 'Rain' };
  if (code <= 77) return { icon: '❄️', label: 'Snow' };
  if (code <= 82) return { icon: '🌦️', label: 'Showers' };
  return { icon: '⛈️', label: 'Thunderstorm' };
}

export function forecastUrl(lat: number, lon: number): string {
  return (
    `https://api.open-meteo.com/v1/forecast?latitude=${lat}&longitude=${lon}` +
    `&current=temperature_2m,weather_code,relative_humidity_2m,wind_speed_10m` +
    `&hourly=temperature_2m,weather_code` +
    `&daily=temperature_2m_max,temperature_2m_min&forecast_days=2&timezone=auto`
  );
}

export interface HourPoint {
  hour: string;
  icon: string;
  tempC: number;
}

/**
 * Next `count` hourly points strictly after the current hour.
 * Pure version of the original inline slicing (i0 .. i0+count).
 */
export function nextHours(
  times: string[],
  codes: number[],
  temps: number[],
  currentTimeIso: string,
  count = 5,
): HourPoint[] {
  const i0 = Math.max(0, times.findIndex((t) => t >= currentTimeIso.slice(0, 13)));
  const out: HourPoint[] = [];
  for (let k = 1; k <= count; k++) {
    const i = i0 + k;
    const t = times[i];
    if (!t) break;
    out.push({
      hour: `${t.slice(11, 13)}h`,
      icon: wmoInfo(codes[i]).icon,
      tempC: Math.round(temps[i]),
    });
  }
  return out;
}
