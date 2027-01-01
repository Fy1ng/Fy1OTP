import {
  applyStaticI18n,
  normalizeLanguagePref,
  setActiveLanguage,
  t,
  type ExtensionLanguage,
} from '../shared/i18n';
import { detectDownloadRegion, getDownloadLinks } from '../shared/onboarding';
import type { PopupStateResponse, TrustedUIToSWMessage } from '../shared/types';

type ActionUserSettings = { isOnToolbar?: boolean };
type ExtendedActionApi = typeof chrome.action & {
  getUserSettings?: () => Promise<ActionUserSettings>;
  onUserSettingsChanged?: {
    addListener?: (cb: (settings: ActionUserSettings) => void) => void;
  };
};

const progressCountEl = document.getElementById('progress-count') as HTMLElement;
const progressFillEl = document.getElementById('progress-fill') as HTMLDivElement;
const railStatusPill = document.getElementById('rail-status-pill') as HTMLDivElement;
const railStatusDot = document.getElementById('rail-status-dot') as HTMLSpanElement;
const railStatusText = document.getElementById('rail-status-text') as HTMLSpanElement;
const railPortEl = document.getElementById('rail-port') as HTMLSpanElement;

const stepEyebrowEl = document.getElementById('step-eyebrow') as HTMLSpanElement;
const languageSelect = document.getElementById('language-select') as HTMLSelectElement;
const btnHeaderOptions = document.getElementById('btn-header-options') as HTMLButtonElement;

const panelStep1 = document.getElementById('panel-step-1') as HTMLDivElement;
const panelStep2 = document.getElementById('panel-step-2') as HTMLDivElement;
const panelStep3 = document.getElementById('panel-step-3') as HTMLDivElement;

const liveBanner = document.getElementById('live-banner') as HTMLDivElement;
const liveBannerDot = document.getElementById('live-banner-dot') as HTMLSpanElement;
const liveBannerTitle = document.getElementById('live-banner-title') as HTMLSpanElement;
const liveBannerPill = document.getElementById('live-banner-pill') as HTMLSpanElement;
const liveBannerDesc = document.getElementById('live-banner-desc') as HTMLSpanElement;
const liveBannerActions = document.getElementById('live-banner-actions') as HTMLDivElement;

const tabDesktop = document.getElementById('tab-desktop') as HTMLButtonElement;
const tabRemote = document.getElementById('tab-remote') as HTMLButtonElement;
const deployDesktop = document.getElementById('deploy-desktop') as HTMLDivElement;
const deployRemote = document.getElementById('deploy-remote') as HTMLDivElement;
const deployDesktopCtas = document.getElementById('deploy-desktop-ctas') as HTMLDivElement;
const btnOpenLan = document.getElementById('btn-open-lan') as HTMLButtonElement;
const linkDockerDocs = document.getElementById('link-docker-docs') as HTMLAnchorElement;

const s2StripCopy = document.getElementById('s2-strip-copy') as HTMLDivElement;
const s2StripActions = document.getElementById('s2-strip-actions') as HTMLDivElement;

const pinStatePill = document.getElementById('pin-state-pill') as HTMLSpanElement;
const pinDescSuffix = document.getElementById('pin-desc-suffix') as HTMLSpanElement;
const pinDiagToolbarIcon = document.getElementById('pin-diag-toolbar-icon') as HTMLSpanElement;
const pinDiagBtn = document.getElementById('pin-diag-btn') as HTMLSpanElement;

const btnPrev = document.getElementById('btn-prev') as HTMLButtonElement;
const btnNext = document.getElementById('btn-next') as HTMLButtonElement;
const footerReopenHint = document.getElementById('footer-reopen-hint') as HTMLSpanElement;

let currentState: PopupStateResponse | null = null;
let activeStep: 1 | 2 | 3 = 1;
let activeTab: 'desktop' | 'remote' = 'desktop';
let pinApiSupported = false;
let isPinnedOnToolbar = false;
let refreshInFlight = false;
let refreshQueued = false;

const downloadRegion = detectDownloadRegion();
const downloadLinks = getDownloadLinks(downloadRegion);

applyStaticI18n(document);
document.title = t('welcomePageTitle');

