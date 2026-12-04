import { useEffect, useRef, useState, type FormEvent } from 'react';
import { openChat, type ChatConnection } from '../api/chat';
import { api } from '../api/mockApi';
import type { ChatMessage, Ride } from '../api/types';
import { routeLabel, timeLabel, whenLabel } from '../format';
import { Avatar } from './Avatar';
import { ChatIcon, SendIcon } from './Icons';

export function ChatPanel({ ride }: { ride: Ride | null }) {
  const [messages, setMessages] = useState<ChatMessage[]>([]);
  const [error, setError] = useState('');
  const [text, setText] = useState('');
  const conn = useRef<ChatConnection | null>(null);
  const bottom = useRef<HTMLDivElement>(null);
  const me = api.currentUser();

  useEffect(() => {
    setMessages([]);
    setError('');
    if (!ride) return;
    conn.current = openChat(ride.id, {
      onHistory: setMessages,
      onMessage: (m) => setMessages((list) => [...list, m]),
      onError: setError,
    });
    return () => conn.current?.close();
  }, [ride?.id]); // eslint-disable-line react-hooks/exhaustive-deps

  useEffect(() => { bottom.current?.scrollIntoView({ block: 'end' }); }, [messages]);

  if (!ride) {
    return (
      <aside className="chat-panel empty">
        <ChatIcon width={32} height={32} />
        <p>Pick a carpool to open its group chat.</p>
      </aside>
    );
  }

  const send = (e: FormEvent) => {
    e.preventDefault();
    if (!text.trim()) return;
    conn.current?.send(text);
    setText('');
  };

  return (
    <aside className="chat-panel">
      <header className="chat-head">
        <span className="chat-head-icon"><ChatIcon /></span>
        <div>
          <strong>Shared chat</strong>
          <small>{routeLabel(ride)} · {whenLabel(ride.departure)}</small>
        </div>
      </header>
      <div className="chat-log">
        {messages.length === 0 && !error && <p className="muted center">No messages yet. Say hi and agree on the meetup spot!</p>}
        {messages.map((m) => {
          const mine = m.senderId === me?.id;
          return (
            <div key={m.id} className={`bubble-row${mine ? ' mine' : ''}`}>
              <Avatar userId={m.senderId} size={30} />
              <div>
                <span className="bubble-meta">{mine ? `${m.senderName} (You)` : m.senderName} · {timeLabel(m.sentAt)}</span>
                <p className="bubble">{m.text}</p>
              </div>
            </div>
          );
        })}
        {error && <p className="form-error">{error}</p>}
        <div ref={bottom} />
      </div>
      <form className="chat-input" onSubmit={send}>
        <input value={text} maxLength={1000} placeholder="Write a message…" onChange={(e) => setText(e.target.value)} aria-label="Message" />
        <button className="send-btn" aria-label="Send" disabled={!text.trim()}><SendIcon /></button>
      </form>
    </aside>
  );
}
