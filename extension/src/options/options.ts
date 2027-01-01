import { parseAndValidateServerUrl } from '../shared/domain';
import {
  applyStaticI18n,
  normalizeLanguagePref,
  setActiveLanguage,
  t,
  type ExtensionLanguage,
} from '../shared/i18n';
import {
  detectDownloadRegion,
  getDownloadLinks,
  shouldShowClientInstallPrompt,
} from '../shared/onboarding';
import { loadSessionSecret } from '../shared/storage';
import {
  DEFAULT_SETTINGS,
  type AutofillMode,
  type ExtensionSettings,
  type PopupStateResponse,
  type TestConnectionResponse,
  type TriggerPosition,
  type TrustedUIToSWMessage,
} from '../shared/types';
import { LanDiscoveryController } from './lan-controller';
import type { DiscoveredServer } from './lan-scanner';
import { wireSpamAutofillConfirmation } from './spam-confirm';

const form = document.getElementById('settings-form') as HTMLFormElement;
const btnOpenGuide = document.getElementById('btn-open-guide') as HTMLButtonElement;
const languageSelect = document.getElementById('language-select') as HTMLSelectElement;
const installHintStrip = document.getElementById('install-hint-strip') as HTMLDivElement;
const optDlPrimary = document.getElementById('opt-dl-primary') as HTMLAnchorElement;
const optDlAlt = document.getElementById('opt-dl-alt') as HTMLAnchorElement;
const btnHintOpenGuide = document.getElementById('btn-hint-open-guide') as HTMLButtonElement;
const serverUrlInput = document.getElementById('server-url') as HTMLInputElement;
const btnScanLan = document.getElementById('btn-scan-lan') as HTMLButtonElement;
const lanDiscoveryBox = document.getElementById('lan-discovery-box') as HTMLDivElement;
const lanScanStatus = document.getElementById('lan-scan-status') as HTMLDivElement;
const lanCandidatesEl = document.getElementById('lan-candidates') as HTMLDivElement;
const lanCustomRow = document.getElementById('lan-custom-row') as HTMLDivElement;
const lanCustomPrefixInput = document.getElementById('lan-custom-prefix') as HTMLInputElement;
const btnScanSubnet = document.getElementById('btn-scan-subnet') as HTMLButtonElement;
const lanPermDialog = document.getElementById('lan-perm-dialog') as HTMLDialogElement;
const btnLanCancel = document.getElementById('btn-lan-cancel') as HTMLButtonElement;
const btnLanConfirm = document.getElementById('btn-lan-confirm') as HTMLButtonElement;

const secretInput = document.getElementById('session-secret') as HTMLInputElement;
const secretStatus = document.getElementById('secret-status') as HTMLSpanElement;
const btnClearSecret = document.getElementById('btn-clear-secret') as HTMLButtonElement;
const btnTest = document.getElementById('btn-test') as HTMLButtonElement;
const testResult = document.getElementById('test-result') as HTMLSpanElement;
const allowSpamAutofillCheck = document.getElementById('allow-spam-autofill') as HTMLInputElement;
const spamAutofillHint = document.getElementById('spam-autofill-hint') as HTMLElement;
const spamConfirmDialog = document.getElementById('spam-confirm-dialog') as HTMLDialogElement;
const btnSpamCancel = document.getElementById('btn-spam-cancel') as HTMLButtonElement;
const btnSpamConfirm = document.getElementById('btn-spam-confirm') as HTMLButtonElement;
const autoSubOptions = document.getElementById('auto-sub-options') as HTMLDivElement;
const autoSubmitCheck = document.getElementById('auto-submit') as HTMLInputElement;
const autoCopyCheck = document.getElementById('auto-copy-new-otp') as HTMLInputElement;
const disabledHostsText = document.getElementById('disabled-hosts') as HTMLTextAreaElement;
const trustedOriginsText = document.getElementById('trusted-origins') as HTMLTextAreaElement;
const formBanner = document.getElementById('form-banner') as HTMLDivElement;