function makeSvg(size: number, paths: string[], strokeWidth = 2): SVGSVGElement {
  const ns = 'http://www.w3.org/2000/svg';
  const svg = document.createElementNS(ns, 'svg');
  svg.setAttribute('width', String(size));
  svg.setAttribute('height', String(size));
  svg.setAttribute('viewBox', '0 0 24 24');
  svg.setAttribute('fill', 'none');
  svg.setAttribute('stroke', 'currentColor');
  svg.setAttribute('stroke-width', String(strokeWidth));
  svg.setAttribute('stroke-linecap', 'round');
  svg.setAttribute('stroke-linejoin', 'round');
  svg.setAttribute('aria-hidden', 'true');
  for (const d of paths) {
    const p = document.createElementNS(ns, 'path');
    p.setAttribute('d', d);
    svg.appendChild(p);
  }
  return svg;
}

function svgDownload(): SVGSVGElement {
  return makeSvg(15, ['M21 15v4a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2v-4', 'M7 10l5 5 5-5', 'M12 15V3']);
}

function svgExternal(): SVGSVGElement {
  return makeSvg(12, ['M15 3h6v6', 'M10 14 21 3', 'M18 13v6a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2V8a2 2 0 0 1 2-2h6']);
}

function svgRefresh(): SVGSVGElement {
  return makeSvg(13, [
    'M21 12a9 9 0 0 0-9-9 9.75 9.75 0 0 0-6.74 2.74L3 8',
    'M3 3v5h5',
    'M3 12a9 9 0 0 0 9 9 9.75 9.75 0 0 0 6.74-2.74L21 16',
    'M16 16h5v5',
  ]);
}

function svgCheck(): SVGSVGElement {
  return makeSvg(13, ['M20 6 9 17l-5-5'], 2.4);
}

function formatHostPort(rawUrl: string): { hostPort: string; port: string } {
  try {
    const u = new URL(rawUrl);
    const port = u.port || (u.protocol === 'https:' ? '443' : '80');
    return { hostPort: u.host, port };
  } catch {
    return { hostPort: '127.0.0.1:18492', port: '18492' };
  }
}

function formatVersionBadge(raw: string): string {
  const clean = raw.trim();
  if (!clean) return '';
  return clean.startsWith('v') ? clean : `v${clean}`;
}

async function sendToSW<T>(msg: TrustedUIToSWMessage): Promise<T> {
  return (await chrome.runtime.sendMessage(msg)) as T;
}

function openOptions(): void {
  void chrome.runtime.openOptionsPage();
}

function openDashboard(): void {
  const url = currentState?.settings.serverUrl || 'http://127.0.0.1:18492';
  void chrome.tabs.create({ url });
}

function isStepDone(step: 1 | 2 | 3): boolean {
  if (step === 1) {
    return currentState?.status.connectionState === 'connected';
  }
  if (step === 2) {
    return Boolean(currentState?.onboarding.step2Done);
  }
  return isPinnedOnToolbar;
}

function renderLeftRail(): void {
  const doneCount = ([1, 2, 3] as const).filter(isStepDone).length;
  progressCountEl.textContent = `${doneCount} / 3`;
  progressFillEl.style.width = `${Math.round((doneCount / 3) * 100)}%`;
  progressFillEl.classList.toggle('all-done', doneCount === 3);

  for (const step of [1, 2, 3] as const) {
    const li = document.getElementById(`nav-step-${step}`) as HTMLLIElement;
    const btn = li.querySelector('button') as HTMLButtonElement;
    const ind = document.getElementById(`nav-ind-${step}`) as HTMLSpanElement;
    const done = isStepDone(step);
    const active = activeStep === step;
    li.classList.toggle('is-active', active);
    li.classList.toggle('is-done', done);
    if (active) {
      btn.setAttribute('aria-current', 'step');
    } else {
      btn.removeAttribute('aria-current');
    }
    ind.replaceChildren();
    if (done) {
      ind.appendChild(svgCheck());
    } else {
      ind.textContent = String(step);
    }
  }

  const conn = currentState?.status.connectionState ?? 'disconnected';
  const ver = formatVersionBadge(currentState?.status.serverVersion || '');
  const { port } = formatHostPort(currentState?.status.serverUrl || 'http://127.0.0.1:18492');
  railPortEl.textContent = port;
  railStatusPill.setAttribute('data-state', conn);

  if (conn === 'connected') {
    railStatusDot.className = 'dot ok';
    railStatusText.textContent = ver ? t('welcomeRailStatusOkVer', [ver]) : t('welcomeRailStatusOk');
  } else if (conn === 'connecting') {
    railStatusDot.className = 'dot warn';
    railStatusText.textContent = t('welcomeRailStatusConn');
  } else if (conn === 'auth_required') {
    railStatusDot.className = 'dot warn';
    railStatusText.textContent = t('welcomeRailStatusAuth');
  } else if (conn === 'permission_required') {
    railStatusDot.className = 'dot warn';
    railStatusText.textContent = t('welcomeRailStatusPerm');
  } else {
    railStatusDot.className = 'dot info';
    railStatusText.textContent = t('welcomeRailStatusDisc');
  }
}

