/**
 * The one `api` every page uses.
 *  - VITE_API_URL set (e.g. http://localhost:8080/rideon/api): the real Java backend (httpApi.ts).
 *  - VITE_API_URL unset: demo mode with made-up data saved in the browser (mockApi.ts).
 */
import { httpApi } from './httpApi';
import { api as mockApi } from './mockApi';

// Both backends have these functions; only the real one can resend a code (Supabase emails it).
export type Api = Omit<typeof httpApi, 'resendCode'> & { resendCode?: (email: string) => Promise<void> };

/** True when there's no backend configured and the app runs on demo data. */
export const DEMO_MODE = !import.meta.env.VITE_API_URL;

export const api: Api = DEMO_MODE ? mockApi : httpApi;
