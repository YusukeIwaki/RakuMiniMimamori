export const LOCATION_RETENTION_MS = 24 * 60 * 60 * 1_000;

export function isRecentLocation(measuredAt: number, now: number): boolean {
  return Number.isSafeInteger(measuredAt) &&
    measuredAt > now - LOCATION_RETENTION_MS && measuredAt <= now + 60_000;
}