let initialized = false;
let currentHasSecret = false;
let lastSavedSettings: ExtensionSettings = { ...DEFAULT_SETTINGS };
let latestConnectionState: PopupStateResponse['status']['connectionState'] = 'disconnected';
let latestHasEverConnected = false;
const downloadLinks = getDownloadLinks(detectDownloadRegion());
let lastLanCandidates: DiscoveredServer[] = [];
let lastLanOnSelect: ((item: DiscoveredServer) => void) | null = null;
let saveChain: Promise<void> = Promise.resolve();
let textDebounceTimer: ReturnType<typeof setTimeout> | null = null;

function getSelectedLanguage(): ExtensionLanguage {
  return normalizeLanguagePref(languageSelect.value);
}

applyStaticI18n(document);
document.title = t('optPageTitle');

function getSelectedMode(): AutofillMode {
  const checked = form.querySelector<HTMLInputElement>('input[name="autofillMode"]:checked');
  return checked?.value === 'auto' ? 'auto' : 'dropdown';
}

function getSelectedTriggerPosition(): TriggerPosition {
  const checked = form.querySelector<HTMLInputElement>('input[name="triggerPosition"]:checked');
  if (checked?.value === 'outside_right' || checked?.value === 'outside_left') return checked.value;
  return 'auto';
}

function updateModeVisibility(): void {
  const mode = getSelectedMode();
  autoSubOptions.hidden = mode !== 'auto';
  spamAutofillHint.textContent = mode === 'auto' ? t('optSpamHintAuto') : t('optSpamHintDropdown');
}

function renderInstallHint(): void {
  const show = shouldShowClientInstallPrompt({
    connectionState: latestConnectionState,
    hasEverConnected: latestHasEverConnected,
    serverUrl: lastSavedSettings.serverUrl,
  });
  installHintStrip.hidden = !show;
  optDlPrimary.href = downloadLinks.primaryUrl;
  optDlPrimary.textContent =
    downloadLinks.primaryProvider === 'gitcode'
      ? t('optInstallDownloadGitcode')
      : t('optInstallDownloadGithub');
  optDlAlt.href = downloadLinks.altUrl;
  optDlAlt.textContent =
    downloadLinks.altProvider === 'github'
      ? t('popupSetupAltGithub')
      : t('popupSetupAltGitcode');
}

function refreshLocalizedDynamicUI(): void {
  applyStaticI18n(document);
  document.title = t('optPageTitle');
  updateModeVisibility();
  updateSecretHint(currentHasSecret);
  renderInstallHint();
  btnScanLan.textContent = lanController.isBusy ? t('optStopScan') : t('optScanLan');
  if (lastLanCandidates.length > 0 && lastLanOnSelect) {
    renderLanCandidates(lastLanCandidates, lastLanOnSelect);
  }
}

function hideBanner(): void {
  formBanner.hidden = true;
  formBanner.replaceChildren();
}

function showErrorBanner(msg: string, action?: { label: string; onClick: () => void }): void {
  formBanner.className = 'banner err';
  formBanner.replaceChildren();
  const text = document.createElement('span');
  text.textContent = msg;
  formBanner.appendChild(text);
  if (action) {
    const btn = document.createElement('button');
    btn.type = 'button';
    btn.className = 'btn';
    btn.textContent = action.label;
    btn.addEventListener('click', action.onClick);
    formBanner.appendChild(btn);
  }
  formBanner.hidden = false;
}

function parseLines(raw: string): string[] {
  return raw
    .split(/\r?\n/)
    .map((s) => s.trim())
    .filter(Boolean);
}

function validateTrustedOrigins(lines: string[]): { ok: true; origins: string[] } | { ok: false; error: string } {
  const out: string[] = [];
  for (const line of lines) {
    try {
      const u = new URL(line);
      if (u.protocol !== 'http:' && u.protocol !== 'https:') {
        return { ok: false, error: t('optErrOriginScheme', [line]) };
      }
      out.push(u.origin);
    } catch {
      return { ok: false, error: t('optErrOriginFormat', [line]) };
    }
  }
  return { ok: true, origins: out };
}

