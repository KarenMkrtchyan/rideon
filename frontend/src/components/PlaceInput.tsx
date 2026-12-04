import { useEffect, useId, useState } from 'react';
import { PLACES, findPlace } from '../api/places';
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

/** Address box: type a known place (stand-in for geocoding) or drop a pin on the map. */
export function PlaceInput({ label, value, onChange, icon, armed, onArm, placeholder }: Props) {
  const listId = useId();
  const [text, setText] = useState(value?.name ?? '');
  useEffect(() => setText(value?.name ?? ''), [value]);

  const commit = (t: string) => {
    if (!t.trim()) return onChange(null);
    const p = findPlace(t);
    if (p) onChange(p);
  };

  return (
    <label className="field">
      <span className="field-label">{icon}{label}</span>
      <span className={`input-row${armed ? ' armed' : ''}`}>
        <input
          list={listId}
          value={text}
          placeholder={placeholder ?? 'Type an address or place'}
          onChange={(e) => {
            setText(e.target.value);
            if (PLACES.some((p) => p.name === e.target.value)) commit(e.target.value);
          }}
          onBlur={() => commit(text)}
          onKeyDown={(e) => { if (e.key === 'Enter') { e.preventDefault(); commit(text); } }}
        />
        {onArm && (
          <button type="button" className={`pin-btn${armed ? ' on' : ''}`} onClick={onArm}
            title="Click the map to drop a pin" aria-label={`Drop ${label.toLowerCase()} pin on map`}>
            <PinIcon width={16} height={16} />
          </button>
        )}
      </span>
      <datalist id={listId}>
        {PLACES.map((p) => <option key={p.name} value={p.name} />)}
      </datalist>
    </label>
  );
}
