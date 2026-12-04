/**
 * Chat transport. With VITE_CHAT_URL unset the chat runs on the mock API. With it set,
 * it speaks the Java ChatServer/ClientHandler protocol:
 *   -> {"type":"auth","token":"<Supabase access token>","rideId":"..."}
 *   <- {"type":"ok"} then {"type":"history","messages":[...]}, then {"type":"message",...}
 *   -> {"type":"message","text":"..."}
 */
import { api } from './mockApi';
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

const CHAT_URL = import.meta.env.VITE_CHAT_URL as string | undefined;

export function openChat(rideId: string, h: ChatHandlers): ChatConnection {
  return CHAT_URL ? openSocket(rideId, h) : openMock(rideId, h);
}

function openMock(rideId: string, h: ChatHandlers): ChatConnection {
  let seen = new Set<string>();
  try {
    const history = api.messages(rideId);
    seen = new Set(history.map((m) => m.id));
    h.onHistory(history);
  } catch (e) {
    h.onError((e as Error).message);
  }
  const unsubscribe = api.subscribe(() => {
    if (!api.canChat(rideId)) return;
    for (const m of api.messages(rideId)) {
      if (!seen.has(m.id)) {
        seen.add(m.id);
        h.onMessage(m);
      }
    }
  });
  return {
    send: (text) => {
      try {
        api.postMessage(rideId, text);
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
  const ws = new WebSocket(CHAT_URL!);
  ws.onopen = () =>
    ws.send(JSON.stringify({ type: 'auth', token: localStorage.getItem('rideon-supabase-token') ?? '', rideId }));
  ws.onmessage = (event) => {
    const frame = JSON.parse(event.data as string);
    if (frame.type === 'history') h.onHistory((frame.messages as Wire[]).map(fromWire));
    else if (frame.type === 'message') h.onMessage(fromWire(frame as Wire));
    else if (frame.type === 'error') h.onError(frame.reason);
  };
  ws.onerror = () => h.onError('Chat connection failed.');
  return {
    send: (text) => {
      // The server never echoes our own messages back, so show them right away.
      const user = api.currentUser();
      if (user) {
        h.onMessage({
          id: `local-${Date.now()}`,
          rideId,
          senderId: user.id,
          senderName: `${user.firstName} ${user.lastName[0]}.`,
          text,
          sentAt: new Date().toISOString(),
        });
      }
      ws.send(JSON.stringify({ type: 'message', text }));
    },
    close: () => ws.close(),
  };
}
