import { CarIcon } from './Icons';

export function Logo({ large = false }: { large?: boolean }) {
  return (
    <span className={`logo${large ? ' logo-large' : ''}`}>
      <span className="logo-mark"><CarIcon width={large ? 34 : 22} height={large ? 34 : 22} /></span>
      <span>Ride<em>On</em></span>
    </span>
  );
}
