import { describe, expect, it, vi } from 'vitest';
import { LanDiscoveryController, type LanControllerDeps } from '../src/options/lan-controller';
import type { DiscoveredServer } from '../src/options/lan-scanner';

function createDeferred<T>() {
  let resolve!: (value: T) => void;
  let reject!: (reason?: unknown) => void;
  const promise = new Promise<T>((res, rej) => {
    resolve = res;
    reject = rej;
  });
  return { promise, resolve, reject };
}

function makeHarness(overrides: Partial<LanControllerDeps> = {}) {
  let urlInput = 'http://192.168.1.10:18492';
  let lastSavedUrl = 'http://192.168.1.10:18492';
  let customPrefix = '';
  let secretDraft = 'old-secret';
  let statusText = '';
  let busy = false;
  let permDialogOpen = false;
  let candidates: DiscoveredServer[] = [];

  const saveSelectedUrl = vi.fn(async (opts: {
    allowPermissionPrompt: boolean;
    isStillValid: () => boolean;
    silentDiscoveryGuard?: { expectedServerUrl: string };
  }) => {
    if (!opts.isStillValid()) return false;
    lastSavedUrl = urlInput;
    return true;
  });
  const showGrantBanner = vi.fn();

  const deps: LanControllerDeps = {
    getServerUrlInput: () => urlInput,
    setServerUrlInput: (u) => {
      urlInput = u;
    },
    clearSecretDraft: () => {
      secretDraft = '';
    },
    getLastSavedUrl: () => lastSavedUrl,
    getCustomPrefixInput: () => customPrefix,
    setBusyUI: (b) => {
      busy = b;
    },
    setBoxVisible: vi.fn(),
    setCustomRowVisible: vi.fn(),
    setStatusText: (t) => {
      statusText = t;
    },
    renderCandidates: (items) => {
      candidates = items;
    },
    openPermDialog: () => {
      permDialogOpen = true;
    },
    closePermDialog: () => {
      permDialogOpen = false;
    },
    showGrantBanner,
    hasHostPermission: vi.fn(async (raw) => ({ ok: true as const, origin: new URL(raw).origin })),
    requestHostPermission: vi.fn(async () => ({ ok: true as const })),
    hasBroadHttpPermission: vi.fn(async () => false),
    requestBroadHttpPermission: vi.fn(async () => true),
    getAllGrantedOrigins: vi.fn(async () => []),
    loadLoopbackSecret: vi.fn(async () => ''),
    getLiveState: vi.fn(async () => ({ connectionState: 'disconnected' as const, serverUrl: lastSavedUrl })),
    saveSelectedUrl,
    tier1Fn: vi.fn(async () => ({ items: [], loopbackOnline: false, aborted: false })),
    tier2Fn: vi.fn(async () => ({ items: [], scannedPrefixes: ['192.168.1'], aborted: false })),
    ...overrides,
  };

  const controller = new LanDiscoveryController(deps);
  return {
    controller,
    deps,
    saveSelectedUrl,
    showGrantBanner,
    getState: () => ({ urlInput, lastSavedUrl, secretDraft, statusText, busy, permDialogOpen, candidates }),
    setCustomPrefix: (p: string) => {
      customPrefix = p;
    },
  };
}

