import { useState, type FormEvent } from 'react';
import { useNavigate } from 'react-router-dom';
import { api } from '../api/mockApi';
import { PLACES } from '../api/places';
import type { Ride, SignUpInput } from '../api/types';
import { EyeIcon, LockIcon, MailIcon, UserIcon } from '../components/Icons';
import { Logo } from '../components/Logo';
import { RideMap } from '../components/RideMap';
import { useAction, useToast } from '../components/Toast';

const HERO_RIDE: Ride = {
  id: 'hero',
  creatorId: '',
  pickup: PLACES[1],
  destination: PLACES[2],
  departure: new Date().toISOString(),
  passengerLimit: 4,
  riderIds: [],
  status: 'open',
};

type Mode = 'login' | 'signup' | 'verify';
const EMPTY: SignUpInput = { username: '', password: '', firstName: '', lastName: '', phone: '', email: '' };

export function LoginPage() {
  const navigate = useNavigate();
  const run = useAction();
  const toast = useToast();
  const [mode, setMode] = useState<Mode>('login');
  const [username, setUsername] = useState('');
  const [password, setPassword] = useState('');
  const [showPw, setShowPw] = useState(false);
  const [form, setForm] = useState<SignUpInput>(EMPTY);
  const [code, setCode] = useState('');
  const [error, setError] = useState('');

  const field = (key: keyof SignUpInput) => ({
    value: form[key],
    onChange: (e: { target: { value: string } }) => setForm({ ...form, [key]: e.target.value }),
  });

  const login = async (e: FormEvent) => {
    e.preventDefault();
    setError('');
    try {
      await api.login(username, password);
      navigate('/');
    } catch (err) {
      setError((err as Error).message);
    }
  };

  const signUp = async (e: FormEvent) => {
    e.preventDefault();
    setError('');
    try {
      const devCode = await api.signUp(form);
      toast(`Demo mode: your verification code is ${devCode}`, 'info');
      setMode('verify');
    } catch (err) {
      setError((err as Error).message);
    }
  };

  const verify = (e: FormEvent) => {
    e.preventDefault();
    run(async () => {
      await api.verify(form.email, code);
      navigate('/');
    }, 'Email verified. Welcome to RideOn!');
  };

  return (
    <div className="login-page">
      <section className="login-hero" aria-hidden="true">
        <RideMap rides={[]} selected={HERO_RIDE} interactive={false} zoom={13} />
        <div className="login-hero-overlay">
          <p className="eyebrow">Safer rides · a stronger USC</p>
          <h2>Split the ride, not the bill.</h2>
        </div>
      </section>

      <section className="login-panel">
        <div className="login-box">
          <Logo large />
          {mode === 'login' && (
            <form onSubmit={login}>
              <h1>Get moving with RideOn</h1>
              <p className="muted">Connect with classmates and share the ride.</p>
              <label className="icon-input"><UserIcon /><input placeholder="Username" value={username} onChange={(e) => setUsername(e.target.value)} autoComplete="username" /></label>
              <label className="icon-input">
                <LockIcon />
                <input placeholder="Password" type={showPw ? 'text' : 'password'} value={password} onChange={(e) => setPassword(e.target.value)} autoComplete="current-password" />
                <button type="button" className="ghost-icon" onClick={() => setShowPw(!showPw)} aria-label="Show password"><EyeIcon /></button>
              </label>
              {error && <p className="form-error">{error}</p>}
              <button className="btn btn-primary full" type="submit">Log in →</button>
              <div className="or">or</div>
              <button type="button" className="btn btn-outline full" onClick={() => { setMode('signup'); setError(''); }}>Create an account</button>
              <p className="hint"><MailIcon /> Use your USC email to get verified.</p>
              <p className="demo-hint">Demo login: <code>tommy</code> / <code>fighton123</code></p>
            </form>
          )}

          {mode === 'signup' && (
            <form onSubmit={signUp}>
              <h1>Create your account</h1>
              <div className="two-col">
                <input placeholder="First name" {...field('firstName')} />
                <input placeholder="Last name" {...field('lastName')} />
              </div>
              <input placeholder="Username" {...field('username')} />
              <input placeholder="Password (8+ characters)" type="password" {...field('password')} />
              <input placeholder="Phone number" type="tel" {...field('phone')} />
              <input placeholder="School email (@usc.edu)" type="email" {...field('email')} />
              {error && <p className="form-error">{error}</p>}
              <button className="btn btn-primary full" type="submit">Submit</button>
              <button type="button" className="btn btn-link" onClick={() => { setMode('login'); setError(''); }}>Back to log in</button>
            </form>
          )}

          {mode === 'verify' && (
            <form onSubmit={verify}>
              <h1>Check your inbox</h1>
              <p className="muted">We sent a 6-digit code to <strong>{form.email}</strong>. Enter it to start using RideOn.</p>
              <input className="code-input" inputMode="numeric" maxLength={6} placeholder="••••••" value={code} onChange={(e) => setCode(e.target.value.replace(/\D/g, ''))} />
              <button className="btn btn-primary full" type="submit" disabled={code.length !== 6}>Verify email</button>
              <button type="button" className="btn btn-link" onClick={() => setMode('signup')}>Use a different email</button>
            </form>
          )}
        </div>
      </section>
    </div>
  );
}
