/**
 * The real backend: the Java ApiServlet on Tomcat (see ApiServlet.java for every endpoint).
 * Used when VITE_API_URL is set, e.g. http://localhost:8080/rideon/api (see client.ts).
 *
 * It has the same functions as mockApi so the pages don't care which one they use. The pages
 * read some things instantly while rendering (the logged-in user, a ride by id, My Carpools,
 * notifications), so this file keeps a local copy of what the server last sent, refreshes it
 * in the background, and tells the pages (subscribe) whenever something changed.
 */
import type { AppNotification, ChatMessage, JoinRequest, Place, Ride, RideFilters, SignUpInput, User } from './types';

const API_URL = ((import.meta.env.VITE_API_URL as string | undefined) ?? '').replace(/\/+$/, '');
const SESSION_KEY = 'rideon-session';
const TOKEN_KEY = 'rideon-supabase-token'; // chat.ts sends this to the ChatServer
const POLL_MS = 8000;                      // how often to check for new requests / notifications
const STALE_MS = 4000;

interface Session {
  token: string;
  user: User;
}

interface MyCarpools {
  created: Ride[];
  joined: Ride[];
  pending: { request: JoinRequest; ride: Ride }[];
  incoming: JoinRequest[];
}

const EMPTY_CARPOOLS: MyCarpools = { created: [], joined: [], pending: [], incoming: [] };

// ---------- local copy of what the server sent ----------
let session: Session | null = loadSession();
const users = new Map<string, User>();
const rides = new Map<string, Ride>();
let carpools: MyCarpools | null = null;
let carpoolsJson = '';
let carpoolsAt = 0;
let carpoolsLoading = false;
let notes: AppNotification[] = [];
let notesJson = '';
let notesAt = 0;
let notesLoading = false;

const listeners = new Set<() => void>();
function emit() {
  listeners.forEach((l) => l());
}

// ---------- session ----------

function loadSession(): Session | null {
  try {
    const raw = localStorage.getItem(SESSION_KEY);
    if (raw) {
      return JSON.parse(raw) as Session;
    }
  } catch {
    /* ignore */
  }
  return null;
}

function setSession(next: Session | null) {
  session = next;
  try {
    if (next) {
      localStorage.setItem(SESSION_KEY, JSON.stringify(next));
      localStorage.setItem(TOKEN_KEY, next.token);
    } else {
      localStorage.removeItem(SESSION_KEY);
      localStorage.removeItem(TOKEN_KEY);
    }
  } catch {
    /* private mode: keep going in memory */
  }
  if (next) {
    users.set(next.user.id, next.user);
  } else {
    rides.clear();
    carpools = null;
    carpoolsJson = '';
    carpoolsAt = 0;
    notes = [];
    notesJson = '';
    notesAt = 0;
  }
}

// ---------- HTTP ----------

async function call<T>(method: string, path: string, body?: unknown): Promise<T> {
  const headers: Record<string, string> = {};
  if (body !== undefined) {
    headers['Content-Type'] = 'application/json';
  }
  if (session) {
    headers['Authorization'] = `Bearer ${session.token}`;
  }
  let res: Response;
  try {
    res = await fetch(API_URL + path, {
      method,
      headers,
      body: body === undefined ? undefined : JSON.stringify(body),
    });
  } catch {
    throw new Error("Can't reach the RideOn server. Is the backend (Tomcat) running?");
  }
  if (res.status === 401 && session && !path.startsWith('/auth/')) {
    // The Supabase token expired (they last about an hour): back to the login page.
    setSession(null);
    emit();
    throw new Error('Your session expired. Please log in again.');
  }
  if (!res.ok) {
    let message = `Request failed (${res.status}).`;
    try {
      const data = (await res.json()) as { error?: string };
      if (data.error) {
        message = data.error;
      }
    } catch {
      /* not JSON */
    }
    throw new Error(message);
  }
  if (res.status === 204) {
    return undefined as T;
  }
  return (await res.json()) as T;
}

/** Saves a ride (and its riders' names) in the local copy and returns it. */
function remember(ride: Ride): Ride {
  for (const u of ride.riders ?? []) {
    users.set(u.id, u);
  }
  rides.set(ride.id, ride);
  return ride;
}