async function hasHostPermission(
  rawUrl: string
): Promise<{ ok: true; origin: string } | { ok: false; needsGrant: boolean; origin?: string; error: string }> {
  const parsed = parseAndValidateServerUrl(rawUrl);
  if (!parsed.ok) return { ok: false, needsGrant: false, error: parsed.error };
  if (parsed.isLoopback || !chrome.permissions?.contains) {
    return { ok: true, origin: parsed.origin };
  }
  try {
    const already = await chrome.permissions.contains({ origins: [`${parsed.origin}/*`] });
    if (already) return { ok: true, origin: parsed.origin };
    return {
      ok: false,
      needsGrant: true,
      origin: parsed.origin,
      error: t('optErrRemoteNeedGrant', [parsed.origin]),
    };
  } catch {
    return {
      ok: false,
      needsGrant: true,
      origin: parsed.origin,
      error: t('optErrRemoteCheckFailed', [parsed.origin]),
    };
  }
}

async function requestHostPermission(rawUrl: string): Promise<{ ok: true } | { ok: false; error: string }> {
  const parsed = parseAndValidateServerUrl(rawUrl);
  if (!parsed.ok) return { ok: false, error: parsed.error };
  if (parsed.isLoopback || !chrome.permissions?.request) return { ok: true };
  const pattern = `${parsed.origin}/*`;
  try {
    if (chrome.permissions?.contains && (await chrome.permissions.contains({ origins: [pattern] }))) {
      return { ok: true };
    }
    const granted = await chrome.permissions.request({ origins: [pattern] });
    if (!granted) {
      return { ok: false, error: t('optErrRemoteDenied', [parsed.origin]) };
    }
    return { ok: true };
  } catch {
    return { ok: false, error: t('optErrRemoteClickToGrant', [parsed.origin]) };
  }
}

async function hasBroadHttpPermission(): Promise<boolean> {
  if (!chrome.permissions?.contains) return true;
  try {
    return await chrome.permissions.contains({ origins: ['http://*/*'] });
  } catch {
    return false;
  }
}

async function requestBroadHttpPermission(): Promise<boolean> {
  if (!chrome.permissions?.request) return true;
  try {
    return await chrome.permissions.request({ origins: ['http://*/*'] });
  } catch {
    return false;
  }
}

async function getAllGrantedOrigins(): Promise<string[]> {
  if (!chrome.permissions?.getAll) return [];
  try {
    const all = await chrome.permissions.getAll();
    return Array.isArray(all?.origins) ? all.origins : [];
  } catch {
    return [];
  }
}

async function sendToSW<T>(msg: TrustedUIToSWMessage): Promise<T> {
  return (await chrome.runtime.sendMessage(msg)) as T;
}

function updateSecretHint(hasSecret: boolean): void {
  currentHasSecret = hasSecret;
  if (hasSecret) {
    secretInput.placeholder = t('optSecretPlaceholderSaved');
    secretStatus.textContent = t('optSecretHintSaved');
  } else {
    secretInput.placeholder = t('optSecretPlaceholderEmpty');
    secretStatus.textContent = t('optSecretHintEmpty');
  }
}

interface AutoSaveOptions {
  includeSecret?: boolean;
  strictUrl?: boolean;
  allowPermissionPrompt?: boolean;
  isStillValid?: () => boolean;
  silentDiscoveryGuard?: { expectedServerUrl: string };
}

function queueAutoSave(opts: AutoSaveOptions = {}): Promise<boolean> {
  if (!initialized) return Promise.resolve(false);
  const run = saveChain.then(() => performAutoSave(opts));
  saveChain = run.then(
    () => undefined,
    () => undefined
  );
  return run;
}

