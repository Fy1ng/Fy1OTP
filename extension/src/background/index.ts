import {
  evaluateDomainMatch,
  isHostDisabled,
  normalizeHostname,
  parseAndValidateServerUrl,
  selectZeroConfirmCandidate,
  toDesensitizedCandidate,
} from '../shared/domain';
import { setActiveLanguage, t } from '../shared/i18n';
import {
  shouldOpenWelcomeOnInstall,
  shouldShowClientInstallPrompt,
} from '../shared/onboarding';
import {
  hardenSessionStorageAccess,
  loadOnboardingState,
  loadSessionSecret,
  loadSettings,
  saveSettingsWithSecretHygiene,
  updateOnboardingState,
} from '../shared/storage';
import { markOtpsReadBatch, normalizeMarkReadIds, type SingleMarkReadResult } from '../shared/mark-read';
import {
  buildClientPresenceFrame,
  canMutateTrackedFrame,
  detectBrowserFamily,
  isWindowActivelyFocused,
} from '../shared/presence';
import { copyTextDirectlyInContext, isTrustedExtensionSender } from '../shared/runtime-compat';
import { getActionIconPaths, resolveExtensionIndicatorStatus } from '../shared/status-indicator';
import { OTPSyncState } from '../shared/sync-state';
import type {
  ClaimOTPResponse,
  ContentStateResponse,
  ContentToSWMessage,
  DesensitizedCandidate,
  ExtensionSettings,
  MarkReadBatchResponse,
  OTPEntry,
  OnboardingState,
  PopupStateResponse,
  SWToContentMessage,
  StatusSnapshot,
  TestConnectionResponse,
  TrustedUIToSWMessage,
} from '../shared/types';
import { Fy1WSClient } from './ws-client';

const KEEPALIVE_ALARM = 'fy1otp-sw-keepalive';
const CONTEXT_MENU_FILL_ID = 'fy1otp-fill-focused';
const OFFSCREEN_PATH = 'offscreen.html';
const WELCOME_PATH = 'welcome.html';

const syncState = new OTPSyncState();
const autoCopiedOtpIds = new Set<string>();
let cachedSettings: ExtensionSettings | null = null;
let cachedOnboarding: OnboardingState | null = null;
let restSnapshotAbort: AbortController | null = null;
let settingsWriteQueue: Promise<unknown> = Promise.resolve();
let onboardingWriteQueue: Promise<unknown> = Promise.resolve();
let creatingOffscreen: Promise<void> | null = null;

function enqueueSettingsWrite<T>(fn: () => Promise<T>): Promise<T> {
  const run = settingsWriteQueue.then(fn, fn);
  settingsWriteQueue = run.then(
    () => undefined,
    () => undefined
  );
  return run;
}

function enqueueOnboardingWrite<T>(fn: () => Promise<T>): Promise<T> {
  const run = onboardingWriteQueue.then(fn, fn);
  onboardingWriteQueue = run.then(
    () => undefined,
    () => undefined
  );
  return run;
}

async function getOnboardingCached(): Promise<OnboardingState> {
  if (!cachedOnboarding) {
    cachedOnboarding = await loadOnboardingState();
  }
  return cachedOnboarding;
}

async function patchOnboarding(patch: Partial<OnboardingState>): Promise<OnboardingState> {
  return enqueueOnboardingWrite(async () => {
    const next = await updateOnboardingState(patch);
    cachedOnboarding = next;
    return next;
  });
}

async function markEverConnectedAndBroadcast(): Promise<void> {
  const cur = await getOnboardingCached();
  if (cur.hasEverConnected) return;
  await patchOnboarding({ hasEverConnected: true });
  await pushUpdatesToTrackedFrames();
  notifyOpenPopups();
}

async function openOrFocusWelcomeTab(): Promise<void> {
  const welcomeUrl = chrome.runtime.getURL(WELCOME_PATH);
  try {
    const existing = await chrome.tabs.query({ url: welcomeUrl });
    const target = existing[0];
    if (target?.id !== undefined) {
      await chrome.tabs.update(target.id, { active: true });
      if (target.windowId !== undefined && chrome.windows?.update) {
        await chrome.windows.update(target.windowId, { focused: true }).catch(() => undefined);
      }
      return;
    }
  } catch {
    // Fall back to opening a fresh tab
  }
  await chrome.tabs.create({ url: welcomeUrl });
}
let offscreenIdleTimer: ReturnType<typeof setTimeout> | null = null;
let offscreenOpQueue: Promise<void> = Promise.resolve();

async function ensureOffscreenDocument(): Promise<boolean> {
  if (!chrome.offscreen?.createDocument) return false;
  const offscreenUrl = chrome.runtime.getURL(OFFSCREEN_PATH);
  try {
    if (typeof chrome.runtime.getContexts === 'function') {
      const existing = await chrome.runtime.getContexts({
        contextTypes: ['OFFSCREEN_DOCUMENT' as chrome.runtime.ContextType],
        documentUrls: [offscreenUrl],
      });
      if (existing.length > 0) return true;
    }
  } catch {
    // Fall through to guarded creation
  }
  if (creatingOffscreen) {
    await creatingOffscreen;
    return true;
  }
  creatingOffscreen = (async () => {
    try {
      await chrome.offscreen.createDocument({
        url: OFFSCREEN_PATH,
        reasons: [chrome.offscreen.Reason.CLIPBOARD],
        justification: 'Write newly received Fy1OTP verification code to system clipboard when user enabled auto-copy.',
      });
    } catch (err) {
      const msg = err instanceof Error ? err.message : String(err);
      if (!msg.includes('single offscreen document')) {
        throw err;
      }
    }
  })();
  try {
    await creatingOffscreen;
    return true;
  } catch {
    return false;
  } finally {
    creatingOffscreen = null;
  }
}