function rememberRequest(request: JoinRequest): JoinRequest {
  if (request.requester) {
    users.set(request.requester.id, request.requester);
  }
  return request;
}

// ---------- background refresh (emits only when something changed) ----------

async function refreshCarpools(force = false) {
  if (!session || carpoolsLoading || (!force && Date.now() - carpoolsAt < STALE_MS)) {
    return;
  }
  carpoolsLoading = true;
  try {
    const data = await call<MyCarpools>('GET', '/my-carpools');
    data.created.forEach(remember);
    data.joined.forEach(remember);
    data.pending.forEach((p) => {
      remember(p.ride);
      rememberRequest(p.request);
    });
    data.incoming.forEach(rememberRequest);
    carpoolsAt = Date.now();
    const json = JSON.stringify(data);
    if (json !== carpoolsJson) {
      carpoolsJson = json;
      carpools = data;
      emit();
    }
  } catch {
    carpoolsAt = Date.now(); // don't retry in a tight loop; the next poll tries again
  } finally {
    carpoolsLoading = false;
  }
}

async function refreshNotes(force = false) {
  if (!session || notesLoading || (!force && Date.now() - notesAt < STALE_MS)) {
    return;
  }
  notesLoading = true;
  try {
    const data = await call<AppNotification[]>('GET', '/notifications');
    notesAt = Date.now();
    const json = JSON.stringify(data);
    if (json !== notesJson) {
      notesJson = json;
      notes = data;
      emit();
    }
  } catch {
    notesAt = Date.now();
  } finally {
    notesLoading = false;
  }
}

async function refreshRide(rideId: string) {
  try {
    remember(await call<Ride>('GET', `/rides/${encodeURIComponent(rideId)}`));
  } catch {
    /* it may be gone; the next search drops it */
  }
}

/** After any change: reload what it could affect, then let every page redraw. */
async function afterChange(rideId?: string) {
  const work: Promise<unknown>[] = [refreshCarpools(true), refreshNotes(true)];
  if (rideId) {
    work.push(refreshRide(rideId));
  }
  await Promise.all(work);
  emit();
}

setInterval(() => {
  if (session) {
    void refreshCarpools(true);
    void refreshNotes(true);
  }
}, POLL_MS);

// On startup with a saved login, check the token still works.
if (session) {
  users.set(session.user.id, session.user);
  call<User>('GET', '/me').catch(() => {
    /* a 401 already logged us out */
  });
}

// ---------- the same functions as mockApi ----------

