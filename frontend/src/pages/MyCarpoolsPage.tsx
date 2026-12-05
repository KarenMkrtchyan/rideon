import { useEffect, useState } from 'react';
import { useNavigate } from 'react-router-dom';
import { api } from '../api/client';
import { seatsAvailable, type Ride } from '../api/types';
import { Avatar } from '../components/Avatar';
import { ChatPanel } from '../components/ChatPanel';
import { CarIcon, ClockIcon, EditIcon, LogoutIcon, PlusIcon, UsersIcon, XIcon } from '../components/Icons';
import { RideFormModal } from '../components/RideFormModal';
import { RideMap } from '../components/RideMap';
import { useAction } from '../components/Toast';
import { dayLabel, displayName, routeLabel, timeLabel, whenLabel } from '../format';
import { useStore } from '../useStore';

type Tab = 'created' | 'joined' | 'pending';

export function MyCarpoolsPage() {
  useStore();
  const navigate = useNavigate();
  const run = useAction();
  const me = api.currentUser()!;
  const { created, joined, pending, incoming } = api.myCarpools();
  // Until the student clicks a tab, show the first one with something in it. With the real
  // backend the lists arrive a moment after the first render, so this can't be decided once.
  const [pickedTab, setTab] = useState<Tab | null>(null);
  const tab: Tab = pickedTab ?? (created.length ? 'created' : joined.length ? 'joined' : 'pending');
  const [chatRideId, setChatRideId] = useState<string | null>(null);
  const [editing, setEditing] = useState<Ride | null>(null);
  const [requestsFor, setRequestsFor] = useState<Ride | null>(null);

  const all = [...created, ...joined];
  const chatRide = all.find((r) => r.id === chatRideId) ?? null;

  useEffect(() => {
    if (!chatRide && all.length) setChatRideId(all[0].id);
  }, [chatRide, all.length]); // eslint-disable-line react-hooks/exhaustive-deps

  const list = tab === 'created' ? created : tab === 'joined' ? joined : [];
  const requestsForRide = (rideId: string) => incoming.filter((q) => q.rideId === rideId);

  return (
    <div className="carpools-page">
      <main className="carpools-main">
        <div className="page-head">
          <h1>My Carpools</h1>
          <button className="btn btn-primary" onClick={() => navigate('/')}><PlusIcon /> Find or post a ride</button>
        </div>

        <div className="stat-tabs" role="tablist">
          {([
            ['created', 'Created', created.length, <CarIcon key="c" />],
            ['joined', 'Joined', joined.length, <UsersIcon key="j" />],
            ['pending', 'Pending requests', pending.length, <ClockIcon key="p" />],
          ] as const).map(([key, label, count, icon]) => (
            <button key={key} role="tab" aria-selected={tab === key} className={`stat-tab${tab === key ? ' active' : ''}`} onClick={() => setTab(key)}>
              <span className="stat-icon">{icon}</span>
              <span><small>{label}</small><strong>{count}</strong></span>
            </button>
          ))}
        </div>

        {tab !== 'pending' && list.length === 0 && (
          <div className="empty-card">
            <p>{tab === 'created' ? "You haven't created a carpool yet." : "You haven't joined a carpool yet."}</p>
            <button className="btn btn-outline" onClick={() => navigate('/')}>Go to the map</button>
          </div>
        )}

        {list.map((r) => {
          const isCreator = r.creatorId === me.id;
          const reqs = requestsForRide(r.id);
          const open = seatsAvailable(r);
          return (
            <article key={r.id} className={`carpool-card${chatRideId === r.id ? ' selected' : ''}`} onClick={() => setChatRideId(r.id)}>
              <div className="carpool-top">
                <span className={`pill ${r.status === 'full' ? 'pill-gold' : 'pill-green'}`}>{r.status === 'full' ? 'Full' : 'Upcoming ride'}</span>
                <span className="muted small">{dayLabel(r.departure)} · {timeLabel(r.departure)}</span>
              </div>
              <h3>{routeLabel(r)}</h3>
              <p className="muted small"><ClockIcon width={13} height={13} /> {whenLabel(r.departure)} · <CarIcon width={13} height={13} /> {r.passengerLimit} seats · {r.riderIds.length} filled · {open} open</p>
              <div className="mini-map"><RideMap rides={[]} selected={r} interactive={false} zoom={12} /></div>
              <p className="riders-label">Riders ({r.riderIds.length}/{r.passengerLimit})</p>
              <div className="rider-chips">
                {r.riderIds.map((id) => (
                  <span key={id} className="rider-chip">
                    <Avatar userId={id} size={28} />
                    <span>{id === me.id ? 'You' : displayName(id)}<small>{id === r.creatorId ? 'Creator' : 'Rider'}</small></span>
                  </span>
                ))}
                {Array.from({ length: open }, (_, i) => <span key={i} className="rider-chip open"><span className="avatar empty-seat">+</span><span>Open seat</span></span>)}
              </div>
              <div className="card-actions" onClick={(e) => e.stopPropagation()}>
                {isCreator ? (
                  <>
                    <button className="btn btn-outline" onClick={() => setEditing(r)}><EditIcon /> Edit ride</button>
                    <button className="btn btn-gold" onClick={() => setRequestsFor(r)}>
                      <UsersIcon /> View requests{reqs.length > 0 && <span className="count">{reqs.length}</span>}
                    </button>
                  </>
                ) : (
                  <button className="btn btn-danger-ghost"
                    onClick={() => window.confirm('Leave this carpool?') && run(() => api.leaveRide(r.id), 'You left the carpool.')}>
                    <LogoutIcon /> Leave carpool
                  </button>
                )}
              </div>
            </article>
          );
        })}

        {tab === 'pending' && (
          pending.length === 0 ? (
            <div className="empty-card"><p>No pending requests. Find a carpool on the map and ask to join.</p></div>
          ) : (
            pending.map(({ request, ride }) => (
              <article key={request.id} className="carpool-card compact">
                <div className="carpool-top">
                  <span className="pill pill-gray">Waiting for {displayName(ride.creatorId)}</span>
                  <span className="muted small">Asked {new Date(request.createdAt).toLocaleDateString()}</span>
                </div>
                <h3>{routeLabel(ride)}</h3>
                <p className="muted small"><ClockIcon width={13} height={13} /> {whenLabel(ride.departure)} · {seatsAvailable(ride)} seats left</p>
                <div className="card-actions">
                  <button className="btn btn-danger-ghost" onClick={() => run(() => api.withdrawRequest(request.id), 'Request withdrawn')}>Withdraw request</button>
                </div>
              </article>
            ))
          )
        )}
      </main>

      <ChatPanel ride={chatRide} />

      {editing && <RideFormModal ride={editing} onClose={() => setEditing(null)} />}

      {requestsFor && (
        <div className="modal-backdrop" onMouseDown={(e) => e.target === e.currentTarget && setRequestsFor(null)}>
          <div className="modal" role="dialog" aria-label="Join requests">
            <div className="modal-head">
              <h2>Join requests</h2>
              <button className="close-btn plain" onClick={() => setRequestsFor(null)} aria-label="Close"><XIcon /></button>
            </div>
            <p className="muted">{routeLabel(requestsFor)} · {seatsAvailable(api.ride(requestsFor.id) ?? requestsFor)} seats left</p>
            {requestsForRide(requestsFor.id).length === 0 && <p className="muted center pad">No pending requests right now.</p>}
            {requestsForRide(requestsFor.id).map((q) => {
              const u = q.requester ?? api.user(q.requesterId);
              return (
                <div key={q.id} className="request-row">
                  <Avatar userId={q.requesterId} size={38} />
                  <div className="grow">
                    <strong>{u ? `${u.firstName} ${u.lastName}` : 'Unknown'}</strong>
                    <small className="muted">{u?.email ?? (u ? `@${u.username}` : '')}</small>
                  </div>
                  <button className="btn btn-outline small" onClick={() => run(() => api.declineRequest(q.id), 'Request declined. They were notified.')}>Decline</button>
                  <button className="btn btn-primary small" onClick={() => run(() => api.acceptRequest(q.id), 'Accepted! They can now join the chat.')}>Accept</button>
                </div>
              );
            })}
          </div>
        </div>
      )}
    </div>
  );
}
