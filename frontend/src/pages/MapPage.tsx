import { useEffect, useState } from 'react';
import { api } from '../api/mockApi';
import { pinPlace } from '../api/places';
import { reverseGeocode } from '../api/geocode';
import { seatsAvailable, type Place, type Ride, type RideFilters } from '../api/types';
import { SeatDots } from '../components/Avatar';
import { CalendarIcon, ChevronIcon, ClockIcon, FlagIcon, PinIcon, PlusIcon, SearchIcon } from '../components/Icons';
import { PlaceInput } from '../components/PlaceInput';
import { RideDetails } from '../components/RideDetails';
import { RideFormModal } from '../components/RideFormModal';
import { RideMap } from '../components/RideMap';
import { dayLabel, routeLabel, shortPlace, timeLabel } from '../format';
import { useStore } from '../useStore';

type Armed = 'pickup' | 'destination' | null;

export function MapPage() {
  const version = useStore();
  const [pickup, setPickup] = useState<Place | null>(null);
  const [destination, setDestination] = useState<Place | null>(null);
  const [date, setDate] = useState('');
  const [time, setTime] = useState('');
  const [applied, setApplied] = useState<RideFilters>({});
  const [rides, setRides] = useState<Ride[]>([]);
  const [selected, setSelected] = useState<Ride | null>(null);
  const [armed, setArmed] = useState<Armed>(null);
  const [creating, setCreating] = useState(false);
  const [loading, setLoading] = useState(true);

  useEffect(() => {
    let live = true;
    setLoading(true);
    api.searchRides(applied).then((r) => {
      if (!live) return;
      setRides(r);
      setLoading(false);
      setSelected((s) => (s && api.ride(s.id)?.status !== 'cancelled' ? s : null));
    });
    return () => {
      live = false;
    };
  }, [applied, version]);

  const search = () => setApplied({ pickup, destination, date: date || undefined, earliestTime: time || undefined });
  const clear = () => {
    setPickup(null);
    setDestination(null);
    setDate('');
    setTime('');
    setApplied({});
  };

  const onMapClick = (lat: number, lng: number) => {
    if (!armed) return;
    const set = armed === 'pickup' ? setPickup : setDestination;
    const pin = pinPlace(lat, lng);
    set(pin);
    setArmed(null);
    // Swap the coordinates for a street address once OpenStreetMap answers.
    reverseGeocode(lat, lng).then((name) => name && set((cur) => (cur === pin ? { ...pin, name } : cur)));
  };

  const filtering = !!(applied.pickup || applied.destination || applied.date || applied.earliestTime);

  return (
    <div className="map-page">
      <aside className="search-panel">
        <h2>Find a ride near campus</h2>
        <PlaceInput label="Pickup location" icon={<PinIcon />} value={pickup} onChange={setPickup}
          armed={armed === 'pickup'} onArm={() => setArmed(armed === 'pickup' ? null : 'pickup')} />
        <PlaceInput label="Destination" icon={<FlagIcon />} value={destination} onChange={setDestination}
          armed={armed === 'destination'} onArm={() => setArmed(armed === 'destination' ? null : 'destination')} />
        <div className="two-col">
          <label className="field">
            <span className="field-label"><CalendarIcon />Date</span>
            <input type="date" value={date} onChange={(e) => setDate(e.target.value)} />
          </label>
          <label className="field">
            <span className="field-label"><ClockIcon />Leaving after</span>
            <input type="time" value={time} onChange={(e) => setTime(e.target.value)} />
          </label>
        </div>
        {armed && <p className="arm-hint">Click the map to drop your {armed === 'pickup' ? 'pickup' : 'drop-off'} pin.</p>}
        <div className="search-actions">
          <button className="btn btn-primary" onClick={search}><SearchIcon /> Search</button>
          {filtering && <button className="btn btn-link" onClick={clear}>Clear</button>}
        </div>

        <div className="results-head">
          <h3>{filtering ? 'Matching carpools' : 'Carpools near you'}</h3>
          <span className="muted">{loading ? '…' : rides.length}</span>
        </div>
        <div className="results">
          {!loading && rides.length === 0 && (
            <div className="empty-results">
              <p>No open carpools match.</p>
              <button className="btn btn-outline" onClick={() => setCreating(true)}>Start one yourself</button>
            </div>
          )}
          {rides.map((r) => (
            <button key={r.id} className={`ride-row${selected?.id === r.id ? ' active' : ''}`} onClick={() => setSelected(r)}>
              <div className="ride-row-main">
                <strong>{shortPlace(r.destination.name)} · {dayLabel(r.departure)}</strong>
                <span><PinIcon width={13} height={13} /> {routeLabel(r)}</span>
                <span><ClockIcon width={13} height={13} /> {timeLabel(r.departure)} · {seatsAvailable(r)} {seatsAvailable(r) === 1 ? 'seat' : 'seats'} left</span>
                <SeatDots filled={r.riderIds.length} total={r.passengerLimit} />
              </div>
              <ChevronIcon />
            </button>
          ))}
        </div>
      </aside>

      <section className={`map-area${armed ? ' arming' : ''}`}>
        <RideMap rides={rides} selected={selected} onSelect={setSelected} pickup={pickup} destination={destination} onMapClick={onMapClick} />
        {selected && <RideDetails ride={selected} onClose={() => setSelected(null)} />}
        <button className="fab" onClick={() => setCreating(true)}><PlusIcon /> Create carpool</button>
      </section>

      {creating && (
        <RideFormModal initialPickup={pickup} initialDestination={destination} onClose={() => setCreating(false)}
          onSaved={(r) => { setApplied({ ...applied }); setSelected(r); }} />
      )}
    </div>
  );
}