function renderStep1(): void {
  const conn = currentState?.status.connectionState ?? 'disconnected';
  const serverUrl = currentState?.status.serverUrl || 'http://127.0.0.1:18492';
  const ver = formatVersionBadge(currentState?.status.serverVersion || '');
  const { hostPort } = formatHostPort(serverUrl);

  liveBanner.setAttribute('data-state', conn);
  liveBannerActions.replaceChildren();

  if (conn === 'connected') {
    liveBannerDot.className = 'dot ok';
    liveBannerTitle.textContent = t('welcomeLiveOkTitle');
    liveBannerPill.className = 'pill ok mono';
    liveBannerPill.textContent = ver ? `${hostPort} · ${ver}` : hostPort;
    liveBannerDesc.textContent = t('welcomeLiveOkDesc');

    const btnDash = document.createElement('button');
    btnDash.type = 'button';
    btnDash.className = 'btn btn-sm';
    const label = document.createElement('span');
    label.textContent = t('welcomeBtnOpenDash');
    btnDash.append(svgExternal(), label);
    btnDash.addEventListener('click', openDashboard);
    liveBannerActions.appendChild(btnDash);
  } else if (conn === 'connecting') {
    liveBannerDot.className = 'dot warn';
    liveBannerTitle.textContent = t('welcomeLiveConnTitle');
    liveBannerPill.className = 'pill warn mono';
    liveBannerPill.textContent = hostPort;
    liveBannerDesc.textContent = t('welcomeLiveConnDesc', [hostPort]);

    const btnBusy = document.createElement('button');
    btnBusy.type = 'button';
    btnBusy.className = 'btn btn-sm';
    btnBusy.disabled = true;
    btnBusy.textContent = t('welcomeBtnChecking');
    liveBannerActions.appendChild(btnBusy);
  } else if (conn === 'auth_required') {
    liveBannerDot.className = 'dot warn';
    liveBannerTitle.textContent = t('welcomeLiveAuthTitle');
    liveBannerPill.className = 'pill warn mono';
    liveBannerPill.textContent = hostPort;
    liveBannerDesc.textContent = t('welcomeLiveAuthDesc');

    const btnUnlock = document.createElement('button');
    btnUnlock.type = 'button';
    btnUnlock.className = 'btn btn-primary btn-sm';
    btnUnlock.textContent = t('welcomeBtnUnlock');
    btnUnlock.addEventListener('click', openOptions);
    liveBannerActions.appendChild(btnUnlock);
  } else if (conn === 'permission_required') {
    liveBannerDot.className = 'dot warn';
    liveBannerTitle.textContent = t('welcomeLivePermTitle');
    liveBannerPill.className = 'pill warn mono';
    liveBannerPill.textContent = hostPort;
    liveBannerDesc.textContent = t('welcomeLivePermDesc');

    const btnGrant = document.createElement('button');
    btnGrant.type = 'button';
    btnGrant.className = 'btn btn-primary btn-sm';
    btnGrant.textContent = t('welcomeBtnGrant');
    btnGrant.addEventListener('click', openOptions);
    liveBannerActions.appendChild(btnGrant);
  } else {
    liveBannerDot.className = 'dot info';
    liveBannerTitle.textContent = t('welcomeLiveDiscTitle');
    liveBannerPill.className = 'pill info mono';
    liveBannerPill.textContent = hostPort;
    liveBannerDesc.textContent = t('welcomeLiveDiscDesc');

    const btnRetry = document.createElement('button');
    btnRetry.type = 'button';
    btnRetry.className = 'btn btn-sm';
    const label = document.createElement('span');
    label.textContent = t('welcomeBtnRetry');
    btnRetry.append(svgRefresh(), label);
    btnRetry.addEventListener('click', () => {
      void sendToSW({ type: 'UI_RECONNECT' }).then(() => {
        setTimeout(() => void refresh(), 350);
      });
    });
    liveBannerActions.appendChild(btnRetry);
  }

  // Symmetric timezone-routed primary & mirror download links
  deployDesktopCtas.replaceChildren();
  const primaryAnchor = document.createElement('a');
  primaryAnchor.className = conn === 'connected' ? 'btn btn-lg' : 'btn btn-primary btn-lg';
  primaryAnchor.href = downloadLinks.primaryUrl;
  primaryAnchor.target = '_blank';
  primaryAnchor.rel = 'noopener noreferrer';
  const primaryText = document.createElement('span');
  primaryText.textContent =
    downloadLinks.primaryProvider === 'gitcode'
      ? t('welcomeDlPrimaryGitcode')
      : t('welcomeDlPrimaryGithub');
  primaryAnchor.append(svgDownload(), primaryText);
  deployDesktopCtas.appendChild(primaryAnchor);

  const altAnchor = document.createElement('a');
  altAnchor.className = 'text-link';
  altAnchor.href = downloadLinks.altUrl;
  altAnchor.target = '_blank';
  altAnchor.rel = 'noopener noreferrer';
  const altText = document.createElement('span');
  altText.textContent =
    downloadLinks.altProvider === 'github' ? t('welcomeDlAltGithub') : t('welcomeDlAltGitcode');
  altAnchor.append(altText, svgExternal());
  deployDesktopCtas.appendChild(altAnchor);

  linkDockerDocs.href = downloadLinks.docsUrl;

  tabDesktop.setAttribute('aria-selected', String(activeTab === 'desktop'));
  tabRemote.setAttribute('aria-selected', String(activeTab === 'remote'));
  deployDesktop.hidden = activeTab !== 'desktop';
  deployRemote.hidden = activeTab !== 'remote';
}