function copyTextFromBackground(text: string): Promise<boolean> {
  if (!text) return Promise.resolve(false);
  const run = offscreenOpQueue.then(async (): Promise<boolean> => {
    if (!chrome.offscreen?.createDocument) {
      // Firefox MV3 runs background scripts in an Event Page with DOM + navigator.clipboard.
      return copyTextDirectlyInContext(text);
    }
    if (offscreenIdleTimer !== null) {
      clearTimeout(offscreenIdleTimer);
      offscreenIdleTimer = null;
    }
    const ready = await ensureOffscreenDocument();
    if (!ready) return false;
    try {
      for (let attempt = 0; attempt < 5; attempt++) {
        try {
          const res = (await chrome.runtime.sendMessage({
            target: 'offscreen',
            type: 'OFFSCREEN_COPY',
            text,
          })) as { ok?: boolean } | undefined;
          if (res?.ok) return true;
        } catch {
          // Offscreen document listener may still be finishing startup
        }
        await new Promise((r) => setTimeout(r, 40));
      }
      return false;
    } finally {
      offscreenIdleTimer = setTimeout(() => {
        offscreenIdleTimer = null;
        offscreenOpQueue = offscreenOpQueue.then(async () => {
          if (offscreenIdleTimer !== null) return;
          try {
            await chrome.offscreen?.closeDocument?.();
          } catch {
            // ignore
          }
        });
      }, 15_000);
    }
  });
  offscreenOpQueue = run.then(
    () => undefined,
    () => undefined
  );
  return run;
}

function ensureContextMenus(): void {
  try {
    if (!chrome.contextMenus?.create) return;
    chrome.contextMenus.removeAll(() => {
      void chrome.runtime.lastError;
      chrome.contextMenus.create(
        {
          id: CONTEXT_MENU_FILL_ID,
          title: t('ctxFillLatest'),
          contexts: ['editable', 'page'],
        },
        () => {
          void chrome.runtime.lastError;
        }
      );
    });
  } catch {
    // ignore in restricted environments
  }
}

function notifyOpenPopups(): void {
  try {
    void chrome.runtime.sendMessage({ type: 'SW_POPUP_REFRESH' }).catch(() => {
      // No open popup/options listener — safe to ignore.
    });
  } catch {
    // ignore
  }
}

// Track frames that currently report an OTP field so we can push desensitized updates cleanly
// using strict (tabId, frameId, documentId, origin) identity — NEVER broadcasting blindly across frames.
interface TrackedFrame {
  tabId: number;
  frameId: number;
  documentId?: string;
  origin: string;
  host: string;
  isTopFrame: boolean;
}
const trackedFrames = new Map<string, TrackedFrame>();
const browserFamily = detectBrowserFamily(typeof navigator !== 'undefined' ? navigator.userAgent : '');
let presenceSyncSeq = 0;

function frameKey(tabId: number, frameId: number): string {
  return `${tabId}:${frameId}`;
}

function clearTrackedFramesForTab(tabId: number): void {
  for (const [k, f] of trackedFrames) {
    if (f.tabId === tabId) trackedFrames.delete(k);
  }
}

async function probeTabForLiveOtpField(tabId: number): Promise<boolean> {
  const frameIds: number[] = [0];
  for (const f of trackedFrames.values()) {
    if (f.tabId === tabId && !frameIds.includes(f.frameId)) {
      frameIds.push(f.frameId);
    }
  }
  let foundAny = false;
  for (const fid of frameIds) {
    const key = frameKey(tabId, fid);
    const prev = trackedFrames.get(key);
    try {
      const target: chrome.tabs.MessageSendOptions = { frameId: fid };
      if (prev?.documentId) {
        target.documentId = prev.documentId;
      }
      const res = (await chrome.tabs.sendMessage(
        tabId,
        { type: 'SW_PROBE_OTP_FIELD' } satisfies SWToContentMessage,
        target
      )) as { ok?: boolean; hasOtpField?: boolean } | undefined;
      if (res?.ok && res.hasOtpField) {
        foundAny = true;
      } else if (prev) {
        const cur = trackedFrames.get(key);
        if (cur && canMutateTrackedFrame(cur.documentId, prev.documentId)) {
          trackedFrames.delete(key);
        }
      }
    } catch {
      if (prev) {
        const cur = trackedFrames.get(key);
        if (cur && canMutateTrackedFrame(cur.documentId, prev.documentId)) {
          trackedFrames.delete(key);
        }
      }
    }
  }
  return foundAny;
}

/**
 * Computes authoritative browser focus + active-tab OTP-field presence and pushes it over WS.
 * Uses a monotonic sequence guard so stale async probes never overwrite newer focus/tab transitions.
 */
async function syncBrowserPresence(liveProbe = true): Promise<void> {
  if (!wsClient.isLoopbackOpen) return;
  const seq = ++presenceSyncSeq;

  let focusedWin: chrome.windows.Window | null = null;
  try {
    if (chrome.windows?.getLastFocused) {
      focusedWin = await chrome.windows.getLastFocused({ populate: false });
    }
  } catch {
    focusedWin = null;
  }
  if (seq !== presenceSyncSeq || !wsClient.isLoopbackOpen) return;

  if (!isWindowActivelyFocused(focusedWin) || focusedWin?.id === undefined) {
    wsClient.sendLoopbackPresence(buildClientPresenceFrame(browserFamily, false, false));
    return;
  }

  let activeTab: chrome.tabs.Tab | undefined;
  try {
    const tabs = await chrome.tabs.query({ active: true, windowId: focusedWin.id });
    activeTab = tabs[0];
  } catch {
    activeTab = undefined;
  }
  if (seq !== presenceSyncSeq || !wsClient.isLoopbackOpen) return;

  const parsedOrigin = activeTab?.url ? parseTrustedHttpOrigin(activeTab.url) : null;
  if (!activeTab?.id || !parsedOrigin) {
    wsClient.sendLoopbackPresence(buildClientPresenceFrame(browserFamily, true, false));
    return;
  }

  const settings = await getSettingsCached();
  if (seq !== presenceSyncSeq || !wsClient.isLoopbackOpen) return;
  if (isHostDisabled(parsedOrigin.host, settings.disabledHosts)) {
    wsClient.sendLoopbackPresence(buildClientPresenceFrame(browserFamily, true, false));
    return;
  }

  let hasOtpField = false;
  if (liveProbe) {
    hasOtpField = await probeTabForLiveOtpField(activeTab.id);
    if (seq !== presenceSyncSeq || !wsClient.isLoopbackOpen) return;
  } else {
    for (const f of trackedFrames.values()) {
      if (f.tabId === activeTab.id) {
        hasOtpField = true;
        break;
      }
    }
  }

  wsClient.sendLoopbackPresence(buildClientPresenceFrame(browserFamily, true, hasOtpField));
}

