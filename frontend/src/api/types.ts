export interface User {
  id: string;
  username: string;
  firstName: string;
  lastName: string;
  phone: string;
  email: string;
}

export interface Place {
  name: string;
  lat: number;
  lng: number;
}

export type RideStatus = 'open' | 'full' | 'cancelled';

export interface Ride {
  id: string;
  creatorId: string;
  pickup: Place;
  destination: Place;
  departure: string; // ISO
  passengerLimit: number; // includes the creator
  riderIds: string[]; // creator first
  status: RideStatus;
}

export type RequestStatus = 'pending' | 'accepted' | 'declined' | 'withdrawn';

export interface JoinRequest {
  id: string;
  rideId: string;
  requesterId: string;
  status: RequestStatus;
  createdAt: string;
}

export interface ChatMessage {
  id: string;
  rideId: string;
  senderId: string;
  senderName: string;
  text: string;
  sentAt: string;
}

export interface AppNotification {
  id: string;
  userId: string;
  text: string;
  createdAt: string;
  read: boolean;
}

export interface RideFilters {
  pickup?: Place | null;
  destination?: Place | null;
  date?: string; // yyyy-mm-dd
  earliestTime?: string; // HH:mm
}

export interface SignUpInput {
  username: string;
  password: string;
  firstName: string;
  lastName: string;
  phone: string;
  email: string;
}

export const seatsAvailable = (r: Ride) => r.passengerLimit - r.riderIds.length;
