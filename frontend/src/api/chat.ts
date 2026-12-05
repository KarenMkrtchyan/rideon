/**
 * Chat transport. In demo mode (no VITE_API_URL) the chat runs on the mock API. With the real
 * backend it connects to the Java ChatServer at VITE_CHAT_URL (default ws://<this host>:8081)
 * and speaks the ChatServer/ClientHandler protocol:
 *   -> {"type":"auth","token":"<Supabase access token>","rideId":"..."}
 *   <- {"type":"ok"} then {"type":"history","messages":[...]}, then {"type":"message",...}
 *   -> {"type":"message","text":"..."}
 */
import { api, DEMO_MODE } from './client';
import { api as mockApi } from './mockApi';
import type { ChatMessage } from './types';

export interface ChatHandlers {
  onHistory: (messages: ChatMessage[]) => void;
  onMessage: (message: ChatMessage) => void;
  onError: (reason: string) => void;
}

export interface ChatConnection {
  send: (text: string) => void;
  close: () => void;
}

function chatUrl(): string {
  const configured = import.meta.env.VITE_CHAT_URL as string | undefined;
  if (configured) {
    return configured;
  }
  return `ws://${window.location.hostname}:8081`;   // ChatServer.DEFAULT_PORT
}

export function openChat(rideId: string, h: ChatHandlers): ChatConnection {
  if (DEMO_MODE) {
    return openMock(rideId, h);
  }
  return openSocket(rideId, h);
}

function openMock(rideId: string, h: ChatHandlers): ChatConnection {
  let seen = new Set<string>();
  try {
    const history = mockApi.messages(rideId);
    seen = new Set(history.map((m) => m.id));
    h.onHistory(history);
  } catch (e) {
    h.onError((e as Error).message);
  }
  const unsubscribe = mockApi.subscribe(() => {
    if (!mockApi.canChat(rideId)) return;
    for (const m of mockApi.messages(rideId)) {
      if (!seen.has(m.id)) {
        seen.add(m.id);
        h.onMessage(m);
      }
    }
  });
  return {
    send: (text) => {
      try {
        mockApi.postMessage(rideId, text);
      } catch (e) {
        h.onError((e as Error).message);
      }
    },
    close: () => {
      unsubscribe();
    },
  };
}

type Wire = { messageId: string; rideId: string; senderId: string; senderName: string; text: string; sentAt: string };
const fromWire = (w: Wire): ChatMessage => ({
  id: w.messageId,
  rideId: w.rideId,
  senderId: w.senderId,
  senderName: w.senderName,
  text: w.text,
  sentAt: w.sentAt,
});

function openSocket(rideId: string, h: ChatHandlers): ChatConnection {
  const ws = new WebSocket(chatUrl());
  ws.onopen = () =>
    ws.send(JSON.stringify({ type: 'auth', token: localStorage.getItem('rideon-supabase-token') ?? '', rideId }));
  ws.onmessage = (event) => {
    const frame = JSON.parse(event.data as string);
    if (frame.type === 'history') h.onHistory((frame.messages as Wire[]).map(fromWire));
    else if (frame.type === 'message') h.onMessage(fromWire(frame as Wire));
    else if (frame.type === 'error') h.onError(frame.reason);
  };
  ws.onerror = () => h.onError("Can't reach the chat server. Is the backend (Tomcat) running?");
  return {
    send: (text) => {
      // The server never echoes our own messages back, so show them right away.
      const user = api.currentUser();
      if (user) {
        h.onMessage({
          id: `local-${Date.now()}`,
          rideId,
          senderId: user.id,
          senderName: user.username, // the ChatServer labels messages with the username too
          text,
          sentAt: new Date().toISOString(),
        });
      }
      ws.send(JSON.stringify({ type: 'message', text }));
    },
    close: () => ws.close(),
  };
}