function renderStep2(): void {
  const connected = currentState?.status.connectionState === 'connected';
  const step2Done = Boolean(currentState?.onboarding.step2Done);

  s2StripCopy.replaceChildren();
  if (connected) {
    const strong = document.createElement('strong');
    strong.textContent = t('welcomeS2StripConnectedLead');
    const tail = document.createTextNode(t('welcomeS2StripConnectedTail'));
    s2StripCopy.append(strong, tail);
  } else {
    s2StripCopy.textContent = t('welcomeS2StripOffline');
  }

  s2StripActions.replaceChildren();
  if (connected) {
    const btnDash = document.createElement('button');
    btnDash.type = 'button';
    btnDash.className = 'btn btn-primary btn-sm';
    const lbl = document.createElement('span');
    lbl.textContent = t('welcomeBtnOpenDash');
    btnDash.append(svgExternal(), lbl);
    btnDash.addEventListener('click', () => {
      void sendToSW({ type: 'UI_SET_ONBOARDING_STEP2_DONE', done: true }).then(() => void refresh());
      openDashboard();
    });
    s2StripActions.appendChild(btnDash);
  } else {
    const btnBack1 = document.createElement('button');
    btnBack1.type = 'button';
    btnBack1.className = 'btn btn-sm';
    btnBack1.textContent = t('welcomeBtnBackStep1');
    btnBack1.addEventListener('click', () => setStep(1));
    s2StripActions.appendChild(btnBack1);
  }

  const btnMark = document.createElement('button');
  btnMark.type = 'button';
  btnMark.className = 'btn btn-sm';
  if (step2Done) {
    const lbl = document.createElement('span');
    lbl.textContent = t('welcomeBtnMarkedStep2');
    btnMark.append(svgCheck(), lbl);
  } else {
    btnMark.textContent = t('welcomeBtnMarkStep2');
  }
  btnMark.addEventListener('click', () => {
    void sendToSW({ type: 'UI_SET_ONBOARDING_STEP2_DONE', done: !step2Done }).then(() => void refresh());
  });
  s2StripActions.appendChild(btnMark);
}

function renderStep3(): void {
  pinStatePill.className = isPinnedOnToolbar ? 'pill ok' : 'pill info';
  pinStatePill.textContent = isPinnedOnToolbar ? t('welcomePinPillDone') : t('welcomePinPillPending');
  pinDescSuffix.textContent = pinApiSupported
    ? t('welcomePinDescSuffix')
    : t('welcomePinDescStaticSuffix');
  pinDiagToolbarIcon.hidden = !isPinnedOnToolbar;
  pinDiagBtn.classList.toggle('pinned', isPinnedOnToolbar);
}

function renderWorkspaceFooter(): void {
  const connected = currentState?.status.connectionState === 'connected';
  btnPrev.hidden = activeStep === 1;
  btnPrev.textContent = t('welcomeBtnPrev');
  footerReopenHint.hidden = activeStep !== 1;

  if (activeStep === 1) {
    btnNext.className = connected ? 'btn btn-primary' : 'btn';
    btnNext.textContent = connected ? t('welcomeBtnNext') : t('welcomeBtnSkipNext');
  } else if (activeStep === 2) {
    btnNext.className = 'btn btn-primary';
    btnNext.textContent = t('welcomeBtnNext');
  } else {
    btnNext.className = 'btn btn-primary';
    btnNext.textContent = connected ? t('welcomeBtnFinishConnected') : t('welcomeBtnFinishOffline');
  }
}

