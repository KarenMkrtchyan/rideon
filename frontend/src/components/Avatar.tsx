import { avatarColor, displayName, initials } from '../format';

export function Avatar({ userId, size = 30, ring = false }: { userId: string; size?: number; ring?: boolean }) {
  return (
    <span
      className={`avatar${ring ? ' avatar-ring' : ''}`}
      title={displayName(userId)}
      style={{ width: size, height: size, background: avatarColor(userId), fontSize: size * 0.38 }}
    >
      {initials(userId)}
    </span>
  );
}

export function SeatDots({ filled, total }: { filled: number; total: number }) {
  return (
    <span className="seat-dots" aria-label={`${filled} of ${total} seats filled`}>
      {Array.from({ length: total }, (_, i) => (
        <span key={i} className={i < filled ? 'seat filled' : 'seat'} />
      ))}
    </span>
  );
}
