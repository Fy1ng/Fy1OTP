import type { AccountSyncSession } from '../types';

export interface SyncSessionRunnerDeps {
  createSession: (ids: string[]) => Promise<AccountSyncSession>;
  renderQr: (payload: string) => Promise<string>;
  cancelSession: (syncId: string) => Promise<unknown>;
  isActive: () => boolean;
}

export type SyncSessionRunResult =
  | { status: 'committed'; session: AccountSyncSession; qrDataUrl: string }
  | { status: 'stale_cancelled'; cancelledSyncId: string }
  | { status: 'qr_failed_cancelled'; cancelledSyncId: string; error: unknown };

/**
 * Executes a guarded one-time sync session creation + QR render sequence.
 * Guarantees that if the request becomes stale (user navigated back, edited selection,
 * started another generation, or closed the modal) OR QR rendering fails, any newly
 * created server session is immediately cancelled so no orphan secret session remains active.
 */
export async function runGuardedAccountSyncGeneration(
  accountIds: string[],
  deps: SyncSessionRunnerDeps
): Promise<SyncSessionRunResult> {
  const session = await deps.createSession(accountIds);
  if (!deps.isActive()) {
    void deps.cancelSession(session.syncId).catch(() => {});
    return { status: 'stale_cancelled', cancelledSyncId: session.syncId };
  }

  let qrDataUrl: string;
  try {
    qrDataUrl = await deps.renderQr(session.qrPayload);
  } catch (error) {
    void deps.cancelSession(session.syncId).catch(() => {});
    return { status: 'qr_failed_cancelled', cancelledSyncId: session.syncId, error };
  }

  if (!deps.isActive()) {
    void deps.cancelSession(session.syncId).catch(() => {});
    return { status: 'stale_cancelled', cancelledSyncId: session.syncId };
  }

  return { status: 'committed', session, qrDataUrl };
}