async function performAutoSave(opts: AutoSaveOptions): Promise<boolean> {
  if (opts.isStillValid && !opts.isStillValid()) {
    return false;
  }

  let effectiveServerUrl = lastSavedSettings.serverUrl;
  let bannerError: { msg: string; action?: { label: string; onClick: () => void } } | null = null;

  const urlCheck = parseAndValidateServerUrl(serverUrlInput.value);
  if (urlCheck.ok) {
    const permCheck = await hasHostPermission(urlCheck.normalizedUrl);
    if (opts.isStillValid && !opts.isStillValid()) {
      return false;
    }
    if (permCheck.ok) {
      effectiveServerUrl = urlCheck.normalizedUrl;
    } else if (permCheck.needsGrant) {
      if (opts.allowPermissionPrompt) {
        const granted = await requestHostPermission(urlCheck.normalizedUrl);
        if (opts.isStillValid && !opts.isStillValid()) {
          return false;
        }
        if (granted.ok) {
          effectiveServerUrl = urlCheck.normalizedUrl;
        } else {
          bannerError = {
            msg: granted.error,
            action: {
              label: t('commonGrantAndConnect'),
              onClick: () => {
                void queueAutoSave({ strictUrl: true, allowPermissionPrompt: true, includeSecret: false });
              },
            },
          };
        }
      } else {
        bannerError = {
          msg: permCheck.error,
          action: {
            label: t('commonGrantAndConnect'),
            onClick: () => {
              void queueAutoSave({ strictUrl: true, allowPermissionPrompt: true, includeSecret: false });
            },
          },
        };
      }
    } else {
      bannerError = { msg: permCheck.error };
    }
  } else if (opts.strictUrl) {
    bannerError = { msg: urlCheck.error };
  }

  if (opts.isStillValid && !opts.isStillValid()) {
    return false;
  }

  let effectiveOrigins = lastSavedSettings.trustedAnyOtpOrigins;
  const originCheck = validateTrustedOrigins(parseLines(trustedOriginsText.value));
  if (originCheck.ok) {
    effectiveOrigins = originCheck.origins;
  } else if (!bannerError) {
    bannerError = { msg: originCheck.error };
  }

  const nextSettings: ExtensionSettings = {
    serverUrl: effectiveServerUrl,
    language: getSelectedLanguage(),
    autofillMode: getSelectedMode(),
    autoSubmit: autoSubmitCheck.checked,
    triggerPosition: getSelectedTriggerPosition(),
    allowSpamAutofill: allowSpamAutofillCheck.checked,
    autoCopyNewOtp: autoCopyCheck.checked,
    disabledHosts: parseLines(disabledHostsText.value),
    trustedAnyOtpOrigins: effectiveOrigins,
  };

  const pendingSecret = opts.includeSecret ? secretInput.value.trim() : '';

  let res: { ok: boolean; settings?: ExtensionSettings; error?: string };
  try {
    res = await sendToSW<{ ok: boolean; settings?: ExtensionSettings; error?: string }>({
      type: 'UI_SAVE_SETTINGS',
      settings: nextSettings,
      sessionSecret: pendingSecret || undefined,
      silentDiscoveryGuard: opts.silentDiscoveryGuard,
    });
  } catch {
    if (!opts.isStillValid || opts.isStillValid()) {
      showErrorBanner(t('optErrSwComm'));
    }
    return false;
  }

  if (!res.ok) {
    if (res.error === 'silent_discovery_precondition_failed') {
      // Connection recovered or config changed in SW while silent scan was running: abort quietly without error banner.
      return false;
    }
    if (!opts.isStillValid || opts.isStillValid()) {
      showErrorBanner(res.error || t('optErrAutoSave'));
    }
    return false;
  }

  const prevOrigin = (() => {
    const p = parseAndValidateServerUrl(lastSavedSettings.serverUrl);
    return p.ok ? p.origin : '';
  })();
  const nextOrigin = (() => {
    const p = parseAndValidateServerUrl(effectiveServerUrl);
    return p.ok ? p.origin : '';
  })();
  lastSavedSettings = res.settings ?? nextSettings;
  renderInstallHint();

  if (pendingSecret) {
    secretInput.value = '';
    updateSecretHint(true);
  } else if (prevOrigin && nextOrigin && prevOrigin !== nextOrigin) {
    updateSecretHint(false);
  }

  if (opts.isStillValid && !opts.isStillValid()) {
    return true;
  }

  if (bannerError) {
    showErrorBanner(bannerError.msg, bannerError.action);
  } else {
    hideBanner();
  }
  return true;
}

