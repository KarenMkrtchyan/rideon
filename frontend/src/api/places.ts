import type { Place } from './types';

/** Popular campus spots, shown first in address suggestions (before OpenStreetMap results). */
export const PLACES: Place[] = [
  { name: 'USC Village', lat: 34.0256, lng: -118.2853 },
  { name: 'USC Campus (Tommy Trojan)', lat: 34.0205, lng: -118.2856 },
  { name: 'Downtown LA', lat: 34.0488, lng: -118.2518 },
  { name: 'LAX', lat: 33.9416, lng: -118.4085 },
  { name: 'Santa Monica', lat: 34.0195, lng: -118.4912 },
  { name: 'Pasadena', lat: 34.1478, lng: -118.1445 },
  { name: 'Union Station', lat: 34.0562, lng: -118.2365 },
  { name: 'Koreatown', lat: 34.0618, lng: -118.3006 },
  { name: 'Hollywood', lat: 34.0928, lng: -118.3287 },
  { name: 'Exposition Park', lat: 34.0141, lng: -118.2879 },
  { name: 'The Grove', lat: 34.072, lng: -118.3576 },
  { name: 'Burbank Airport', lat: 34.2007, lng: -118.3587 },
];

export const USC_CENTER: [number, number] = [34.0224, -118.2851];

export function findPlace(query: string): Place | null {
  const q = query.trim().toLowerCase();
  if (!q) return null;
  return PLACES.find((p) => p.name.toLowerCase() === q) ?? PLACES.find((p) => p.name.toLowerCase().includes(q)) ?? null;
}

export function distanceKm(a: Place, b: Place): number {
  const toRad = (d: number) => (d * Math.PI) / 180;
  const dLat = toRad(b.lat - a.lat);
  const dLng = toRad(b.lng - a.lng);
  const h = Math.sin(dLat / 2) ** 2 + Math.cos(toRad(a.lat)) * Math.cos(toRad(b.lat)) * Math.sin(dLng / 2) ** 2;
  return 2 * 6371 * Math.asin(Math.sqrt(h));
}

export const pinPlace = (lat: number, lng: number): Place => ({
  name: `Dropped pin (${lat.toFixed(4)}, ${lng.toFixed(4)})`,
  lat,
  lng,
});