async function getSettingsCached(): Promise<ExtensionSettings> {
  if (!cachedSettings) {
    cachedSettings = await loadSettings();
    setActiveLanguage(cachedSettings.language);
  }
  return cachedSettings;
}

const wsClient = new Fy1WSClient({
  getConfig: async () => {
    const settings = await getSettingsCached();
    const parsed = parseAndValidateServerUrl(settings.serverUrl);
    const sessionSecret = parsed.ok ? await loadSessionSecret(parsed.origin) : '';
    return { serverUrl: settings.serverUrl, sessionSecret };
  },
  onStateChange: () => {
    void refreshBadge();
    void pushUpdatesToTrackedFrames();
    notifyOpenPopups();
  },
  onConnected: () => {
    void markEverConnectedAndBroadcast();
    void syncBrowserPresence(true);
  },
  onHeartbeat: () => {
    void syncBrowserPresence(true);
  },
  onEvent: (ev) => {
    const res = syncState.applyEvent(ev);
    if (res.needsResync) {
      // Detected sequence gap: reconnect cleanly to pull an authoritative fresh snapshot.
      wsClient.reconnectNow();
      return;
    }
    if (res.changed) {
      if (
        res.newOtp &&
        !res.newOtp.simulated &&
        !res.newOtp.usedAt &&
        Date.now() < Date.parse(res.newOtp.expiresAt) &&
        !autoCopiedOtpIds.has(res.newOtp.id)
      ) {
        const freshId = res.newOtp.id;
        const freshCode = res.newOtp.code;
        autoCopiedOtpIds.add(freshId);
        if (autoCopiedOtpIds.size > 128) {
          const first = autoCopiedOtpIds.values().next().value;
          if (first) autoCopiedOtpIds.delete(first);
        }
        void getSettingsCached().then((settings) => {
          if (settings.autoCopyNewOtp && freshCode) {
            void copyTextFromBackground(freshCode).then((ok) => {
              if (!ok) {
                console.warn('[Fy1OTP] Background auto-copy did not succeed');
              }
            });
          }
        });
      }
      void refreshBadge();
      void pushUpdatesToTrackedFrames();
      notifyOpenPopups();
    }
  },
});

async function initServiceWorker(): Promise<void> {
  await hardenSessionStorageAccess();
  cachedSettings = await loadSettings();
  cachedOnboarding = await loadOnboardingState();
  setActiveLanguage(cachedSettings.language);
  ensureKeepaliveAlarm();
  ensureContextMenus();
  wsClient.ensureConnected();
  await refreshBadge();
}

function ensureKeepaliveAlarm(): void {
  try {
    chrome.alarms.get(KEEPALIVE_ALARM, (existing) => {
      if (!existing) {
        chrome.alarms.create(KEEPALIVE_ALARM, { periodInMinutes: 1 });
      }
    });
  } catch {
    // ignore in non-alarm environments
  }
}

chrome.runtime.onInstalled.addListener((details) => {
  void (async () => {
    await initServiceWorker();
    const onboarding = await getOnboardingCached();
    if (shouldOpenWelcomeOnInstall(details, onboarding.welcomeOpened)) {
      await patchOnboarding({ welcomeOpened: true });
      await openOrFocusWelcomeTab();
    }
  })();
});

chrome.runtime.onStartup.addListener(() => {
  void initServiceWorker();
});

chrome.alarms.onAlarm.addListener((alarm) => {
  if (alarm.name === KEEPALIVE_ALARM) {
    if (syncState.pruneExpired()) {
      void pushUpdatesToTrackedFrames();
    }
    void refreshBadge();
    wsClient.ensureConnected();
  }
});

chrome.tabs.onRemoved.addListener((tabId) => {
  clearTrackedFramesForTab(tabId);
  void syncBrowserPresence(true);
});

chrome.tabs.onReplaced?.addListener((_addedTabId, removedTabId) => {
  clearTrackedFramesForTab(removedTabId);
  void syncBrowserPresence(true);
});

chrome.tabs.onActivated?.addListener(() => {
  void syncBrowserPresence(true);
});

chrome.tabs.onUpdated?.addListener((tabId, changeInfo, tab) => {
  if (changeInfo.status === 'loading') {
    clearTrackedFramesForTab(tabId);
    if (tab?.active) {
      void syncBrowserPresence(false);
    }
  } else if (changeInfo.status === 'complete' && tab?.active) {
    void syncBrowserPresence(true);
  }
});

chrome.windows?.onFocusChanged?.addListener((windowId) => {
  if (windowId === chrome.windows.WINDOW_ID_NONE) {
    presenceSyncSeq++;
    wsClient.sendLoopbackPresence(buildClientPresenceFrame(browserFamily, false, false));
    return;
  }
  void syncBrowserPresence(true);
});