function scheduleTextareaSave(): void {
  if (textDebounceTimer !== null) clearTimeout(textDebounceTimer);
  textDebounceTimer = setTimeout(() => {
    textDebounceTimer = null;
    void queueAutoSave();
  }, 450);
}

function flushTextareaSave(): void {
  if (textDebounceTimer !== null) {
    clearTimeout(textDebounceTimer);
    textDebounceTimer = null;
  }
  void queueAutoSave();
}

function renderLanCandidates(items: DiscoveredServer[], onSelect: (item: DiscoveredServer) => void): void {
  lastLanCandidates = items;
  lastLanOnSelect = onSelect;
  lanCandidatesEl.replaceChildren();
  if (items.length === 0) {
    lanCandidatesEl.hidden = true;
    return;
  }
  const currentNorm = serverUrlInput.value.trim().replace(/\/+$/, '');
  for (const item of items) {
    const btn = document.createElement('button');
    btn.type = 'button';
    btn.className = currentNorm === item.url ? 'lan-cand-btn active' : 'lan-cand-btn';

    const urlSpan = document.createElement('span');
    urlSpan.className = 'lan-cand-url';
    urlSpan.setAttribute('translate', 'no');
    urlSpan.textContent = item.url;

    const meta = document.createElement('span');
    meta.className = 'lan-cand-meta';

    const srcPill = document.createElement('span');
    srcPill.className = item.source === 'loopback' ? 'lan-pill local' : 'lan-pill';
    srcPill.textContent = item.source === 'loopback' ? t('lanPillLocal') : t('lanPillLan');
    meta.appendChild(srcPill);

    const authPill = document.createElement('span');
    authPill.className = item.authRequired ? 'lan-pill auth' : 'lan-pill';
    authPill.textContent = item.authRequired ? t('lanPillAuth') : t('lanPillNoAuth');
    meta.appendChild(authPill);

    btn.append(urlSpan, meta);
    btn.addEventListener('click', () => onSelect(item));
    lanCandidatesEl.appendChild(btn);
  }
  lanCandidatesEl.hidden = false;
}

const lanController = new LanDiscoveryController({
  getServerUrlInput: () => serverUrlInput.value,
  setServerUrlInput: (url) => {
    serverUrlInput.value = url;
  },
  clearSecretDraft: () => {
    secretInput.value = '';
  },
  getLastSavedUrl: () => lastSavedSettings.serverUrl,
  getCustomPrefixInput: () => lanCustomPrefixInput.value,
  setBusyUI: (busy) => {
    btnScanLan.textContent = busy ? t('optStopScan') : t('optScanLan');
    btnScanSubnet.disabled = busy;
  },
  setBoxVisible: (visible) => {
    lanDiscoveryBox.hidden = !visible;
  },
  setCustomRowVisible: (visible) => {
    lanCustomRow.hidden = !visible;
  },
  setStatusText: (text) => {
    lanScanStatus.textContent = text;
  },
  renderCandidates: renderLanCandidates,
  openPermDialog: () => {
    if (typeof lanPermDialog.showModal === 'function') {
      if (!lanPermDialog.open) lanPermDialog.showModal();
    } else {
      lanPermDialog.setAttribute('open', '');
    }
    btnLanCancel.focus();
  },
  closePermDialog: () => {
    if (typeof lanPermDialog.close === 'function' && lanPermDialog.open) {
      lanPermDialog.close();
    } else {
      lanPermDialog.removeAttribute('open');
    }
    btnScanLan.focus();
  },
  showGrantBanner: (origin, onGrantClick) => {
    showErrorBanner(t('optErrLanGrantBanner', [origin]), {
      label: t('commonGrantAndConnect'),
      onClick: onGrantClick,
    });
  },
  hasHostPermission,
  requestHostPermission,
  hasBroadHttpPermission,
  requestBroadHttpPermission,
  getAllGrantedOrigins,
  loadLoopbackSecret: (loopbackOrigin) => loadSessionSecret(loopbackOrigin),
  getLiveState: async () => {
    try {
      const live = await sendToSW<PopupStateResponse>({ type: 'UI_GET_STATE' });
      return {
        connectionState: live.status.connectionState,
        serverUrl: live.settings.serverUrl,
      };
    } catch {
      return null;
    }
  },
  saveSelectedUrl: async ({ allowPermissionPrompt, isStillValid, silentDiscoveryGuard }) => {
    return await queueAutoSave({
      strictUrl: true,
      includeSecret: false,
      allowPermissionPrompt,
      isStillValid,
      silentDiscoveryGuard,
    });
  },
});

