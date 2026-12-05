/**
 * In-memory backend for the UI, saved to localStorage. It enforces the same rules as the
 * Java classes and the spec, so swapping in the real HTTP API later should not change the UI:
 * every page talks to the `api` object exported here and nothing else.
 */
import { PLACES, distanceKm } from './places';
import type {
  AppNotification,
  ChatMessage,
  JoinRequest,
  Place,
  Ride,
  RideFilters,
  SignUpInput,
  User,
} from './types';
import { seatsAvailable } from './types';

interface Account extends User {
  password: string;
  verified: boolean;
  code?: string;
}

interface Db {
  accounts: Account[];
  rides: Ride[];
  requests: JoinRequest[];
  messages: ChatMessage[];
  notifications: AppNotification[];
  sessionUserId: string | null;
}

const KEY = 'rideon-db-v2'; // v2: no phone numbers
const NEARBY_KM = 3;

const uid = () => Math.random().toString(36).slice(2, 10) + Date.now().toString(36);
const place = (name: string): Place => PLACES.find((p) => p.name === name)!;
const at = (daysFromNow: number, hour: number, minute = 0) => {
  const d = new Date();
  d.setDate(d.getDate() + daysFromNow);
  d.setHours(hour, minute, 0, 0);
  if (d.getTime() < Date.now()) d.setTime(Date.now() + 2 * 3600_000); // keep seed rides in the future
  return d.toISOString();
};

function seed(): Db {
  const acct = (username: string, firstName: string, lastName: string): Account => ({
    id: uid(),
    username,
    firstName,
    lastName,
    email: `${username}@usc.edu`,
    password: 'fighton123',
    verified: true,
  });
  const me = acct('tommy', 'Tommy', 'Trojan');
  const maya = acct('maya', 'Maya', 'Kim');
  const alex = acct('alex', 'Alex', 'Tran');
  const priya = acct('priya', 'Priya', 'Shah');
  const jordan = acct('jordan', 'Jordan', 'Lee');
  const sam = acct('sam', 'Sam', 'Park');

  const ride = (creator: Account, from: string, to: string, departure: string, limit: number, riders: Account[] = []): Ride => ({
    id: uid(),
    creatorId: creator.id,
    pickup: place(from),
    destination: place(to),
    departure,
    passengerLimit: limit,
    riderIds: [creator.id, ...riders.map((r) => r.id)],
    status: riders.length + 1 >= limit ? 'full' : 'open',
  });

  const mine = ride(me, 'USC Village', 'Santa Monica', at(0, 20, 30), 4, [maya]);
  const joined = ride(jordan, 'Downtown LA', 'USC Campus (Tommy Trojan)', at(1, 10), 4, [me, priya]);
  const pendingRide = ride(alex, 'USC Village', 'LAX', at(1, 10), 4, [sam]);
  const rides = [
    mine,
    joined,
    pendingRide,
    ride(maya, 'USC Village', 'Downtown LA', at(0, 20, 30), 4, [priya]),
    ride(priya, 'Exposition Park', 'Pasadena', at(1, 17, 30), 4),
    ride(sam, 'USC Campus (Tommy Trojan)', 'Hollywood', at(2, 19), 3),
    ride(alex, 'Koreatown', 'The Grove', at(2, 13), 5, [jordan]),
    ride(jordan, 'USC Village', 'Union Station', at(3, 8, 15), 4),
  ];

  const requests: JoinRequest[] = [
    { id: uid(), rideId: pendingRide.id, requesterId: me.id, status: 'pending', createdAt: new Date().toISOString() },
    { id: uid(), rideId: mine.id, requesterId: alex.id, status: 'pending', createdAt: new Date().toISOString() },
  ];

  const msg = (rideId: string, who: Account, text: string, minutesAgo: number): ChatMessage => ({
    id: uid(),
    rideId,
    senderId: who.id,
    senderName: `${who.firstName} ${who.lastName[0]}.`,
    text,
    sentAt: new Date(Date.now() - minutesAgo * 60_000).toISOString(),
  });

  return {
    accounts: [me, maya, alex, priya, jordan, sam],
    rides,
    requests,
    messages: [
      msg(mine.id, me, "I'll be at the pickup pin in 5!", 12),
      msg(mine.id, maya, 'Sounds good, see you there!', 11),
      msg(joined.id, jordan, 'Meet at the Union Station side entrance?', 40),
      msg(joined.id, priya, 'Works for me 👍', 38),
    ],
    notifications: [
      { id: uid(), userId: me.id, text: 'Alex Tran asked to join USC Village → Santa Monica', createdAt: new Date().toISOString(), read: false },
    ],
    sessionUserId: null,
  };
}

