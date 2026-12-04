import type { Ride } from './api/types';
import { api } from './api/mockApi';

export function dayLabel(iso: string) {
  const d = new Date(iso);
  const today = new Date();
  const tomorrow = new Date();
  tomorrow.setDate(today.getDate() + 1);
  if (d.toDateString() === today.toDateString()) return 'Today';
  if (d.toDateString() === tomorrow.toDateString()) return 'Tomorrow';
  return d.toLocaleDateString(undefined, { weekday: 'short', month: 'short', day: 'numeric' });
}

export const timeLabel = (iso: string) => new Date(iso).toLocaleTimeString([], { hour: 'numeric', minute: '2-digit' });
export const whenLabel = (iso: string) => `${dayLabel(iso)}, ${timeLabel(iso)}`;
export const shortPlace = (name: string) => name.replace(/ \(.*\)$/, '');
export const routeLabel = (r: Ride) => `${shortPlace(r.pickup.name)} → ${shortPlace(r.destination.name)}`;

export function displayName(userId: string) {
  const u = api.user(userId);
  return u ? `${u.firstName} ${u.lastName[0]}.` : 'Unknown';
}

export function initials(userId: string) {
  const u = api.user(userId);
  return u ? `${u.firstName[0]}${u.lastName[0]}` : '?';
}

const PALETTE = ['#990000', '#c99700', '#5b6b8c', '#3d7a5f', '#8a4f9e', '#b5532b'];
export function avatarColor(userId: string) {
  let h = 0;
  for (const c of userId) h = (h * 31 + c.charCodeAt(0)) >>> 0;
  return PALETTE[h % PALETTE.length];
}

/** Value for <input type="datetime-local"> one hour from now. */
export function defaultDeparture() {
  const d = new Date(Date.now() + 3600_000);
  d.setMinutes(Math.ceil(d.getMinutes() / 15) * 15, 0, 0);
  const pad = (n: number) => String(n).padStart(2, '0');
  return `${d.getFullYear()}-${pad(d.getMonth() + 1)}-${pad(d.getDate())}T${pad(d.getHours())}:${pad(d.getMinutes())}`;
}

export function toInputValue(iso: string) {
  const d = new Date(iso);
  const pad = (n: number) => String(n).padStart(2, '0');
  return `${d.getFullYear()}-${pad(d.getMonth() + 1)}-${pad(d.getDate())}T${pad(d.getHours())}:${pad(d.getMinutes())}`;
}