describe('LanDiscoveryController state & async cancellation invariants', () => {
  it('never runs silent discovery on auth_required, permission_required, connecting, or connected', async () => {
    const localHit: DiscoveredServer = {
      url: 'http://127.0.0.1:18492',
      ip: '127.0.0.1',
      port: 18492,
      version: '0.1.0',
      authRequired: false,
      source: 'loopback',
    };
    const tier1Fn = vi.fn(async () => ({ items: [localHit], loopbackOnline: true, aborted: false }));

    for (const nonDisconnected of ['auth_required', 'permission_required', 'connecting', 'connected'] as const) {
      const h = makeHarness({ tier1Fn });
      await h.controller.runSilentOnOpen(nonDisconnected, 'http://192.168.1.10:18492');
      expect(tier1Fn).not.toHaveBeenCalled();
      expect(h.saveSelectedUrl).not.toHaveBeenCalled();
      expect(h.getState().urlInput).toBe('http://192.168.1.10:18492');
      expect(h.getState().secretDraft).toBe('old-secret');
    }
  });

  it('aborts silent auto-select if connection recovers or serverUrl changes while Tier 1 scan is in flight', async () => {
    const localHit: DiscoveredServer = {
      url: 'http://127.0.0.1:18492',
      ip: '127.0.0.1',
      port: 18492,
      version: '0.1.0',
      authRequired: false,
      source: 'loopback',
    };
    const tier1Def = createDeferred<{ items: DiscoveredServer[]; loopbackOnline: boolean; aborted: boolean }>();

    // Case A: connection recovers to 'connected' during silent scan
    const hRecovered = makeHarness({
      tier1Fn: () => tier1Def.promise,
      getLiveState: vi.fn(async () => ({
        connectionState: 'connected' as const,
        serverUrl: 'http://192.168.1.10:18492',
      })),
    });
    const runPromise = hRecovered.controller.runSilentOnOpen('disconnected', 'http://192.168.1.10:18492');
    tier1Def.resolve({ items: [localHit], loopbackOnline: true, aborted: false });
    await runPromise;

    expect(hRecovered.saveSelectedUrl).not.toHaveBeenCalled();
    expect(hRecovered.getState().urlInput).toBe('http://192.168.1.10:18492');

    // Case B: serverUrl changed from another tab/popup during silent scan
    const hChanged = makeHarness({
      tier1Fn: vi.fn(async () => ({ items: [localHit], loopbackOnline: true, aborted: false })),
      getLiveState: vi.fn(async () => ({
        connectionState: 'disconnected' as const,
        serverUrl: 'http://192.168.1.99:18492',
      })),
    });
    await hChanged.controller.runSilentOnOpen('disconnected', 'http://192.168.1.10:18492');
    expect(hChanged.saveSelectedUrl).not.toHaveBeenCalled();
    expect(hChanged.getState().urlInput).toBe('http://192.168.1.10:18492');
  });

  it('prevents stale hasBroadHttpPermission check from launching Tier 2 or opening modal after cancel/edit', async () => {
    const permDef = createDeferred<boolean>();
    const tier2Fn = vi.fn(async () => ({ items: [], scannedPrefixes: ['192.168.10'], aborted: false }));
    const h = makeHarness({
      hasBroadHttpPermission: () => permDef.promise,
      tier2Fn,
    });
    h.setCustomPrefix('192.168.10');

    const p = h.controller.onScanSubnetClick();
    // User edits URL / cancels while hasBroadHttpPermission() is still pending
    h.controller.cancel(false);
    permDef.resolve(true);
    await p;

    expect(tier2Fn).not.toHaveBeenCalled();
    expect(h.getState().permDialogOpen).toBe(false);
    expect(h.getState().busy).toBe(false);
  });

  it('prevents stale requestBroadHttpPermission resolution from starting Tier 2 after cancel', async () => {
    const reqDef = createDeferred<boolean>();
    const tier2Fn = vi.fn(async () => ({ items: [], scannedPrefixes: ['192.168.1'], aborted: false }));
    const h = makeHarness({
      hasBroadHttpPermission: vi.fn(async () => false),
      requestBroadHttpPermission: () => reqDef.promise,
      tier2Fn,
    });

    // Trigger manual scan -> Tier 1 returns 0 -> opens permission dialog bound to seq
    await h.controller.onScanButtonClick();
    expect(h.getState().permDialogOpen).toBe(true);

    // User clicks confirm -> awaits Chrome permission prompt -> cancels/edits URL before prompt resolves
    const confirmPromise = h.controller.onPermDialogConfirm();
    h.controller.cancel(false);
    reqDef.resolve(true);
    await confirmPromise;

    expect(tier2Fn).not.toHaveBeenCalled();
    expect(h.getState().busy).toBe(false);
  });

  it('prevents stale candidate apply from overwriting URL or saving if canceled while checking host permission', async () => {
    const lanHit: DiscoveredServer = {
      url: 'http://192.168.1.55:18492',
      ip: '192.168.1.55',
      port: 18492,
      version: '0.1.0',
      authRequired: false,
      source: 'subnet',
    };
    const hostPermDef = createDeferred<{ ok: true; origin: string }>();
    const h = makeHarness({
      tier1Fn: vi.fn(async () => ({ items: [lanHit], loopbackOnline: false, aborted: false })),
      hasHostPermission: () => hostPermDef.promise,
    });

    const scanPromise = h.controller.onScanButtonClick();
    // Wait a microtask so tier1 finishes and applyCandidate awaits hasHostPermission
    await Promise.resolve();
    await Promise.resolve();
    await Promise.resolve();

    // User manually edits URL / cancels while hasHostPermission is pending
    h.controller.cancel(false);
    hostPermDef.resolve({ ok: true, origin: 'http://192.168.1.55:18492' });
    await scanPromise;

    expect(h.saveSelectedUrl).not.toHaveBeenCalled();
    expect(h.getState().urlInput).toBe('http://192.168.1.10:18492');
  });

  it('passes silentDiscoveryGuard to SW atomic write and propagates cancellation through saveSelectedUrl', async () => {
    const localHit: DiscoveredServer = {
      url: 'http://127.0.0.1:18492',
      ip: '127.0.0.1',
      port: 18492,
      version: '0.1.0',
      authRequired: false,
      source: 'loopback',
    };
    const savePermDef = createDeferred<void>();
    const captured: { isStillValid?: () => boolean; guard?: { expectedServerUrl: string } } = {};
    const swCommitSpy = vi.fn();

    const h = makeHarness({
      tier1Fn: vi.fn(async () => ({ items: [localHit], loopbackOnline: true, aborted: false })),
      saveSelectedUrl: vi.fn(async (opts) => {
        captured.isStillValid = opts.isStillValid;
        captured.guard = opts.silentDiscoveryGuard;
        await savePermDef.promise;
        if (!opts.isStillValid()) return false;
        swCommitSpy();
        return true;
      }),
    });

    const p = h.controller.runSilentOnOpen('disconnected', 'http://192.168.1.10:18492');
    // Wait until saveSelectedUrl is awaiting its internal permission check
    for (let i = 0; i < 6; i++) await Promise.resolve();
    expect(captured.guard).toEqual({ expectedServerUrl: 'http://192.168.1.10:18492' });
    expect(captured.isStillValid?.()).toBe(true);

    // User cancels/edits URL while saveSelectedUrl is awaiting permission -> isStillValid flips false immediately!
    h.controller.cancel(false);
    expect(captured.isStillValid?.()).toBe(false);
    savePermDef.resolve();
    await p;

    expect(swCommitSpy).not.toHaveBeenCalled();
    expect(h.getState().statusText).toBe('');
  });
});