let db: Db = load();

function load(): Db {
  try {
    const raw = localStorage.getItem(KEY);
    if (raw) return JSON.parse(raw) as Db;
  } catch {
    /* fall through to seed */
  }
  return seed();
}

function save() {
  try {
    localStorage.setItem(KEY, JSON.stringify(db));
  } catch {
    /* private mode: keep going in memory */
  }
  listeners.forEach((l) => l());
}

const listeners = new Set<() => void>();
const delay = <T>(value: T, ms = 150) => new Promise<T>((res) => setTimeout(() => res(value), ms));
const publicUser = ({ password: _p, verified: _v, code: _c, ...u }: Account): User => u;

function me(): Account {
  const user = db.accounts.find((a) => a.id === db.sessionUserId);
  if (!user) throw new Error('Please log in first.');
  return user;
}

function rideById(id: string): Ride {
  const ride = db.rides.find((r) => r.id === id);
  if (!ride) throw new Error('That carpool no longer exists.');
  return ride;
}

function notify(userId: string, text: string) {
  db.notifications.unshift({ id: uid(), userId, text, createdAt: new Date().toISOString(), read: false });
}

const fullName = (id: string) => {
  const a = db.accounts.find((x) => x.id === id);
  return a ? `${a.firstName} ${a.lastName}` : 'Someone';
};
const label = (r: Ride) => `${r.pickup.name} → ${r.destination.name}`;
const isPast = (r: Ride) => new Date(r.departure).getTime() <= Date.now();

function refreshStatus(r: Ride) {
  if (r.status === 'cancelled') return;
  r.status = seatsAvailable(r) <= 0 ? 'full' : 'open';
}

function validateRide(departure: string, passengerLimit: number) {
  if (!departure || new Date(departure).getTime() <= Date.now()) throw new Error('Invalid timeslot');
  if (passengerLimit < 2 || passengerLimit > 6) throw new Error('Passenger limit must be between 2 and 6.');
}

