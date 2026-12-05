import { useEffect, useRef, useState } from 'react';
import { NavLink, useNavigate } from 'react-router-dom';
import { api, DEMO_MODE } from '../api/client';
import { useStore } from '../useStore';
import { Avatar } from './Avatar';
import { BellIcon, CarIcon, LogoutIcon, MapIcon } from './Icons';
import { Logo } from './Logo';

export function NavBar() {
  useStore();
  const navigate = useNavigate();
  const user = api.currentUser();
  const [open, setOpen] = useState<'bell' | 'menu' | null>(null);
  const ref = useRef<HTMLDivElement>(null);
  const notes = api.notifications();
  const unread = notes.filter((n) => !n.read).length;

  useEffect(() => {
    const close = (e: MouseEvent) => {
      if (ref.current && !ref.current.contains(e.target as Node)) setOpen(null);
    };
    document.addEventListener('mousedown', close);
    return () => document.removeEventListener('mousedown', close);
  }, []);

  if (!user) return null;

  return (
    <header className="navbar">
      <Logo />
      <nav className="tabs">
        <NavLink to="/" end className="tab"><MapIcon /> Map</NavLink>
        <NavLink to="/carpools" className="tab"><CarIcon /> My Carpools</NavLink>
      </nav>
      <div className="nav-right" ref={ref}>
        <button
          className="icon-btn"
          aria-label={`Notifications (${unread} unread)`}
          onClick={() => {
            setOpen(open === 'bell' ? null : 'bell');
            if (unread) api.markNotificationsRead();
          }}
        >
          <BellIcon />
          {unread > 0 && <span className="badge">{unread}</span>}
        </button>
        {open === 'bell' && (
          <div className="dropdown notes">
            <h4>Notifications</h4>
            {notes.length === 0 && <p className="muted">You're all caught up.</p>}
            {notes.slice(0, 8).map((n) => (
              <div key={n.id} className={`note${n.read ? '' : ' unread'}`}>
                <p>{n.text}</p>
                <time>{new Date(n.createdAt).toLocaleString([], { month: 'short', day: 'numeric', hour: 'numeric', minute: '2-digit' })}</time>
              </div>
            ))}
          </div>
        )}
        <button className="user-btn" onClick={() => setOpen(open === 'menu' ? null : 'menu')} aria-label="Account menu">
          <Avatar userId={user.id} size={32} />
        </button>
        {open === 'menu' && (
          <div className="dropdown menu">
            <div className="menu-head">
              <strong>{user.firstName} {user.lastName}</strong>
              <span className="muted">{user.email}</span>
            </div>
            {DEMO_MODE && <button onClick={() => { api.resetDemoData(); navigate('/login'); }}>Reset demo data</button>}
            <button onClick={() => { api.logout(); navigate('/login'); }}><LogoutIcon /> Log out</button>
          </div>
        )}
      </div>
    </header>
  );
}