async function sendManualFillToTab(
  tabId: number,
  msg: Extract<SWToContentMessage, { type: 'SW_TRIGGER_MANUAL_FILL' }>,
  preferredFrameId?: number
): Promise<{ ok: boolean; error?: string }> {
  const candidateFrameIds: number[] = [];
  if (typeof preferredFrameId === 'number') {
    candidateFrameIds.push(preferredFrameId);
  }
  if (!candidateFrameIds.includes(0)) {
    candidateFrameIds.push(0);
  }
  for (const frame of trackedFrames.values()) {
    if (frame.tabId === tabId && !candidateFrameIds.includes(frame.frameId)) {
      candidateFrameIds.push(frame.frameId);
    }
  }

  let lastError = t('bgErrNoFieldInTab');
  for (const fid of candidateFrameIds) {
    try {
      const res = (await chrome.tabs.sendMessage(tabId, msg, { frameId: fid })) as
        | { ok?: boolean; error?: string }
        | undefined;
      if (res?.ok) {
        return { ok: true };
      }
      if (res?.error) {
        lastError = res.error;
      }
    } catch {
      // Frame may not have content script injected
    }
  }
  return { ok: false, error: lastError };
}

chrome.contextMenus?.onClicked.addListener((info, tab) => {
  if (info.menuItemId !== CONTEXT_MENU_FILL_ID || tab?.id === undefined) return;
  void (async () => {
    wsClient.ensureConnected();
    await fetchRestSnapshotIfDisconnected(false);
    await sendManualFillToTab(
      tab.id!,
      {
        type: 'SW_TRIGGER_MANUAL_FILL',
        preferFocused: true,
        directFillLatest: true,
      },
      info.frameId
    );
  })();
});

chrome.commands.onCommand.addListener((command) => {
  if (command !== 'fill-latest-otp') return;
  void (async () => {
    wsClient.ensureConnected();
    const [tab] = await chrome.tabs.query({ active: true, currentWindow: true });
    if (!tab?.id) return;
    await sendManualFillToTab(tab.id, {
      type: 'SW_TRIGGER_MANUAL_FILL',
      preferFocused: true,
    });
  })();
});

async function refreshBadge(): Promise<void> {
  try {
    const active = syncState.getActiveUnused();
    const indicatorStatus = resolveExtensionIndicatorStatus(wsClient.state, active.length);
    if (typeof chrome.action?.setIcon === 'function') {
      await chrome.action.setIcon({ path: getActionIconPaths(indicatorStatus) });
    }
    if (wsClient.state === 'auth_required' || wsClient.state === 'permission_required') {
      await chrome.action.setBadgeText({ text: '!' });
      await chrome.action.setBadgeBackgroundColor({ color: '#b45309' });
      return;
    }
    if (active.length > 0) {
      await chrome.action.setBadgeText({ text: String(Math.min(active.length, 99)) });
      await chrome.action.setBadgeBackgroundColor({ color: '#ea580c' });
    } else {
      await chrome.action.setBadgeText({ text: '' });
    }
  } catch {
    // ignore action badge / icon errors
  }
}

function parseTrustedHttpOrigin(rawOrigin: string | undefined): { origin: string; host: string } | null {
  if (!rawOrigin || rawOrigin === 'null') return null;
  try {
    const u = new URL(rawOrigin);
    if (u.protocol !== 'http:' && u.protocol !== 'https:') return null;
    const host = normalizeHostname(u.hostname);
    if (!host) return null;
    return { origin: u.origin, host };
  } catch {
    return null;
  }
}

function validateContentSender(sender: chrome.runtime.MessageSender): TrackedFrame | null {
  if (sender.tab?.id === undefined || sender.frameId === undefined) {
    return null;
  }
  // Strictly use browser-verified sender.origin (never opaque 'null' sandboxed frames, never trust page-reported host).
  const parsed = parseTrustedHttpOrigin(sender.origin);
  if (!parsed) return null;

  return {
    tabId: sender.tab.id,
    frameId: sender.frameId,
    documentId: sender.documentId,
    origin: parsed.origin,
    host: parsed.host,
    isTopFrame: sender.frameId === 0,
  };
}

function isTrustedOptionsOrPopup(sender: chrome.runtime.MessageSender): boolean {
  return isTrustedExtensionSender(sender, chrome.runtime.id, chrome.runtime.getURL(''));
}

function buildDesensitizedForFrame(
  frame: TrackedFrame,
  settings: ExtensionSettings,
  onboarding: OnboardingState,
  tabIsActive: boolean
): ContentStateResponse {
  const siteDisabled = isHostDisabled(frame.host, settings.disabledHosts);
  const showInstallPrompt = shouldShowClientInstallPrompt({
    connectionState: wsClient.state,
    hasEverConnected: onboarding.hasEverConnected,
    serverUrl: settings.serverUrl,
  });
  const unused = syncState.getActiveUnused();
  const scored = unused.map((entry) => ({
    entry,
    match: evaluateDomainMatch(entry, frame.host, settings.allowSpamAutofill),
  }));
  scored.sort((a, b) => {
    if (a.match.score !== b.match.score) return b.match.score - a.match.score;
    return Date.parse(b.entry.receivedAt) - Date.parse(a.entry.receivedAt);
  });

  const candidates: DesensitizedCandidate[] = scored.map(({ entry, match }) =>
    toDesensitizedCandidate(entry, match)
  );

  // Strict security invariant: zero-confirm autofill ONLY allowed in
  // top-level active trusted document! Cross-origin or nested iframes ALWAYS require manual selection.
  const canAutoFillFrame = frame.isTopFrame && tabIsActive && !siteDisabled;
  const autoFillCandidateId =
    canAutoFillFrame && settings.autofillMode === 'auto'
      ? selectZeroConfirmCandidate(
          unused,
          frame.host,
          frame.origin,
          settings.trustedAnyOtpOrigins,
          settings.allowSpamAutofill
        )
      : null;

  return {
    ok: true,
    language: settings.language,
    connectionState: wsClient.state,
    lastError: wsClient.error,
    showInstallPrompt,
    autofillMode: settings.autofillMode,
    autoSubmit: settings.autoSubmit,
    triggerPosition: settings.triggerPosition,
    allowSpamAutofill: settings.allowSpamAutofill,
    siteDisabled,
    canAutoFillFrame,
    candidates,
    autoFillCandidateId,
  };
}

