import { describe, expect, it } from 'vitest';
import { OTPSyncState } from '../src/shared/sync-state';
import type { OTPEntry } from '../src/shared/types';

function entry(id: string, overrides: Partial<OTPEntry> = {}): OTPEntry {
  const now = Date.now();
  return {
    id,
    dedupeKey: `k:${id}`,
    code: '654321',
    channel: 'email',
    sourceLabel: 'Gmail',
    issuer: 'GitHub',
    domainHints: ['github.com'],
    sender: 'noreply@github.com',
    snippet: '',
    redacted: false,
    simulated: false,
    receivedAt: new Date(now - 2_000).toISOString(),
    expiresAt: new Date(now + 120_000).toISOString(),
    usedAt: null,
    ...overrides,
  };
}

describe('OTPSyncState', () => {
  it('handles missing seq=0 in snapshot, filters already-used & expired items, and tracks account.status seq', () => {
    const st = new OTPSyncState();
    const now = Date.now();
    const usedItem = entry('used_1', { usedAt: new Date(now - 1000).toISOString() });
    const expiredItem = entry('exp_1', { expiresAt: new Date(now - 1000).toISOString() });
    const liveItem = entry('live_1');

    // Go omitempty omits seq when seq == 0
    const snapRes = st.applyEvent({
      type: 'snapshot',
      data: { otps: [usedItem, expiredItem, liveItem] },
    });
    expect(snapRes.changed).toBe(true);
    expect(snapRes.needsResync).toBe(false);
    expect(st.seq).toBe(0);
    expect(st.getActiveUnused(now).map((e) => e.id)).toEqual(['live_1']);

    // account.status advances global hub seq to 1 without mutating OTP list
    const accRes = st.applyEvent({ type: 'account.status', seq: 1, data: {} });
    expect(accRes.needsResync).toBe(false);
    expect(accRes.changed).toBe(false);
    expect(st.seq).toBe(1);

    // Next otp.new with seq=2 applies cleanly without false gap
    const newRes = st.applyEvent({ type: 'otp.new', seq: 2, data: entry('live_2') });
    expect(newRes.needsResync).toBe(false);
    expect(newRes.changed).toBe(true);
    expect(st.seq).toBe(2);
    expect(st.getActiveUnused(now).length).toBe(2);
  });

  it('detects sequence gaps and resets cleanly on fresh snapshot after server restart', () => {
    const st = new OTPSyncState();
    st.applySnapshot([entry('a')], 10);

    // Gap: seq jumps from 10 -> 12
    const gap = st.applyEvent({ type: 'otp.new', seq: 12, data: entry('b') });
    expect(gap.needsResync).toBe(true);
    expect(st.seq).toBe(10);

    // Server restarts -> new snapshot starts at seq=0 and fully replaces old state
    st.applyEvent({ type: 'snapshot', seq: 0, data: { otps: [entry('fresh')] } });
    expect(st.seq).toBe(0);
    expect(st.getActiveUnused().map((e) => e.id)).toEqual(['fresh']);
  });

  it('prevents stale REST responses from overwriting newer WS state and keeps optimistic /used seq-neutral', () => {
    const st = new OTPSyncState();
    st.applySnapshot([entry('a')], 5);

    // Stale REST response (seq=4) while WS is connected MUST be ignored
    expect(st.applyRestSnapshot([entry('old')], 4, true)).toBe(false);
    expect(st.getActiveUnused().map((e) => e.id)).toEqual(['a']);

    // Optimistic /used marks locally WITHOUT advancing seq
    st.markUsedLocalOptimistic('a', new Date().toISOString());
    expect(st.seq).toBe(5);
    expect(st.getActiveUnused()).toEqual([]);

    // Matching WS otp.used (seq=6) advances seq cleanly with zero gap
    const wsUsed = st.applyEvent({ type: 'otp.used', seq: 6, data: { id: 'a', usedAt: new Date().toISOString() } });
    expect(wsUsed.needsResync).toBe(false);
    expect(st.seq).toBe(6);
  });

  it('discards late high-seq REST responses from a previous server configEpoch after switching servers', () => {
    const st = new OTPSyncState();
    const oldEpoch = st.epoch;
    st.applySnapshot([entry('old_server_otp')], 50);

    // User switches server -> reset advances configEpoch; new server connects at seq=1.
    const newEpoch = st.reset();
    expect(newEpoch).toBeGreaterThan(oldEpoch);
    st.applyEvent({ type: 'snapshot', seq: 1, data: { otps: [entry('new_server_otp')] } });

    // Late REST response from old server arrives with higher seq=99 -> MUST be discarded!
    const applied = st.applyRestSnapshot([entry('stale_old_otp')], 99, true, oldEpoch);
    expect(applied).toBe(false);
    expect(st.seq).toBe(1);
    expect(st.getActiveUnused().map((e) => e.id)).toEqual(['new_server_otp']);

    // Subsequent new-server WS event seq=2 applies cleanly without false gap.
    const ev2 = st.applyEvent({ type: 'otp.new', seq: 2, data: entry('new_server_otp_2') });
    expect(ev2.needsResync).toBe(false);
    expect(ev2.changed).toBe(true);
    expect(st.seq).toBe(2);
    expect(st.getActiveUnused().length).toBe(2);
  });
});
