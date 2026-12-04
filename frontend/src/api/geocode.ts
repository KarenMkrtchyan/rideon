import type { Place } from './types';
import { PLACES } from './places';

/**
 * Address search and reverse lookup through OpenStreetMap's Nominatim.
 * Usage policy: at most 1 request per second, cache results, show attribution.
 * Point VITE_NOMINATIM_URL at your own instance for heavier use.
 */
const BASE = (import.meta.env.VITE_NOMINATIM_URL as string | undefined)?.replace(/\/$/, '') || 'https://nominatim.openstreetmap.org';

// Bias results to greater Los Angeles (lng/lat box) without excluding everything else.
const LA_VIEWBOX = '-118.67,34.34,-117.65,33.70';

const cache = new Map<string, Place[]>();
let lastRequest = 0;

async function throttle() {
  const wait = lastRequest + 1100 - Date.now();
  if (wait > 0) await new Promise((r) => setTimeout(r, wait));
  lastRequest = Date.now();
}

interface NominatimResult {
  display_name: string;
  name?: string;
  lat: string;
  lon: string;
  address?: Record<string, string>;
}

/** Short, readable label: "USC Village, 3201 S Hoover St, Los Angeles" instead of the full chain. */
function label(r: NominatimResult): string {
  const a = r.address ?? {};
  const street = [a.house_number, a.road].filter(Boolean).join(' ');
  const city = a.city ?? a.town ?? a.village ?? a.suburb ?? a.county;
  const parts = [r.name, street, city].filter((p, i, arr) => p && arr.indexOf(p) === i);
  return parts.length ? parts.join(', ') : r.display_name.split(',').slice(0, 3).join(',');
}

const toPlace = (r: NominatimResult): Place => ({ name: label(r), lat: Number(r.lat), lng: Number(r.lon) });

/** Known campus spots matching the text (instant, no network). */
export function localMatches(query: string): Place[] {
  const q = query.trim().toLowerCase();
  if (!q) return PLACES.slice(0, 6);
  return PLACES.filter((p) => p.name.toLowerCase().includes(q));
}

export async function searchAddress(query: string, signal?: AbortSignal): Promise<Place[]> {
  const q = query.trim();
  if (q.length < 3) return [];
  const key = q.toLowerCase();
  const hit = cache.get(key);
  if (hit) return hit;
  await throttle();
  if (signal?.aborted) return [];
  const url = `${BASE}/search?format=jsonv2&addressdetails=1&limit=5&countrycodes=us&viewbox=${LA_VIEWBOX}&q=${encodeURIComponent(q)}`;
  const res = await fetch(url, { signal, headers: { 'Accept-Language': 'en' } });
  if (!res.ok) throw new Error(`Address search failed (${res.status})`);
  const places = ((await res.json()) as NominatimResult[]).map(toPlace);
  cache.set(key, places);
  return places;
}

export async function reverseGeocode(lat: number, lng: number): Promise<string | null> {
  const key = `${lat.toFixed(5)},${lng.toFixed(5)}`;
  const hit = cache.get(key);
  if (hit) return hit[0]?.name ?? null;
  try {
    await throttle();
    const res = await fetch(`${BASE}/reverse?format=jsonv2&addressdetails=1&zoom=18&lat=${lat}&lon=${lng}`, { headers: { 'Accept-Language': 'en' } });
    if (!res.ok) return null;
    const r = (await res.json()) as NominatimResult & { error?: string };
    if (r.error) return null;
    const place = toPlace(r);
    cache.set(key, [place]);
    return place.name;
  } catch {
    return null;
  }
}
