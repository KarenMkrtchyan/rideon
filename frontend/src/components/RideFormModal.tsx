import { useState, type FormEvent } from 'react';
import { api } from '../api/mockApi';
import type { Place, Ride } from '../api/types';
import { defaultDeparture, toInputValue } from '../format';
import { CalendarIcon, FlagIcon, PinIcon, UsersIcon, XIcon } from './Icons';
import { PlaceInput } from './PlaceInput';
import { useAction } from './Toast';

interface Props {
  ride?: Ride;                       // present when editing
  initialPickup?: Place | null;
  initialDestination?: Place | null;
  onClose: () => void;
  onSaved?: (ride: Ride) => void;
}

export function RideFormModal({ ride, initialPickup, initialDestination, onClose, onSaved }: Props) {
  const run = useAction();
  const [pickup, setPickup] = useState<Place | null>(ride?.pickup ?? initialPickup ?? null);
  const [destination, setDestination] = useState<Place | null>(ride?.destination ?? initialDestination ?? null);
  const [when, setWhen] = useState(ride ? toInputValue(ride.departure) : defaultDeparture());
  const [limit, setLimit] = useState(ride?.passengerLimit ?? 4);
  const [error, setError] = useState('');

  const submit = async (e: FormEvent) => {
    e.preventDefault();
    setError('');
    if (!pickup || !destination) return setError('Choose a pickup and a destination.');
    const departure = new Date(when);
    if (isNaN(departure.getTime()) || departure.getTime() <= Date.now()) return setError('Invalid timeslot');
    if (limit < 2 || limit > 6) return setError('Passenger limit must be between 2 and 6.');
    await run(async () => {
      const saved = ride
        ? await api.editRide(ride.id, pickup, destination, departure.toISOString(), limit)
        : await api.createRide(pickup, destination, departure.toISOString(), limit);
      onSaved?.(saved);
      onClose();
    }, ride ? 'Carpool updated' : 'Carpool created! It is on the map now.');
  };

  return (
    <div className="modal-backdrop" onMouseDown={(e) => e.target === e.currentTarget && onClose()}>
      <form className="modal" noValidate onSubmit={submit} aria-label={ride ? 'Edit carpool' : 'Create a carpool'}>
        <div className="modal-head">
          <h2>{ride ? 'Edit carpool' : 'Create a carpool'}</h2>
          <button type="button" className="close-btn plain" onClick={onClose} aria-label="Close"><XIcon /></button>
        </div>
        <PlaceInput label="Pickup location" icon={<PinIcon />} value={pickup} onChange={setPickup} />
        <PlaceInput label="Destination" icon={<FlagIcon />} value={destination} onChange={setDestination} />
        <label className="field">
          <span className="field-label"><CalendarIcon />Date & time</span>
          <input type="datetime-local" value={when} min={defaultDeparture().slice(0, 16)} onChange={(e) => setWhen(e.target.value)} />
        </label>
        <label className="field">
          <span className="field-label"><UsersIcon />Passenger limit (including you)</span>
          <div className="stepper">
            <button type="button" onClick={() => setLimit(Math.max(2, limit - 1))} disabled={limit <= 2}>−</button>
            <span>{limit}</span>
            <button type="button" onClick={() => setLimit(Math.min(6, limit + 1))} disabled={limit >= 6}>+</button>
            <small className="muted">2–6 people</small>
          </div>
        </label>
        {error && <p className="form-error">{error}</p>}
        <button className="btn btn-primary full" type="submit">{ride ? 'Save changes' : 'Create carpool'}</button>
        {ride && (
          <button type="button" className="btn btn-danger-ghost full"
            onClick={() => window.confirm('Cancel this carpool for everyone?') &&
              run(async () => { await api.cancelRide(ride.id); onClose(); }, 'Carpool cancelled. Riders were notified.')}>
            Cancel carpool
          </button>
        )}
      </form>
    </div>
  );
}

