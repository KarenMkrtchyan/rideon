import { useState, type FormEvent } from 'react';
import { useNavigate } from 'react-router-dom';
import { api, DEMO_MODE } from '../api/client';
import { PLACES } from '../api/places';
import type { Ride, SignUpInput } from '../api/types';
import { EyeIcon, LockIcon, MailIcon } from '../components/Icons';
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
const EMPTY: SignUpInput = { username: '', password: '', firstName: '', lastName: '', email: '' };

export function LoginPage() {
  const navigate = useNavigate();
  const run = useAction();
  const toast = useToast();
  const [mode, setMode] = useState<Mode>('login');
  const [email, setEmail] = useState('');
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
      await api.login(email, password);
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
      if (devCode) {
        toast(`Demo mode: your verification code is ${devCode}`, 'info');
      }
      setCode('');
      setMode('verify');
    } catch (err) {
      setError((err as Error).message);
    }
  };

  const resend = () => {
    if (api.resendCode) {
      const send = api.resendCode;
      run(() => send(form.email), 'We sent you a new code.');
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
              <label className="icon-input"><MailIcon /><input placeholder="School email (@usc.edu)" type="email" value={email} onChange={(e) => setEmail(e.target.value)} autoComplete="email" /></label>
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
              {DEMO_MODE && <p className="demo-hint">Demo login: <code>tommy@usc.edu</code> / <code>fighton123</code></p>}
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
              <input placeholder="School email (@usc.edu)" type="email" {...field('email')} />
              {error && <p className="form-error">{error}</p>}
              <button className="btn btn-primary full" type="submit">Submit</button>
              <button type="button" className="btn btn-link" onClick={() => { setMode('login'); setError(''); }}>Back to log in</button>
            </form>
          )}

          {mode === 'verify' && (
            <form onSubmit={verify}>
              <h1>Check your inbox</h1>
              <p className="muted">We sent a verification code to <strong>{form.email}</strong>. Enter it to start using RideOn. (Check your spam folder too.)</p>
              <input className="code-input" inputMode="numeric" maxLength={8} placeholder="••••••" value={code} onChange={(e) => setCode(e.target.value.replace(/\D/g, ''))} />
              <button className="btn btn-primary full" type="submit" disabled={code.length < 6}>Verify email</button>
              {!DEMO_MODE && <button type="button" className="btn btn-link" onClick={resend}>Resend code</button>}
              <button type="button" className="btn btn-link" onClick={() => setMode('signup')}>Use a different email</button>
            </form>
          )}
        </div>
      </section>
    </div>
  );
}
