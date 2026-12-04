import { useEffect, useRef, useState } from 'react';
import { localMatches, searchAddress } from '../api/geocode';
import type { Place } from '../api/types';
import { PinIcon } from './Icons';

interface Props {
  label: string;
  value: Place | null;
  onChange: (place: Place | null) => void;
  icon: JSX.Element;
  armed?: boolean;
  onArm?: () => void;
  placeholder?: string;
}

/** Address box: searches OpenStreetMap as you type, or drop a pin on the map. */
export function PlaceInput({ label, value, onChange, icon, armed, onArm, placeholder }: Props) {
  const [text, setText] = useState(value?.name ?? '');
  const [open, setOpen] = useState(false);
  const [remote, setRemote] = useState<Place[]>([]);
  const [loading, setLoading] = useState(false);
  const [failed, setFailed] = useState(false);
  const [active, setActive] = useState(0);
  const typed = useRef(false);

  useEffect(() => setText(value?.name ?? ''), [value]);

  // Debounced OpenStreetMap lookup, only for text the user typed.
  useEffect(() => {
    if (!typed.current || text.trim().length < 3) {
      setRemote([]);
      setLoading(false);
      return;
    }
    const ctrl = new AbortController();
    setLoading(true);
    setFailed(false);
    const t = setTimeout(() => {
      searchAddress(text, ctrl.signal)
        .then((r) => !ctrl.signal.aborted && setRemote(r))
        .catch(() => !ctrl.signal.aborted && setFailed(true))
        .finally(() => !ctrl.signal.aborted && setLoading(false));
    }, 450);
    return () => {
      clearTimeout(t);
      ctrl.abort();
    };
  }, [text]);

  const local = typed.current ? localMatches(text) : localMatches('');
  const suggestions = [...local, ...remote.filter((r) => !local.some((l) => l.name === r.name))].slice(0, 8);

  const choose = (p: Place) => {
    typed.current = false;
    onChange(p);
    setText(p.name);
    setOpen(false);
  };

  const onBlur = () => {
    setOpen(false);
    if (!text.trim()) onChange(null);
    else if (text !== value?.name) setText(value?.name ?? ''); // must pick a real place
  };

  return (
    <div className="field place-field">
      <span className="field-label">{icon}{label}</span>
      <span className={`input-row${armed ? ' armed' : ''}`}>
        <input
          value={text}
          role="combobox"
          aria-expanded={open}
          aria-label={label}
          autoComplete="off"
          placeholder={placeholder ?? 'Search an address or place'}
          onFocus={() => setOpen(true)}
          onChange={(e) => {
            typed.current = true;
            setText(e.target.value);
            setActive(0);
            setOpen(true);
          }}
          onBlur={onBlur}
          onKeyDown={(e) => {
            if (e.key === 'ArrowDown') { e.preventDefault(); setActive((a) => Math.min(a + 1, suggestions.length - 1)); }
            else if (e.key === 'ArrowUp') { e.preventDefault(); setActive((a) => Math.max(a - 1, 0)); }
            else if (e.key === 'Enter') {
              e.preventDefault();
              if (suggestions[active]) choose(suggestions[active]);
            } else if (e.key === 'Escape') setOpen(false);
          }}
        />
        {onArm && (
          <button type="button" className={`pin-btn${armed ? ' on' : ''}`} onClick={onArm}
            title="Click the map to drop a pin" aria-label={`Drop ${label.toLowerCase()} pin on map`}>
            <PinIcon width={16} height={16} />
          </button>
        )}
      </span>
      {open && (suggestions.length > 0 || loading || failed) && (
        <ul className="suggestions" role="listbox">
          {suggestions.map((p, i) => (
            <li key={`${p.name}-${p.lat}`} role="option" aria-selected={i === active}
              className={i === active ? 'active' : ''}
              onMouseDown={(e) => { e.preventDefault(); choose(p); }}
              onMouseEnter={() => setActive(i)}>
              <PinIcon width={14} height={14} /> <span>{p.name}</span>
            </li>
          ))}
          {loading && <li className="hint">Searching OpenStreetMap…</li>}
          {failed && !loading && <li className="hint">Address search is unavailable right now. Pick a spot above or drop a pin.</li>}
          {!loading && !failed && typed.current && text.trim().length >= 3 && suggestions.length === 0 && <li className="hint">No matches. Try a street address.</li>}
          <li className="hint attribution">Search © OpenStreetMap contributors</li>
        </ul>
      )}
    </div>
  );
}
