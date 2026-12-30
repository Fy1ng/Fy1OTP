import assert from 'node:assert/strict';
import test from 'node:test';
import { runGuardedAccountSyncGeneration } from '../src/components/accountSyncUtils.ts';
import type { AccountSyncSession } from '../src/types.ts';

function fakeSession(id: string): AccountSyncSession {
  return {
    syncId: id,
    endpoints: ['http://192.168.1.99:18492'],
    expiresAt: new Date(Date.now() + 90_000).toISOString(),
    ttlSeconds: 90,
    accountCount: 1,
    passwordCount: 1,
    oauthMicrosoftCount: 0,
    oauthGoogleCount: 0,
    qrPayload: JSON.stringify({ v: 1, kind: 'account_sync', syncId: id }),
  };
}

test('runGuardedAccountSyncGeneration cancels late response when user navigated back or changed selection', async () => {
  let seq = 1;
  const cancelled: string[] = [];
  let resolveSlow!: (s: AccountSyncSession) => void;

  const p = runGuardedAccountSyncGeneration(['acc-A'], {
    createSession: () => new Promise<AccountSyncSession>((r) => { resolveSlow = r; }),
    renderQr: async () => 'data:image/png;base64,AAA',
    cancelSession: async (id) => { cancelled.push(id); },
    isActive: () => seq === 1,
  });

  // User navigates back / switches selection / closes modal before slow createSession returns
  seq = 2;
  resolveSlow(fakeSession('sync_stale_A'));

  const result = await p;
  assert.equal(result.status, 'stale_cancelled');
  assert.deepEqual(cancelled, ['sync_stale_A']);
});

test('runGuardedAccountSyncGeneration cancels session when QR rendering fails or becomes stale during render', async () => {
  const cancelled: string[] = [];

  const qrFail = await runGuardedAccountSyncGeneration(['acc-1'], {
    createSession: async () => fakeSession('sync_qr_fail'),
    renderQr: async () => { throw new Error('canvas failed'); },
    cancelSession: async (id) => { cancelled.push(id); },
    isActive: () => true,
  });
  assert.equal(qrFail.status, 'qr_failed_cancelled');
  assert.deepEqual(cancelled, ['sync_qr_fail']);

  let active = true;
  let resolveQr!: (u: string) => void;
  const p2 = runGuardedAccountSyncGeneration(['acc-2'], {
    createSession: async () => fakeSession('sync_qr_stale'),
    renderQr: () => new Promise<string>((r) => { resolveQr = r; }),
    cancelSession: async (id) => { cancelled.push(id); },
    isActive: () => active,
  });
  await new Promise((r) => setTimeout(r, 5));
  active = false;
  resolveQr('data:image/png;base64,BBB');
  const res2 = await p2;
  assert.equal(res2.status, 'stale_cancelled');
  assert.deepEqual(cancelled, ['sync_qr_fail', 'sync_qr_stale']);
});
