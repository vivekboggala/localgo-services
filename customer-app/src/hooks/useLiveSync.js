import { useEffect, useRef } from 'react';
import { doc, onSnapshot } from 'firebase/firestore';
import { db } from '../firebase';

/**
 * Keeps views synchronized with live backend state via tab focus/visibility,
 * visible REST polling (30-60s, paused when tab is hidden), and targeted
 * Firestore snapshot listeners ONLY for the open provider or booking.
 */
export const useLiveSync = (
  onRefresh,
  { enabled = true, intervalMs = 45000, providerId = null, bookingId = null } = {}
) => {
  const refreshRef = useRef(onRefresh);
  refreshRef.current = onRefresh;

  useEffect(() => {
    if (!enabled) return;

    const trigger = () => {
      if (document.visibilityState === 'visible') {
        refreshRef.current?.();
      }
    };

    const interval = setInterval(trigger, intervalMs);
    window.addEventListener('focus', trigger);
    document.addEventListener('visibilitychange', trigger);

    const unsubscribers = [];
    const makeHandler = () => {
      let firstSnapshot = true;
      return () => {
        if (firstSnapshot) {
          firstSnapshot = false;
          return;
        }
        if (document.visibilityState === 'visible') {
          refreshRef.current?.();
        }
      };
    };

    if (providerId) {
      try {
        unsubscribers.push(
          onSnapshot(doc(db, 'provider_presence', String(providerId)), makeHandler(), () => {})
        );
      } catch (e) {}
    }
    if (bookingId) {
      try {
        unsubscribers.push(
          onSnapshot(doc(db, 'bookings', String(bookingId)), makeHandler(), () => {})
        );
      } catch (e) {}
    }

    return () => {
      clearInterval(interval);
      window.removeEventListener('focus', trigger);
      document.removeEventListener('visibilitychange', trigger);
      unsubscribers.forEach((unsub) => {
        if (typeof unsub === 'function') unsub();
      });
    };
  }, [enabled, intervalMs, providerId, bookingId]);
};