async function loadInitial(): Promise<void> {
  const st = await sendToSW<PopupStateResponse>({ type: 'UI_GET_STATE' });
  lastSavedSettings = { ...st.settings };
  const lang = normalizeLanguagePref(st.settings.language);
  languageSelect.value = lang;
  setActiveLanguage(lang);
  serverUrlInput.value = st.settings.serverUrl;
  const radio = form.querySelector<HTMLInputElement>(
    `input[name="autofillMode"][value="${st.settings.autofillMode}"]`
  );
  if (radio) radio.checked = true;
  const posRadio = form.querySelector<HTMLInputElement>(
    `input[name="triggerPosition"][value="${st.settings.triggerPosition || 'auto'}"]`
  );
  if (posRadio) posRadio.checked = true;
  allowSpamAutofillCheck.checked = st.settings.allowSpamAutofill === true;
  autoSubmitCheck.checked = st.settings.autoSubmit;
  autoCopyCheck.checked = Boolean(st.settings.autoCopyNewOtp);
  disabledHostsText.value = st.settings.disabledHosts.join('\n');
  trustedOriginsText.value = st.settings.trustedAnyOtpOrigins.join('\n');

  currentHasSecret = st.status.hasSessionSecret;
  latestConnectionState = st.status.connectionState;
  latestHasEverConnected = st.status.hasEverConnected;
  refreshLocalizedDynamicUI();
  initialized = true;

  // Silent zero-permission check ONLY when confirmed `disconnected` (never overrides auth_required / permission_required / connecting).
  void lanController.runSilentOnOpen(st.status.connectionState, st.settings.serverUrl);
}

btnOpenGuide.addEventListener('click', () => {
  void sendToSW({ type: 'UI_OPEN_WELCOME' });
});

btnHintOpenGuide.addEventListener('click', () => {
  void sendToSW({ type: 'UI_OPEN_WELCOME' });
});

chrome.runtime.onMessage.addListener((msg: { type?: string }) => {
  if (msg?.type === 'SW_POPUP_REFRESH' && initialized) {
    void sendToSW<PopupStateResponse>({ type: 'UI_GET_STATE' }).then((st) => {
      latestConnectionState = st.status.connectionState;
      latestHasEverConnected = st.status.hasEverConnected;
      renderInstallHint();
    });
  }
});

languageSelect.addEventListener('change', () => {
  setActiveLanguage(getSelectedLanguage());
  refreshLocalizedDynamicUI();
  void queueAutoSave();
});

// LAN scan controls & permission dialog wiring
btnScanLan.addEventListener('click', () => {
  void lanController.onScanButtonClick();
});

btnScanSubnet.addEventListener('click', () => {
  void lanController.onScanSubnetClick();
});

btnLanCancel.addEventListener('click', () => {
  lanController.onPermDialogCancel();
});

lanPermDialog.addEventListener('cancel', (ev) => {
  ev.preventDefault();
  lanController.onPermDialogCancel();
});

lanPermDialog.addEventListener('click', (ev) => {
  if (ev.target === lanPermDialog) {
    lanController.onPermDialogCancel();
  }
});

btnLanConfirm.addEventListener('click', () => {
  void lanController.onPermDialogConfirm();
});

// Instant auto-save controls
form.querySelectorAll<HTMLInputElement>('input[name="autofillMode"]').forEach((r) => {
  r.addEventListener('change', () => {
    updateModeVisibility();
    void queueAutoSave();
  });
});

form.querySelectorAll<HTMLInputElement>('input[name="triggerPosition"]').forEach((r) => {
  r.addEventListener('change', () => {
    void queueAutoSave();
  });
});