async function pushUpdatesToTrackedFrames(): Promise<void> {
  if (trackedFrames.size === 0) return;
  const settings = await getSettingsCached();
  const onboarding = await getOnboardingCached();
  let activeTabIds = new Set<number>();
  try {
    const activeTabs = await chrome.tabs.query({ active: true });
    activeTabIds = new Set(activeTabs.map((t) => t.id).filter((id): id is number => id !== undefined));
  } catch {
    // ignore
  }

  for (const [key, frame] of Array.from(trackedFrames.entries())) {
    const payload = buildDesensitizedForFrame(frame, settings, onboarding, activeTabIds.has(frame.tabId));
    const msg: SWToContentMessage = {
      type: 'SW_STATE_UPDATE',
      language: payload.language,
      connectionState: payload.connectionState,
      lastError: payload.lastError,
      showInstallPrompt: payload.showInstallPrompt,
      autofillMode: payload.autofillMode,
      autoSubmit: payload.autoSubmit,
      triggerPosition: payload.triggerPosition,
      allowSpamAutofill: payload.allowSpamAutofill,
      siteDisabled: payload.siteDisabled,
      canAutoFillFrame: payload.canAutoFillFrame,
      candidates: payload.candidates,
      autoFillCandidateId: payload.autoFillCandidateId,
    };
    try {
      const target: chrome.tabs.MessageSendOptions = { frameId: frame.frameId };
      if (frame.documentId) {
        target.documentId = frame.documentId;
      }
      await chrome.tabs.sendMessage(frame.tabId, msg, target);
    } catch {
      const current = trackedFrames.get(key);
      if (current && canMutateTrackedFrame(current.documentId, frame.documentId)) {
        trackedFrames.delete(key);
      }
    }
  }
}

async function authedFetch(path: string, init: RequestInit = {}): Promise<Response> {
  const settings = await getSettingsCached();
  const parsed = parseAndValidateServerUrl(settings.serverUrl);
  if (!parsed.ok) {
    throw new Error(parsed.error);
  }
  const secret = await loadSessionSecret(parsed.origin);
  const headers = new Headers(init.headers || {});
  if (secret) {
    headers.set('Authorization', `Bearer ${secret}`);
  }
  return fetch(`${parsed.normalizedUrl}${path}`, {
    ...init,
    headers,
    cache: 'no-store',
    signal: init.signal ?? AbortSignal.timeout(8_000),
  });
}

async function fetchRestSnapshotIfDisconnected(notifyPopups = false): Promise<void> {
  if (wsClient.isOpen && syncState.isSynced) return;
  const epoch = syncState.epoch;
  restSnapshotAbort?.abort();
  const ctrl = new AbortController();
  restSnapshotAbort = ctrl;
  const timeoutId = setTimeout(() => ctrl.abort(), 8_000);
  try {
    const resp = await authedFetch('/api/v1/otps?includeUsed=true', { signal: ctrl.signal });
    if (!resp.ok || epoch !== syncState.epoch) return;
    const data = (await resp.json()) as { seq?: number; items?: OTPEntry[] };
    if (syncState.applyRestSnapshot(data.items ?? [], data.seq, wsClient.isOpen, epoch)) {
      await refreshBadge();
      if (notifyPopups) {
        notifyOpenPopups();
      }
    }
  } catch {
    // Best-effort hydration while WS reconnects or aborted on server switch
  } finally {
    clearTimeout(timeoutId);
    if (restSnapshotAbort === ctrl) {
      restSnapshotAbort = null;
    }
  }
}

async function markSingleOtpOnServer(otpId: string): Promise<SingleMarkReadResult> {
  try {
    const resp = await authedFetch(`/api/v1/otps/${encodeURIComponent(otpId)}/used`, {
      method: 'POST',
    });
    if (resp.status === 404) {
      return { status: 'not_found' };
    }
    if (resp.status === 401 || resp.status === 403) {
      return { status: 'auth_required' };
    }
    if (!resp.ok) {
      return { status: 'error', reason: `server_error_${resp.status}` };
    }
    let usedAt: string | null | undefined;
    try {
      const d = (await resp.json()) as { otp?: OTPEntry };
      usedAt = d.otp?.usedAt;
    } catch {
      // tolerate empty 200 payload
    }
    return { status: 'ok', usedAt };
  } catch {
    return { status: 'error', reason: 'network_error' };
  }
}

async function handleMarkOtpsRead(rawIds?: readonly string[]): Promise<MarkReadBatchResponse> {
  const targetIds =
    rawIds !== undefined
      ? normalizeMarkReadIds(rawIds)
      : syncState.getActiveUnused().map((item) => item.id);
  const res = await markOtpsReadBatch(targetIds, markSingleOtpOnServer, (id, usedAt) => {
    syncState.markUsedLocalOptimistic(id, usedAt);
  });
  if (res.markedCount > 0) {
    await refreshBadge();
    await pushUpdatesToTrackedFrames();
    notifyOpenPopups();
  }
  return res;
}

