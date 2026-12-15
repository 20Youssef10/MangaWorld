import { consumeRateLimit } from "./security";

export { consumeRateLimit };

/**
 * App-facing mutation limiter. Backed by Firestore fixed-window counters so the
 * limit holds across serverless instances (M-3); falls back to per-instance
 * memory only if Firestore is unavailable.
 */
export async function allowAppMutation(
  key: string,
  limit: number,
  windowMs: number
): Promise<boolean> {
  const result = await consumeRateLimit("app-mutation", key, limit, windowMs);
  return result.allowed;
}

/**
 * SEC-03 (Phase 1): count-weighted variant — a PAGE_READ batch of 100 pages
 * charges 100 units, not 1 request, so the per-minute/per-day ceilings are
 * denominated in claimed work rather than HTTP calls.
 */
export async function allowAppMutationWeighted(
  key: string,
  amount: number,
  limit: number,
  windowMs: number
): Promise<boolean> {
  const result = await consumeRateLimit("app-mutation", key, limit, windowMs, amount);
  return result.allowed;
}
