import { api } from '../api/mockApi';
import { seatsAvailable, type Ride } from '../api/types';
import { displayName, routeLabel, shortPlace, whenLabel } from '../format';
import { useStore } from '../useStore';
import { Avatar } from './Avatar';
import { ClockIcon, FlagIcon, PinIcon, UsersIcon, XIcon } from './Icons';
import { useAction } from './Toast';

const HEROES = ['hero-a', 'hero-b', 'hero-c'];

/** The group-details pop-up from the mockup. */
export function RideDetails({ ride, onClose }: { ride: Ride; onClose: () => void }) {
  useStore();
  const run = useAction();
  const live = api.ride(ride.id) ?? ride;
  const me = api.currentUser();
  const pending = api.myRequestFor(live.id);
  const isMember = !!me && live.riderIds.includes(me.id);
  const seats = seatsAvailable(live);
  const hero = HEROES[live.id.charCodeAt(0) % HEROES.length];

  return (
    <div className="details-card">
      <div className={`details-hero ${hero}`}>
        <button className="close-btn" onClick={onClose} aria-label="Close"><XIcon /></button>
        <span className="hero-title">{shortPlace(live.destination.name)}</span>
      </div>
      <div className="details-body">
        <h3>{routeLabel(live)}</h3>
        <dl className="details-list">
          <div><dt><PinIcon /></dt><dd><small>Pickup · shared meeting spot</small>{live.pickup.name}</dd></div>
          <div><dt><FlagIcon /></dt><dd><small>Destination</small>{live.destination.name}</dd></div>
          <div><dt><ClockIcon /></dt><dd>{whenLabel(live.departure)}</dd></div>
          <div><dt><UsersIcon /></dt><dd>{seats} {seats === 1 ? 'seat' : 'seats'} available</dd></div>
        </dl>
        <div className="riders-row">
          {live.riderIds.map((id) => <Avatar key={id} userId={id} size={34} ring />)}
          {Array.from({ length: seats }, (_, i) => <span key={i} className="avatar empty-seat">+</span>)}
        </div>
        <p className="rider-names">{live.riderIds.map(displayName).join(', ')}</p>
        {isMember ? (
          <p className="pill pill-green">You're in this carpool</p>
        ) : pending ? (
          <button className="btn btn-outline full" onClick={() => run(() => api.withdrawRequest(pending.id), 'Request withdrawn')}>
            Requested · tap to withdraw
          </button>
        ) : (
          <button className="btn btn-primary full" disabled={live.status !== 'open'}
            onClick={() => run(() => api.requestToJoin(live.id), 'Request sent! The creator will be notified.')}>
            Request to join
          </button>
        )}
      </div>
    </div>
  );
}