export const api = {
  subscribe(listener: () => void) {
    listeners.add(listener);
    return () => listeners.delete(listener);
  },

  resetDemoData() {
    db = seed();
    save();
  },

  // ---------- auth ----------

  currentUser(): User | null {
    const a = db.accounts.find((x) => x.id === db.sessionUserId);
    return a ? publicUser(a) : null;
  },

  /** Accepts the school email (like the real backend) or the username. */
  async login(email: string, password: string): Promise<User> {
    const typed = email.trim().toLowerCase();
    const a = db.accounts.find((x) => x.email === typed || x.username.toLowerCase() === typed);
    if (!a || a.password !== password) throw new Error('Invalid Login');
    if (!a.verified) throw new Error('Verify your school email before logging in.');
    db.sessionUserId = a.id;
    save();
    return delay(publicUser(a));
  },

  logout() {
    db.sessionUserId = null;
    save();
  },

  /** Returns the verification code (in real life it is emailed by Supabase). */
  async signUp(input: SignUpInput): Promise<string> {
    const email = input.email.trim().toLowerCase();
    if (!/^[^@\s]+@usc\.edu$/.test(email)) throw new Error('Please use your @usc.edu school email.');
    if (input.password.length < 8) throw new Error('Password must be at least 8 characters.');
    for (const f of ['username', 'firstName', 'lastName'] as const) {
      if (!input[f].trim()) throw new Error('Please fill in every field.');
    }
    if (db.accounts.some((a) => a.username.toLowerCase() === input.username.trim().toLowerCase()))
      throw new Error('Username is already taken.');
    if (db.accounts.some((a) => a.email === email)) throw new Error('Email is already registered.');
    const code = String(Math.floor(100000 + Math.random() * 900000));
    db.accounts.push({ ...input, username: input.username.trim(), email, id: uid(), verified: false, code });
    save();
    return delay(code);
  },

  async verify(email: string, code: string): Promise<User> {
    const a = db.accounts.find((x) => x.email === email.trim().toLowerCase());
    if (!a || a.code !== code.trim()) throw new Error('That code is not right.');
    a.verified = true;
    delete a.code;
    db.sessionUserId = a.id;
    save();
    return delay(publicUser(a));
  },

  // ---------- users ----------

  user(id: string): User | undefined {
    const a = db.accounts.find((x) => x.id === id);
    return a ? publicUser(a) : undefined;
  },

  // ---------- rides ----------

  /** Open, future, non-full rides near the pins and matching every filter, nearest first. */
  async searchRides(f: RideFilters): Promise<Ride[]> {
    let rides = db.rides.filter((r) => r.status === 'open' && !isPast(r) && seatsAvailable(r) > 0);
    if (f.pickup) rides = rides.filter((r) => distanceKm(r.pickup, f.pickup!) <= NEARBY_KM);
    if (f.destination) rides = rides.filter((r) => distanceKm(r.destination, f.destination!) <= NEARBY_KM);
    if (f.date) rides = rides.filter((r) => toLocalDate(r.departure) === f.date);
    if (f.earliestTime) rides = rides.filter((r) => toLocalTime(r.departure) >= f.earliestTime!);
    const score = (r: Ride) =>
      (f.pickup ? distanceKm(r.pickup, f.pickup) : 0) + (f.destination ? distanceKm(r.destination, f.destination) : 0);
    rides.sort((a, b) => score(a) - score(b) || a.departure.localeCompare(b.departure));
    return delay(rides.map((r) => ({ ...r })));
  },

  ride(id: string): Ride | undefined {
    const r = db.rides.find((x) => x.id === id);
    return r ? { ...r } : undefined;
  },

  async createRide(pickup: Place, destination: Place, departure: string, passengerLimit: number): Promise<Ride> {
    const user = me();
    validateRide(departure, passengerLimit);
    const ride: Ride = {
      id: uid(),
      creatorId: user.id,
      pickup,
      destination,
      departure,
      passengerLimit,
      riderIds: [user.id],
      status: 'open',
    };
    db.rides.push(ride);
    save();
    return delay({ ...ride });
  },

  async editRide(rideId: string, pickup: Place, destination: Place, departure: string, passengerLimit: number) {
    const user = me();
    const r = rideById(rideId);
    if (r.creatorId !== user.id) throw new Error('Only the creator can edit this carpool.');
    if (r.status === 'cancelled') throw new Error("Cancelled carpools can't be edited.");
    validateRide(departure, passengerLimit);
    if (passengerLimit < r.riderIds.length) throw new Error(`There are already ${r.riderIds.length} people in this carpool.`);
    Object.assign(r, { pickup, destination, departure, passengerLimit });
    refreshStatus(r);
    r.riderIds.filter((id) => id !== user.id).forEach((id) => notify(id, `${label(r)} was edited. Check the new details.`));
    save();
    return delay({ ...r });
  },

  async cancelRide(rideId: string) {
    const user = me();
    const r = rideById(rideId);
    if (r.creatorId !== user.id) throw new Error('Only the creator can cancel this carpool.');
    r.status = 'cancelled';
    r.riderIds.filter((id) => id !== user.id).forEach((id) => notify(id, `${label(r)} was cancelled by the creator.`));
    db.requests
      .filter((q) => q.rideId === r.id && q.status === 'pending')
      .forEach((q) => {
        q.status = 'declined';
        notify(q.requesterId, `${label(r)} was cancelled, so your request was closed.`);
      });
    save();
    return delay(undefined);
  },

  async leaveRide(rideId: string) {
    const user = me();
    const r = rideById(rideId);
    if (r.creatorId === user.id) throw new Error("The creator can't leave; cancel the carpool instead.");
    r.riderIds = r.riderIds.filter((id) => id !== user.id);
    refreshStatus(r);
    notify(r.creatorId, `${fullName(user.id)} left ${label(r)}.`);
    save();
    return delay(undefined);
  },

  // ---------- join requests ----------

  async requestToJoin(rideId: string): Promise<JoinRequest> {
    const user = me();
    const r = rideById(rideId);
    if (r.creatorId === user.id || r.riderIds.includes(user.id)) throw new Error('You are already in this carpool.');
    if (r.status !== 'open' || isPast(r)) throw new Error('This carpool is not open for requests.');
    if (db.requests.some((q) => q.rideId === rideId && q.requesterId === user.id && q.status === 'pending'))
      throw new Error('You already asked to join this carpool.');
    const req: JoinRequest = { id: uid(), rideId, requesterId: user.id, status: 'pending', createdAt: new Date().toISOString() };
    db.requests.push(req);
    notify(r.creatorId, `${fullName(user.id)} asked to join ${label(r)}.`);
    save();
    return delay({ ...req });
  },

  async acceptRequest(requestId: string) {
    const user = me();
    const q = db.requests.find((x) => x.id === requestId);
    if (!q || q.status !== 'pending') throw new Error('That request is no longer pending.');
    const r = rideById(q.rideId);
    if (r.creatorId !== user.id) throw new Error('Only the carpool creator can accept requests.');
    if (r.status !== 'open' || seatsAvailable(r) <= 0) throw new Error('This carpool is full.');
    r.riderIds.push(q.requesterId);
    q.status = 'accepted';
    refreshStatus(r);
    // Spec: once approved for one carpool, the student's other requests are withdrawn.
    db.requests
      .filter((o) => o.requesterId === q.requesterId && o.status === 'pending')
      .forEach((o) => (o.status = 'withdrawn'));
    notify(q.requesterId, `You're in! ${fullName(user.id)} accepted you into ${label(r)}.`);
    save();
    return delay(undefined);
  },

  async declineRequest(requestId: string) {
    const user = me();
    const q = db.requests.find((x) => x.id === requestId);
    if (!q || q.status !== 'pending') throw new Error('That request is no longer pending.');
    const r = rideById(q.rideId);
    if (r.creatorId !== user.id) throw new Error('Only the carpool creator can decline requests.');
    q.status = 'declined';
    notify(q.requesterId, `Your request to join ${label(r)} was declined.`);
    save();
    return delay(undefined);
  },

  async withdrawRequest(requestId: string) {
    const user = me();
    const q = db.requests.find((x) => x.id === requestId);
    if (!q || q.requesterId !== user.id || q.status !== 'pending') throw new Error('That request is no longer pending.');
    q.status = 'withdrawn';
    save();
    return delay(undefined);
  },

  myRequestFor(rideId: string): JoinRequest | undefined {
    const id = db.sessionUserId;
    return db.requests.find((q) => q.rideId === rideId && q.requesterId === id && q.status === 'pending');
  },

  /** Everything the My Carpools page needs. */
  myCarpools() {
    const user = me();
    const active = (r: Ride) => r.status !== 'cancelled';
    const byTime = (a: Ride, b: Ride) => a.departure.localeCompare(b.departure);
    const created = db.rides.filter((r) => r.creatorId === user.id && active(r)).sort(byTime);
    const joined = db.rides.filter((r) => r.creatorId !== user.id && r.riderIds.includes(user.id) && active(r)).sort(byTime);
    const pending = db.requests
      .filter((q) => q.requesterId === user.id && q.status === 'pending')
      .map((q) => ({ request: { ...q }, ride: { ...rideById(q.rideId) } }));
    const incoming = db.requests
      .filter((q) => q.status === 'pending' && created.some((r) => r.id === q.rideId))
      .map((q) => ({ ...q }));
    return { created: created.map((r) => ({ ...r })), joined: joined.map((r) => ({ ...r })), pending, incoming };
  },

  // ---------- notifications ----------

  notifications(): AppNotification[] {
    const id = db.sessionUserId;
    return db.notifications.filter((n) => n.userId === id);
  },

  markNotificationsRead() {
    db.notifications.filter((n) => n.userId === db.sessionUserId).forEach((n) => (n.read = true));
    save();
  },

  // ---------- chat (mock transport; see chat.ts) ----------

  canChat(rideId: string): boolean {
    const r = db.rides.find((x) => x.id === rideId);
    return !!r && r.status !== 'cancelled' && !!db.sessionUserId && r.riderIds.includes(db.sessionUserId);
  },

  messages(rideId: string): ChatMessage[] {
    if (!api.canChat(rideId)) throw new Error('Chat access denied.');
    return db.messages.filter((m) => m.rideId === rideId).sort((a, b) => a.sentAt.localeCompare(b.sentAt));
  },

  postMessage(rideId: string, text: string): ChatMessage {
    const user = me();
    if (!api.canChat(rideId)) throw new Error('Chat access denied.');
    const trimmed = text.trim();
    if (!trimmed) throw new Error('Message text cannot be empty');
    if (trimmed.length > 1000) throw new Error('Message text cannot be longer than 1000 characters');
    const m: ChatMessage = {
      id: uid(),
      rideId,
      senderId: user.id,
      senderName: `${user.firstName} ${user.lastName[0]}.`,
      text: trimmed,
      sentAt: new Date().toISOString(),
    };
    db.messages.push(m);
    save();
    return m;
  },
};

export function toLocalDate(iso: string) {
  const d = new Date(iso);
  return `${d.getFullYear()}-${String(d.getMonth() + 1).padStart(2, '0')}-${String(d.getDate()).padStart(2, '0')}`;
}

export function toLocalTime(iso: string) {
  const d = new Date(iso);
  return `${String(d.getHours()).padStart(2, '0')}:${String(d.getMinutes()).padStart(2, '0')}`;
}
