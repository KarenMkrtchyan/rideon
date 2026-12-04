import type { ReactNode } from 'react';
import { Navigate, Route, Routes } from 'react-router-dom';
import { api } from './api/mockApi';
import { NavBar } from './components/NavBar';
import { LoginPage } from './pages/LoginPage';
import { MapPage } from './pages/MapPage';
import { MyCarpoolsPage } from './pages/MyCarpoolsPage';
import { useStore } from './useStore';

/** Logged-out users only ever see the login and create-account pages. */
function RequireAuth({ children }: { children: ReactNode }) {
  useStore();
  if (!api.currentUser()) return <Navigate to="/login" replace />;
  return (
    <div className="app-shell">
      <NavBar />
      {children}
    </div>
  );
}

export function App() {
  useStore();
  return (
    <Routes>
      <Route path="/login" element={api.currentUser() ? <Navigate to="/" replace /> : <LoginPage />} />
      <Route path="/" element={<RequireAuth><MapPage /></RequireAuth>} />
      <Route path="/carpools" element={<RequireAuth><MyCarpoolsPage /></RequireAuth>} />
      <Route path="*" element={<Navigate to="/" replace />} />
    </Routes>
  );
}