async function handleContentMarkOtpsRead(
  frame: TrackedFrame,
  rawIds?: readonly string[]
): Promise<MarkReadBatchResponse> {
  const settings = await getSettingsCached();
  if (isHostDisabled(frame.host, settings.disabledHosts)) {
    return { ok: false, markedCount: 0, failedCount: 0, reason: 'site_disabled' };
  }
  const activeUnused = syncState.getActiveUnused();
  const activeIdSet = new Set(activeUnused.map((entry) => entry.id));
  const candidateIds =
    rawIds !== undefined
      ? normalizeMarkReadIds(rawIds).filter((id) => activeIdSet.has(id))
      : activeUnused.map((entry) => entry.id);
  if (candidateIds.length === 0) {
    await pushUpdatesToTrackedFrames();
    return { ok: true, markedCount: 0, failedCount: 0 };
  }
  return handleMarkOtpsRead(candidateIds);
}

async function handleContentClaimOTP(
  frame: TrackedFrame,
  otpId: string,
  mode: 'manual' | 'auto'
): Promise<ClaimOTPResponse> {
  const settings = await getSettingsCached();
  if (isHostDisabled(frame.host, settings.disabledHosts)) {
    return { ok: false, reason: 'site_disabled' };
  }

  // Re-verify freshness & security invariants server-side in SW right before consuming /used.
  const cached = syncState.getById(otpId);
  if (mode === 'auto') {
    if (!frame.isTopFrame) {
      return { ok: false, reason: 'iframe_autofill_forbidden' };
    }
    if (settings.autofillMode !== 'auto') {
      return { ok: false, reason: 'autofill_mode_changed' };
    }
    const unused = syncState.getActiveUnused();
    const eligibleId = selectZeroConfirmCandidate(
      unused,
      frame.host,
      frame.origin,
      settings.trustedAnyOtpOrigins,
      settings.allowSpamAutofill
    );
    if (!eligibleId || eligibleId !== otpId) {
      return { ok: false, reason: 'not_eligible_for_autofill' };
    }
  } else if (cached && Date.now() >= Date.parse(cached.expiresAt)) {
    return { ok: false, reason: 'expired' };
  }

  // Atomically consume via POST /api/v1/otps/{id}/used and return the authoritative `otp.code`
  // directly from the HTTP response (never relying on local WS cache which may already have pruned it).
  try {
    const resp = await authedFetch(`/api/v1/otps/${encodeURIComponent(otpId)}/used`, {
      method: 'POST',
    });
    if (resp.status === 404) {
      return { ok: false, reason: 'not_found_or_expired' };
    }
    if (resp.status === 401 || resp.status === 403) {
      return { ok: false, reason: 'auth_required' };
    }
    if (!resp.ok) {
      return { ok: false, reason: `server_error_${resp.status}` };
    }
    const data = (await resp.json()) as { changed?: boolean; otp?: OTPEntry };
    const entry = data.otp;
    if (!entry || !entry.code) {
      return { ok: false, reason: 'missing_otp_payload' };
    }
    if (Date.now() >= Date.parse(entry.expiresAt)) {
      return { ok: false, reason: 'expired' };
    }

    // Optimistic local mark-used WITHOUT advancing WS seq!
    syncState.markUsedLocalOptimistic(entry.id, entry.usedAt);
    void refreshBadge();

    if (!data.changed) {
      // Already consumed by another tab/device.
      return {
        ok: false,
        changed: false,
        reason: 'already_used',
      };
    }

    return {
      ok: true,
      changed: true,
      code: entry.code,
      issuer: entry.issuer || '',
      sourceLabel: entry.sourceLabel || '',
    };
  } catch {
    return { ok: false, reason: 'network_error' };
  }
}

async function handleTestConnection(
  rawUrl: string,
  sessionSecret?: string
): Promise<TestConnectionResponse> {
  const parsed = parseAndValidateServerUrl(rawUrl);
  if (!parsed.ok) {
    return { ok: false, message: parsed.error };
  }

  if (!parsed.isLoopback && chrome.permissions?.contains) {
    const permitted = await chrome.permissions.contains({ origins: [`${parsed.origin}/*`] });
    if (!permitted) {
      return { ok: false, message: t('testConnNeedPermission') };
    }
  }

  try {
    const hResp = await fetch(`${parsed.normalizedUrl}/api/v1/health`, {
      cache: 'no-store',
      signal: AbortSignal.timeout(6_000),
    });
    if (!hResp.ok) {
      return { ok: false, message: t('testConnHttpFailed', [hResp.status]) };
    }
    const health = (await hResp.json()) as { status?: string; version?: string; authRequired?: boolean };
    const authRequired = Boolean(health.authRequired);

    const effectiveSecret =
      typeof sessionSecret === 'string' && sessionSecret.trim() !== ''
        ? sessionSecret.trim()
        : (await loadSettings()).serverUrl === parsed.normalizedUrl
          ? await loadSessionSecret(parsed.origin)
          : '';

    let wsUrl = parsed.wsBaseUrl;
    if (authRequired) {
      if (!effectiveSecret) {
        return {
          ok: false,
          authRequired: true,
          message: t('testConnNeedSecret'),
        };
      }
      const tResp = await fetch(`${parsed.normalizedUrl}/api/v1/auth/ws-ticket`, {
        method: 'POST',
        cache: 'no-store',
        headers: { Authorization: `Bearer ${effectiveSecret}` },
        signal: AbortSignal.timeout(6_000),
      });
      if (tResp.status === 401 || tResp.status === 403) {
        return { ok: false, authRequired: true, message: t('testConnBadSecret') };
      }
      if (!tResp.ok) {
        return { ok: false, authRequired: true, message: t('testConnTicketError', [tResp.status]) };
      }
      const td = (await tResp.json()) as { ticket?: string };
      if (td.ticket) {
        wsUrl = `${parsed.wsBaseUrl}?ticket=${encodeURIComponent(td.ticket)}`;
      }
    }

    // Verify real WebSocket snapshot handshake end-to-end.
    const wsOk = await new Promise<boolean>((resolve) => {
      let settled = false;
      const done = (ok: boolean) => {
        if (settled) return;
        settled = true;
        resolve(ok);
      };
      const timer = setTimeout(() => {
        try {
          sock.close();
        } catch {
          // ignore
        }
        done(false);
      }, 5_000);
      const sock = new WebSocket(wsUrl);
      sock.onmessage = (ev) => {
        clearTimeout(timer);
        try {
          const msg = JSON.parse(String(ev.data)) as { type?: string };
          sock.close();
          done(msg.type === 'snapshot');
        } catch {
          sock.close();
          done(false);
        }
      };
      sock.onerror = () => {
        clearTimeout(timer);
        done(false);
      };
      sock.onclose = () => {
        clearTimeout(timer);
        done(false);
      };
    });

    if (!wsOk) {
      return {
        ok: false,
        authRequired,
        wsVerified: false,
        message: t('testConnWsFailed'),
      };
    }

    const versionLabel = (health.version || '').trim();
    void markEverConnectedAndBroadcast();
    return {
      ok: true,
      authRequired,
      wsVerified: true,
      version: versionLabel,
      message: authRequired
        ? t('testConnOkAuth', [versionLabel]).replace(/\s+·/, ' ·')
        : t('testConnOkOpen', [versionLabel]).replace(/\s+·/, ' ·'),
    };
  } catch (err) {
    return {
      ok: false,
      message: t('testConnNetworkErr', [
        parsed.normalizedUrl,
        err instanceof Error && err.message ? err.message : t('testConnGenericErr'),
      ]),
    };
  }
}