autoSubmitCheck.addEventListener('change', () => {
  void queueAutoSave();
});

autoCopyCheck.addEventListener('change', () => {
  void queueAutoSave();
});

wireSpamAutofillConfirmation({
  checkbox: allowSpamAutofillCheck,
  dialog: spamConfirmDialog,
  cancelBtn: btnSpamCancel,
  confirmBtn: btnSpamConfirm,
  onConfirmed: () => {
    void queueAutoSave();
  },
  onDisabled: () => {
    void queueAutoSave();
  },
});

// Manual URL edit invalidates any in-flight scan/permission wait and clears unsaved secret draft on origin change.
serverUrlInput.addEventListener('input', () => {
  lanController.cancel(false);
  const prevOrigin = (() => {
    const p = parseAndValidateServerUrl(lastSavedSettings.serverUrl);
    return p.ok ? p.origin : '';
  })();
  const nextOrigin = (() => {
    const p = parseAndValidateServerUrl(serverUrlInput.value);
    return p.ok ? p.origin : '';
  })();
  if (nextOrigin && prevOrigin && nextOrigin !== prevOrigin && secretInput.value !== '') {
    secretInput.value = '';
  }
});

serverUrlInput.addEventListener('change', () => {
  lanController.cancel(false);
  void queueAutoSave({ strictUrl: true, includeSecret: false });
});

secretInput.addEventListener('change', () => {
  if (secretInput.value.trim() !== '') {
    void queueAutoSave({ includeSecret: true });
  }
});

// Rule textareas: debounced auto-save while typing + immediate flush on blur/pagehide
disabledHostsText.addEventListener('input', scheduleTextareaSave);
disabledHostsText.addEventListener('change', flushTextareaSave);
trustedOriginsText.addEventListener('input', scheduleTextareaSave);
trustedOriginsText.addEventListener('change', flushTextareaSave);

window.addEventListener('pagehide', () => {
  lanController.cancel(false);
  if (textDebounceTimer !== null) {
    flushTextareaSave();
  }
});

// Pressing Enter inside any single-line input triggers immediate save without page reload
form.addEventListener('submit', (e) => {
  e.preventDefault();
  lanController.cancel(false);
  if (textDebounceTimer !== null) {
    clearTimeout(textDebounceTimer);
    textDebounceTimer = null;
  }
  void queueAutoSave({
    strictUrl: true,
    includeSecret: secretInput.value.trim() !== '',
    allowPermissionPrompt: true,
  });
});

btnClearSecret.addEventListener('click', () => {
  const run = saveChain.then(async () => {
    try {
      const res = await sendToSW<{ ok: boolean; settings?: ExtensionSettings; error?: string }>({
        type: 'UI_SAVE_SETTINGS',
        settings: lastSavedSettings,
        clearSecret: true,
      });
      if (!res.ok) {
        showErrorBanner(res.error || t('optErrClearSecret'));
        return;
      }
      secretInput.value = '';
      updateSecretHint(false);
      hideBanner();
    } catch {
      showErrorBanner(t('optErrClearSecretRetry'));
    }
  });
  saveChain = run.catch(() => undefined);
});

btnTest.addEventListener('click', async () => {
  testResult.className = 'test-result';
  testResult.textContent = t('optTestingConn');

  const perm = await requestHostPermission(serverUrlInput.value);
  if (!perm.ok) {
    testResult.className = 'test-result err';
    testResult.textContent = perm.error;
    return;
  }

  void queueAutoSave({ strictUrl: true, includeSecret: secretInput.value.trim() !== '' });

  try {
    const res = await sendToSW<TestConnectionResponse>({
      type: 'UI_TEST_CONNECTION',
      serverUrl: serverUrlInput.value,
      sessionSecret: secretInput.value.trim() || undefined,
    });
    testResult.className = res.ok ? 'test-result ok' : 'test-result err';
    testResult.textContent = res.message;
  } catch {
    testResult.className = 'test-result err';
    testResult.textContent = t('optTestConnFailed');
  }
});

void loadInitial();
