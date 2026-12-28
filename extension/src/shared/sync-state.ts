import type { OTPEntry } from './types';

export interface WSEventEnvelope {
  type: string;
  seq?: number;
  data?: unknown;
  serverTime?: string;
}

export interface ApplyEventResult {
  changed: boolean;
  needsResync: boolean;
  newOtp?: OTPEntry;
  isPong?: boolean;
}

/**
 * Pure, deterministic in-memory OTP sync state machine.
 * Handles:
 * - Full replacement on every WS `snapshot` (including seq=0 omitted by Go omitempty, and server restart seq reset)
 * - Strictly ordered event application with gap detection (`evSeq > lastSeq + 1` -> `needsResync`)
 * - Tracking `account.status` seq increments so non-OTP events never look like gaps
 * - Preventing stale REST responses from overwriting newer WS state
 * - Optimistic `/used` marking without advancing `lastSeq` prematurely
 * - Re-checking `now < expiresAt` on every read
 */
export class OTPSyncState {
  private entries = new Map<string, OTPEntry>();
  private lastSeq = 0;
  private synced = false;
  private configEpoch = 0;

  get seq(): number {
    return this.lastSeq;
  }

  get epoch(): number {
    return this.configEpoch;
  }

  get isSynced(): boolean {
    return this.synced;
  }

  /**
   * Resets all cached state and advances configEpoch so any in-flight REST responses
   * from a previous server configuration are deterministically discarded on arrival.
   */
  reset(): number {
    this.configEpoch++;
    this.entries.clear();
    this.lastSeq = 0;
    this.synced = false;
    return this.configEpoch;
  }

  applySnapshot(items: OTPEntry[] | null | undefined, seq: number | undefined): void {
    this.entries.clear();
    if (Array.isArray(items)) {
      for (const item of items) {
        if (item && typeof item.id === 'string' && item.id) {
          this.entries.set(item.id, { ...item });
        }
      }
    }
    this.lastSeq = normalizeSeq(seq);
    this.synced = true;
  }

  /**
   * Applies a REST `/api/v1/otps` response only when it matches the active server configEpoch
   * AND will not regress newer WS state.
   */
  applyRestSnapshot(
    items: OTPEntry[] | null | undefined,
    seq: number | undefined,
    wsConnected: boolean,
    expectedEpoch: number = this.configEpoch
  ): boolean {
    if (expectedEpoch !== this.configEpoch) {
      return false;
    }
    const restSeq = normalizeSeq(seq);
    if (wsConnected && this.synced && restSeq <= this.lastSeq) {
      return false;
    }
    this.applySnapshot(items, restSeq);
    return true;
  }

  /**
   * Optimistically marks an entry as used after a successful POST /used HTTP response
   * WITHOUT advancing `lastSeq`, so the matching WS `otp.used` event advances `lastSeq` cleanly.
   */
  markUsedLocalOptimistic(id: string, usedAt: string | null | undefined): void {
    const cur = this.entries.get(id);
    if (!cur) return;
    cur.usedAt = usedAt || new Date().toISOString();
  }

  applyEvent(ev: WSEventEnvelope): ApplyEventResult {
    if (!ev || typeof ev.type !== 'string') {
      return { changed: false, needsResync: false };
    }
    if (ev.type === 'pong') {
      return { changed: false, needsResync: false, isPong: true };
    }
    if (ev.type === 'snapshot') {
      const data = ev.data as { otps?: OTPEntry[] } | undefined;
      this.applySnapshot(data?.otps ?? [], ev.seq);
      return { changed: true, needsResync: false };
    }

    const evSeq = normalizeSeq(ev.seq);
    if (!this.synced) {
      return { changed: false, needsResync: true };
    }
    if (evSeq === 0) {
      return { changed: false, needsResync: false };
    }
    if (evSeq <= this.lastSeq) {
      // Stale or duplicate event already covered by snapshot or prior message.
      return { changed: false, needsResync: false };
    }
    if (evSeq > this.lastSeq + 1) {
      // Missed one or more monotonic events -> caller must resync from server.
      return { changed: false, needsResync: true };
    }

    // Exact next event in order: advance seq and apply mutation.
    this.lastSeq = evSeq;

    switch (ev.type) {
      case 'otp.new': {
        const entry = ev.data as OTPEntry | undefined;
        if (entry && entry.id) {
          this.entries.set(entry.id, { ...entry });
          return { changed: true, needsResync: false, newOtp: { ...entry } };
        }
        return { changed: false, needsResync: false };
      }
      case 'otp.used': {
        const d = ev.data as { id?: string; usedAt?: string | null } | undefined;
        if (d?.id) {
          const cur = this.entries.get(d.id);
          if (cur) {
            cur.usedAt = d.usedAt ?? new Date().toISOString();
            return { changed: true, needsResync: false };
          }
        }
        return { changed: false, needsResync: false };
      }
      case 'otp.deleted': {
        const d = ev.data as { id?: string } | undefined;
        if (d?.id && this.entries.delete(d.id)) {
          return { changed: true, needsResync: false };
        }
        return { changed: false, needsResync: false };
      }
      case 'otp.cleared': {
        const had = this.entries.size > 0;
        this.entries.clear();
        return { changed: had, needsResync: false };
      }
      case 'account.status': {
        // Consumes monotonic hub seq without mutating OTP list.
        return { changed: false, needsResync: false };
      }
      default:
        return { changed: false, needsResync: false };
    }
  }

  pruneExpired(nowMs: number = Date.now()): boolean {
    let removed = false;
    for (const [id, entry] of this.entries) {
      const exp = Date.parse(entry.expiresAt);
      if (!Number.isFinite(exp) || nowMs >= exp) {
        this.entries.delete(id);
        removed = true;
      }
    }
    return removed;
  }

  getById(id: string, nowMs: number = Date.now()): OTPEntry | null {
    const entry = this.entries.get(id);
    if (!entry) return null;
    const exp = Date.parse(entry.expiresAt);
    if (!Number.isFinite(exp) || nowMs >= exp) {
      this.entries.delete(id);
      return null;
    }
    return { ...entry };
  }

  getActiveUnused(nowMs: number = Date.now()): OTPEntry[] {
    this.pruneExpired(nowMs);
    const out: OTPEntry[] = [];
    for (const entry of this.entries.values()) {
      if (entry.usedAt === null) {
        out.push({ ...entry });
      }
    }
    out.sort((a, b) => Date.parse(b.receivedAt) - Date.parse(a.receivedAt));
    return out;
  }
}

function normalizeSeq(seq: number | undefined): number {
  if (typeof seq !== 'number' || !Number.isFinite(seq) || seq < 0) {
    return 0;
  }
  return Math.floor(seq);
}