async function buildPopupState(tabOrigin?: string): Promise<PopupStateResponse> {
  const settings = await getSettingsCached();
  const onboarding = await getOnboardingCached();
  const parsedServer = parseAndValidateServerUrl(settings.serverUrl);
  const sessionSecret = parsedServer.ok ? await loadSessionSecret(parsedServer.origin) : '';
  wsClient.ensureConnected();
  // Only attempt REST catch-up when WS is actively connecting (avoid doomed fetches while known offline/auth-locked).
  if (wsClient.state === 'connecting') {
    await fetchRestSnapshotIfDisconnected(false);
  }

  let activeTabHost = '';
  let activeTabOrigin = '';
  if (tabOrigin) {
    const p = parseTrustedHttpOrigin(tabOrigin);
    if (p) {
      activeTabHost = p.host;
      activeTabOrigin = p.origin;
    }
  } else {
    try {
      const [tab] = await chrome.tabs.query({ active: true, currentWindow: true });
      if (tab?.url) {
        const p = parseTrustedHttpOrigin(tab.url);
        if (p) {
          activeTabHost = p.host;
          activeTabOrigin = p.origin;
        }
      }
    } catch {
      // ignore
    }
  }

  const unused = syncState.getActiveUnused();
  const enriched = unused.map((entry) => {
    const m = evaluateDomainMatch(entry, activeTabHost, settings.allowSpamAutofill);
    return {
      ...entry,
      matchLevel: m.level,
      autoFillTrusted: m.autoFillTrusted,
    };
  });
  enriched.sort((a, b) => {
    const sa = evaluateDomainMatch(a, activeTabHost, settings.allowSpamAutofill).score;
    const sb = evaluateDomainMatch(b, activeTabHost, settings.allowSpamAutofill).score;
    if (sa !== sb) return sb - sa;
    return Date.parse(b.receivedAt) - Date.parse(a.receivedAt);
  });

  const status: StatusSnapshot = {
    connectionState: wsClient.state,
    lastError: wsClient.error,
    serverUrl: settings.serverUrl,
    serverVersion: wsClient.version,
    authRequired: wsClient.isAuthRequired,
    hasSessionSecret: sessionSecret.length > 0,
    hasEverConnected: onboarding.hasEverConnected,
    activeCount: enriched.length,
    lastSeq: syncState.seq,
  };

  return {
    status,
    settings,
    onboarding,
    otps: enriched,
    activeTabHost,
    activeTabOrigin,
    activeTabDisabled: isHostDisabled(activeTabHost, settings.disabledHosts),
  };
}

