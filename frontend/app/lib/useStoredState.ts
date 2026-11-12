"use client";

import { useCallback, useSyncExternalStore } from "react";

const EVENT = "videoscale:store";

/**
 * localStorage as a React external store.
 *
 * Replaces the mount-effect + setState pattern, which made React re-render after every
 * first paint (and tripped react-hooks/set-state-in-effect). useSyncExternalStore gives a
 * proper server snapshot, so there is no hydration mismatch: the server renders the
 * fallback and the client picks up the stored value immediately after hydration.
 */
function subscribe(onChange: () => void) {
  const handler = () => onChange();
  window.addEventListener(EVENT, handler);
  window.addEventListener("storage", handler);
  return () => {
    window.removeEventListener(EVENT, handler);
    window.removeEventListener("storage", handler);
  };
}

function read<T>(key: string, fallback: () => T): T {
  try {
    const raw = window.localStorage.getItem(key);
    if (raw !== null) return JSON.parse(raw) as T;
  } catch {
    /* corrupt or unavailable storage */
  }
  return fallback();
}

export function useStoredState<T>(
  key: string,
  serverValue: T,
  clientFallback: () => T
): [T, (updater: T | ((prev: T) => T)) => void] {
  // clientFallback and serverValue must be stable references (module-level constants)
  // or useSyncExternalStore re-reads on every render.
  const getSnapshot = useCallback(() => read(key, clientFallback), [key, clientFallback]);
  const getServerSnapshot = useCallback(() => serverValue, [serverValue]);
  const value = useSyncExternalStore(subscribe, getSnapshot, getServerSnapshot);

  const set = useCallback(
    (updater: T | ((prev: T) => T)) => {
      const prev = read(key, clientFallback);
      const next = typeof updater === "function" ? (updater as (p: T) => T)(prev) : updater;
      try {
        window.localStorage.setItem(key, JSON.stringify(next));
      } catch {
        /* quota or private mode */
      }
      window.dispatchEvent(new Event(EVENT));
    },
    [key, clientFallback]
  );

  return [value, set];
}