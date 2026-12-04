import { useEffect, useReducer } from 'react';
import { api } from './api/mockApi';

/** Re-renders the component whenever the data changes; returns a version number for effect deps. */
export function useStore(): number {
  const [version, bump] = useReducer((n: number) => n + 1, 0);
  useEffect(() => {
    const unsubscribe = api.subscribe(bump);
    return () => {
      unsubscribe();
    };
  }, []);
  return version;
}
