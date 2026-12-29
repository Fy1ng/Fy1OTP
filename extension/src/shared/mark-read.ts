import type { MarkReadBatchResponse } from './types';

export type SingleMarkReadResult =
  | { status: 'ok'; usedAt?: string | null }
  | { status: 'not_found' }
  | { status: 'auth_required' }
  | { status: 'error'; reason?: string };

const MAX_BATCH_CONCURRENCY = 4;

/**
 * Deduplicates OTP IDs while preserving original order and filtering blank entries.
 */
export function normalizeMarkReadIds(rawIds: readonly string[]): string[] {
  const seen = new Set<string>();
  const out: string[] = [];
  for (const raw of rawIds) {
    if (typeof raw !== 'string') continue;
    const id = raw.trim();
    if (!id || seen.has(id)) continue;
    seen.add(id);
    out.push(id);
  }
  return out;
}

/**
 * Marks one or more OTPs as read/used via server `POST /api/v1/otps/{id}/used`
 * so server-side WS broadcast (`otp.used`) and optional email mark-read hooks fire normally.
 *
 * Semantics:
 * - `ok` (HTTP 200) and `not_found` (HTTP 404, already expired/cleared) clear local optimistic state
 *   and increment `markedCount`.
 * - `auth_required` (HTTP 401/403) aborts remaining queued requests immediately without clearing
 *   local state, counting all uncompleted IDs in `failedCount`.
 * - Network/server errors keep local state intact and record honest partial/total failure counts.
 */
export async function markOtpsReadBatch(
  rawIds: readonly string[],
  markOne: (id: string) => Promise<SingleMarkReadResult>,
  onLocalOptimistic: (id: string, usedAt?: string | null) => void,
  concurrency: number = MAX_BATCH_CONCURRENCY
): Promise<MarkReadBatchResponse> {
  const ids = normalizeMarkReadIds(rawIds);
  if (ids.length === 0) {
    return { ok: true, markedCount: 0, failedCount: 0 };
  }

  let cursor = 0;
  let markedCount = 0;
  let failedCount = 0;
  let authRequired = false;
  let lastErrorReason = '';

  const workerCount = Math.max(1, Math.min(Math.floor(concurrency) || 1, ids.length));

  const worker = async (): Promise<void> => {
    while (true) {
      if (authRequired) return;
      const idx = cursor++;
      if (idx >= ids.length) return;
      const id = ids[idx];

      let res: SingleMarkReadResult;
      try {
        res = await markOne(id);
      } catch {
        res = { status: 'error', reason: 'network_error' };
      }

      if (res.status === 'ok') {
        onLocalOptimistic(id, res.usedAt);
        markedCount++;
      } else if (res.status === 'not_found') {
        onLocalOptimistic(id, null);
        markedCount++;
      } else if (res.status === 'auth_required') {
        authRequired = true;
        failedCount++;
      } else {
        failedCount++;
        if (res.reason) {
          lastErrorReason = res.reason;
        }
      }
    }
  };

  await Promise.all(Array.from({ length: workerCount }, () => worker()));

  // Any items never started because auth_required short-circuited are honestly counted as failed.
  const remainingUnstarted = Math.max(0, ids.length - cursor);
  if (remainingUnstarted > 0) {
    failedCount += remainingUnstarted;
  }

  if (failedCount === 0) {
    return { ok: true, markedCount, failedCount: 0 };
  }
  return {
    ok: false,
    markedCount,
    failedCount,
    reason: authRequired ? 'auth_required' : lastErrorReason || 'mark_read_failed',
  };
}