function render(): void {
  if (currentState) {
    const lang = normalizeLanguagePref(currentState.settings.language);
    setActiveLanguage(lang);
    languageSelect.value = lang;
  }
  applyStaticI18n(document);
  document.title = t('welcomePageTitle');
  stepEyebrowEl.textContent = t('welcomeStepEyebrow', [activeStep]);

  panelStep1.hidden = activeStep !== 1;
  panelStep2.hidden = activeStep !== 2;
  panelStep3.hidden = activeStep !== 3;

  renderLeftRail();
  renderStep1();
  renderStep2();
  renderStep3();
  renderWorkspaceFooter();
}

function setStep(step: 1 | 2 | 3): void {
  activeStep = step;
  render();
}

async function refresh(): Promise<void> {
  if (refreshInFlight) {
    refreshQueued = true;
    return;
  }
  refreshInFlight = true;
  try {
    const st = await sendToSW<PopupStateResponse>({ type: 'UI_GET_STATE' });
    currentState = st;
    render();
  } finally {
    refreshInFlight = false;
    if (refreshQueued) {
      refreshQueued = false;
      void refresh();
    }
  }
}

async function refreshToolbarPinStatus(): Promise<void> {
  const actionApi = chrome.action as ExtendedActionApi | undefined;
  if (typeof actionApi?.getUserSettings !== 'function') {
    pinApiSupported = false;
    return;
  }
  try {
    const settings = await actionApi.getUserSettings();
    pinApiSupported = true;
    const nextPinned = Boolean(settings?.isOnToolbar);
    if (nextPinned !== isPinnedOnToolbar) {
      isPinnedOnToolbar = nextPinned;
      render();
    }
  } catch {
    pinApiSupported = false;
  }
}

function setupToolbarPinListener(): void {
  const actionApi = chrome.action as ExtendedActionApi | undefined;
  try {
    actionApi?.onUserSettingsChanged?.addListener?.((settings) => {
      pinApiSupported = true;
      const nextPinned = Boolean(settings?.isOnToolbar);
      if (nextPinned !== isPinnedOnToolbar) {
        isPinnedOnToolbar = nextPinned;
        render();
      }
    });
  } catch {
    // Non-fatal on browsers without onUserSettingsChanged
  }
  window.addEventListener('focus', () => {
    void refreshToolbarPinStatus();
  });
  document.addEventListener('visibilitychange', () => {
    if (document.visibilityState === 'visible') {
      void refreshToolbarPinStatus();
    }
  });
}

// Event wiring
document.querySelectorAll<HTMLButtonElement>('[data-step]').forEach((btn) => {
  btn.addEventListener('click', () => {
    const raw = Number(btn.getAttribute('data-step'));
    if (raw === 1 || raw === 2 || raw === 3) {
      setStep(raw);
    }
  });
});

tabDesktop.addEventListener('click', () => {
  activeTab = 'desktop';
  renderStep1();
});

tabRemote.addEventListener('click', () => {
  activeTab = 'remote';
  renderStep1();
});

btnHeaderOptions.addEventListener('click', openOptions);
btnOpenLan.addEventListener('click', openOptions);

languageSelect.addEventListener('change', () => {
  const lang: ExtensionLanguage = normalizeLanguagePref(languageSelect.value);
  setActiveLanguage(lang);
  if (currentState) {
    currentState = {
      ...currentState,
      settings: { ...currentState.settings, language: lang },
    };
    render();
    void sendToSW({
      type: 'UI_SAVE_SETTINGS',
      settings: currentState.settings,
    }).then(() => void refresh());
  } else {
    render();
  }
});

btnPrev.addEventListener('click', () => {
  if (activeStep === 3) setStep(2);
  else if (activeStep === 2) setStep(1);
});

btnNext.addEventListener('click', () => {
  if (activeStep === 1) {
    setStep(2);
  } else if (activeStep === 2) {
    void sendToSW({ type: 'UI_SET_ONBOARDING_STEP2_DONE', done: true }).then(() => void refresh());
    setStep(3);
  } else {
    if (currentState?.status.connectionState === 'connected') {
      openDashboard();
    } else {
      window.close();
    }
  }
});

chrome.runtime.onMessage.addListener((msg: { type?: string }) => {
  if (msg?.type === 'SW_POPUP_REFRESH') {
    void refresh();
  }
});

setupToolbarPinListener();
void refreshToolbarPinStatus().then(() => render());
void refresh();