chrome.runtime.onMessage.addListener((rawMsg: ContentToSWMessage | TrustedUIToSWMessage, sender, sendResponse) => {
  void (async () => {
    try {
      // 1. Content script messages (untrusted web page context -> strict origin/frame validation & desensitized responses)
      if (
        rawMsg.type === 'CONTENT_GET_STATE' ||
        rawMsg.type === 'CONTENT_CLAIM_OTP' ||
        rawMsg.type === 'CONTENT_MARK_READ' ||
        rawMsg.type === 'CONTENT_MARK_ALL_READ' ||
        rawMsg.type === 'CONTENT_OPEN_OPTIONS' ||
        rawMsg.type === 'CONTENT_OPEN_WELCOME'
      ) {
        if (rawMsg.type === 'CONTENT_OPEN_OPTIONS') {
          await chrome.runtime.openOptionsPage();
          sendResponse({ ok: true });
          return;
        }
        if (rawMsg.type === 'CONTENT_OPEN_WELCOME') {
          await openOrFocusWelcomeTab();
          sendResponse({ ok: true });
          return;
        }
        const frame = validateContentSender(sender);
        if (!frame) {
          sendResponse({ ok: false, reason: 'untrusted_frame_origin' });
          return;
        }
        wsClient.ensureConnected();

        if (rawMsg.type === 'CONTENT_GET_STATE') {
          const key = frameKey(frame.tabId, frame.frameId);
          const existing = trackedFrames.get(key);
          if (rawMsg.hasDetectedField) {
            trackedFrames.set(key, frame);
          } else if (existing && canMutateTrackedFrame(existing.documentId, frame.documentId)) {
            trackedFrames.delete(key);
          }
          void syncBrowserPresence(false);
          if (wsClient.state === 'connecting') {
            await fetchRestSnapshotIfDisconnected(true);
          }
          const settings = await getSettingsCached();
          const onboarding = await getOnboardingCached();
          const tabIsActive = Boolean(sender.tab?.active);
          sendResponse(buildDesensitizedForFrame(frame, settings, onboarding, tabIsActive));
          return;
        }

        if (rawMsg.type === 'CONTENT_CLAIM_OTP') {
          const res = await handleContentClaimOTP(frame, rawMsg.otpId, rawMsg.mode);
          sendResponse(res);
          return;
        }

        if (rawMsg.type === 'CONTENT_MARK_READ') {
          const res = await handleContentMarkOtpsRead(frame, [rawMsg.otpId]);
          sendResponse(res);
          return;
        }

        if (rawMsg.type === 'CONTENT_MARK_ALL_READ') {
          const res = await handleContentMarkOtpsRead(frame, rawMsg.otpIds);
          sendResponse(res);
          return;
        }
      }

      // 2. Trusted Extension UI messages (Popup & Options pages ONLY — reject if sent from web content script!)
      if (!isTrustedOptionsOrPopup(sender)) {
        sendResponse({ ok: false, error: 'forbidden_sender' });
        return;
      }

      switch (rawMsg.type) {
        case 'UI_GET_STATE': {
          sendResponse(await buildPopupState(rawMsg.tabOrigin));
          return;
        }
        case 'UI_SAVE_SETTINGS': {
          const result = await enqueueSettingsWrite(async () => {
            if (rawMsg.silentDiscoveryGuard) {
              const cur = await getSettingsCached();
              if (
                wsClient.state !== 'disconnected' ||
                cur.serverUrl !== rawMsg.silentDiscoveryGuard.expectedServerUrl
              ) {
                return { ok: false, error: 'silent_discovery_precondition_failed' };
              }
            }
            const prevUrl = cachedSettings?.serverUrl;
            const prevLanguage = cachedSettings?.language;
            const { settings, originChanged } = await saveSettingsWithSecretHygiene(rawMsg.settings, {
              sessionSecret: rawMsg.sessionSecret,
              clearSecret: rawMsg.clearSecret,
            });
            cachedSettings = settings;
            const languageChanged = prevLanguage !== settings.language;
            setActiveLanguage(settings.language);
            if (languageChanged) {
              wsClient.refreshLocale();
              ensureContextMenus();
            }
            const connectionConfigChanged =
              originChanged ||
              prevUrl !== settings.serverUrl ||
              Boolean(rawMsg.sessionSecret && rawMsg.sessionSecret.trim() !== '') ||
              Boolean(rawMsg.clearSecret) ||
              !wsClient.isOpen;
            if (connectionConfigChanged) {
              restSnapshotAbort?.abort();
              restSnapshotAbort = null;
              syncState.reset();
              wsClient.reconnectNow();
            }
            await pushUpdatesToTrackedFrames();
            notifyOpenPopups();
            return { ok: true, settings };
          });
          sendResponse(result);
          return;
        }
        case 'UI_TEST_CONNECTION': {
          sendResponse(await handleTestConnection(rawMsg.serverUrl, rawMsg.sessionSecret));
          return;
        }
        case 'UI_MARK_USED': {
          sendResponse(await handleMarkOtpsRead([rawMsg.otpId]));
          return;
        }
        case 'UI_MARK_ALL_USED': {
          sendResponse(await handleMarkOtpsRead(rawMsg.otpIds));
          return;
        }
        case 'UI_DELETE_OTP': {
          const resp = await authedFetch(`/api/v1/otps/${encodeURIComponent(rawMsg.otpId)}`, {
            method: 'DELETE',
          });
          sendResponse({ ok: resp.ok });
          return;
        }
        case 'UI_FILL_ACTIVE_TAB': {
          const [tab] = await chrome.tabs.query({ active: true, currentWindow: true });
          if (!tab?.id) {
            sendResponse({ ok: false, error: t('bgErrNoActiveTab') });
            return;
          }
          const tabRes = await sendManualFillToTab(tab.id, {
            type: 'SW_TRIGGER_MANUAL_FILL',
            otpId: rawMsg.otpId,
            preferFocused: true,
          });
          sendResponse(tabRes);
          return;
        }
        case 'UI_TOGGLE_SITE_DISABLED': {
          const result = await enqueueSettingsWrite(async () => {
            const cur = await getSettingsCached();
            const host = normalizeHostname(rawMsg.host);
            const nextDisabled = rawMsg.disabled
              ? [...cur.disabledHosts, host]
              : cur.disabledHosts.filter((h) => normalizeHostname(h) !== host);
            const { settings } = await saveSettingsWithSecretHygiene({
              ...cur,
              disabledHosts: nextDisabled,
            });
            cachedSettings = settings;
            await pushUpdatesToTrackedFrames();
            void syncBrowserPresence(true);
            return { ok: true, settings };
          });
          sendResponse(result);
          return;
        }
        case 'UI_RECONNECT': {
          wsClient.reconnectNow();
          sendResponse({ ok: true });
          return;
        }
        case 'UI_OPEN_WELCOME': {
          await openOrFocusWelcomeTab();
          sendResponse({ ok: true });
          return;
        }
        case 'UI_SET_ONBOARDING_STEP2_DONE': {
          const next = await patchOnboarding({ step2Done: Boolean(rawMsg.done) });
          notifyOpenPopups();
          sendResponse({ ok: true, onboarding: next });
          return;
        }
      }
    } catch (err) {
      sendResponse({ ok: false, error: err instanceof Error ? err.message : 'internal_error' });
    }
  })();
  return true; // Async sendResponse
});

// Boot immediately when SW script evaluates.
void initServiceWorker();