export const httpApi = {
  subscribe(listener: () => void) {
    listeners.add(listener);
    return () => listeners.delete(listener);
  },

  resetDemoData() {
    /* demo mode only */
  },

  // ---------- auth ----------

  currentUser(): User | null {
    if (!session) {
      return null;
    }
    return session.user;
  },

  async login(email: string, password: string): Promise<User> {
    const data = await call<{ token: string; user: User }>('POST', '/auth/login', { email: email.trim(), password });
    setSession({ token: data.token, user: data.user });
    await afterChange();
    return data.user;
  },

  logout() {
    if (session) {
      // Tell Supabase the session is over; log out locally either way.
      void call('POST', '/auth/logout').catch(() => undefined);
    }
    setSession(null);
    emit();
  },

  /** Supabase emails the code, so there's nothing to show (mockApi returns a demo code here). */
  async signUp(input: SignUpInput): Promise<string> {
    await call('POST', '/auth/signup', {
      username: input.username.trim(),
      email: input.email.trim(),
      password: input.password,
      firstName: input.firstName.trim(),
      lastName: input.lastName.trim(),
    });
    return '';
  },

  async verify(email: string, code: string): Promise<User> {
    const data = await call<{ token: string; user: User }>('POST', '/auth/verify', { email: email.trim(), code: code.trim() });
    setSession({ token: data.token, user: data.user });
    await afterChange();
    return data.user;
  },

  async resendCode(email: string): Promise<void> {
    await call('POST', '/auth/resend', { email: email.trim() });
  },

  // ---------- users ----------

  user(id: string): User | undefined {
    return users.get(id);
  },

  // ---------- rides ----------

  async searchRides(f: RideFilters): Promise<Ride[]> {
    const q = new URLSearchParams();
    if (f.pickup) {
      q.set('pickupLat', String(f.pickup.lat));
      q.set('pickupLng', String(f.pickup.lng));
    }
    if (f.destination) {
      q.set('destLat', String(f.destination.lat));
      q.set('destLng', String(f.destination.lng));
    }
    if (f.date) {
      q.set('date', f.date);
    }
    if (f.earliestTime) {
      q.set('earliestTime', f.earliestTime);
    }
    const query = q.toString();
    const found = await call<Ride[]>('GET', query ? `/rides?${query}` : '/rides');
    return found.map(remember); // no emit here: the map page calls this whenever we emit
  },

  ride(id: string): Ride | undefined {
    return rides.get(id);
  },

  async createRide(pickup: Place, destination: Place, departure: string, passengerLimit: number): Promise<Ride> {
    const ride = remember(await call<Ride>('POST', '/rides', { pickup, destination, departure, passengerLimit }));
    await afterChange();
    return ride;
  },

  async editRide(rideId: string, pickup: Place, destination: Place, departure: string, passengerLimit: number): Promise<Ride> {
    const ride = remember(await call<Ride>('PUT', `/rides/${encodeURIComponent(rideId)}`,
      { pickup, destination, departure, passengerLimit }));
    await afterChange();
    return ride;
  },

  async cancelRide(rideId: string) {
    await call('POST', `/rides/${encodeURIComponent(rideId)}/cancel`);
    await afterChange(rideId);
  },

  async leaveRide(rideId: string) {
    await call('POST', `/rides/${encodeURIComponent(rideId)}/leave`);
    await afterChange(rideId);
  },

  // ---------- join requests ----------

  async requestToJoin(rideId: string): Promise<JoinRequest> {
    const request = rememberRequest(await call<JoinRequest>('POST', `/rides/${encodeURIComponent(rideId)}/requests`));
    await afterChange(rideId);
    return request;
  },

  async acceptRequest(requestId: string) {
    await call('POST', `/requests/${encodeURIComponent(requestId)}/accept`);
    await afterChange();
  },

  async declineRequest(requestId: string) {
    await call('POST', `/requests/${encodeURIComponent(requestId)}/decline`);
    await afterChange();
  },

  async withdrawRequest(requestId: string) {
    let rideId: string | undefined;
    for (const p of carpools?.pending ?? []) {
      if (p.request.id === requestId) {
        rideId = p.ride.id;
      }
    }
    for (const r of rides.values()) {
      if (r.myRequestId === requestId) {
        rideId = r.id;
      }
    }
    await call('POST', `/requests/${encodeURIComponent(requestId)}/withdraw`);
    await afterChange(rideId);
  },

  myRequestFor(rideId: string): JoinRequest | undefined {
    const me = session?.user;
    if (!me) {
      return undefined;
    }
    const ride = rides.get(rideId);
    if (ride?.myRequestId) {
      return { id: ride.myRequestId, rideId, requesterId: me.id, status: 'pending', createdAt: '' };
    }
    return carpools?.pending.find((p) => p.ride.id === rideId)?.request;
  },

  /** Everything the My Carpools page needs (the last copy; refreshes in the background). */
  myCarpools(): MyCarpools {
    void refreshCarpools();
    return carpools ?? EMPTY_CARPOOLS;
  },

  // ---------- notifications ----------

  notifications(): AppNotification[] {
    void refreshNotes();
    return notes;
  },

  markNotificationsRead() {
    notes = notes.map((n) => ({ ...n, read: true }));
    notesJson = JSON.stringify(notes);
    emit();
    void call('POST', '/notifications/read').catch(() => undefined);
  },

  // ---------- chat: the real chat goes straight to the ChatServer (chat.ts) ----------

  canChat(rideId: string): boolean {
    const me = session?.user;
    const ride = rides.get(rideId);
    return !!me && !!ride && ride.status !== 'cancelled' && ride.riderIds.includes(me.id);
  },

  messages(_rideId: string): ChatMessage[] {
    return [];
  },

  postMessage(_rideId: string, _text: string): ChatMessage {
    throw new Error('Chat messages go through the chat server.');
  },
};
