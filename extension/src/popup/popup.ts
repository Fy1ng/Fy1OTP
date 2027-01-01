import { applyStaticI18n, setActiveLanguage, t } from '../shared/i18n';
import {
  detectDownloadRegion,
  getDownloadLinks,
  shouldShowClientInstallPrompt,
} from '../shared/onboarding';
import type {
  AutofillMode,
  MarkReadBatchResponse,
  PopupStateResponse,
  TrustedUIToSWMessage,
} from '../shared/types';

const connDot = document.getElementById('conn-dot') as HTMLSpanElement;
const connLabel = document.getElementById('conn-label') as HTMLSpanElement;
const authBox = document.getElementById('auth-box') as HTMLElement;
const errorBox = document.getElementById('error-box') as HTMLElement;
const toolbarEl = document.getElementById('toolbar') as HTMLElement;
const secretInput = document.getElementById('session-secret-input') as HTMLInputElement;
const btnSaveSecret = document.getElementById('btn-save-secret') as HTMLButtonElement;
const btnReconnect = document.getElementById('btn-reconnect') as HTMLButtonElement;
const btnDashboard = document.getElementById('btn-dashboard') as HTMLButtonElement;
const btnOptions = document.getElementById('btn-options') as HTMLButtonElement;
const modeDropdown = document.getElementById('mode-dropdown') as HTMLButtonElement;
const modeAuto = document.getElementById('mode-auto') as HTMLButtonElement;
const btnToggleSite = document.getElementById('btn-toggle-site') as HTMLButtonElement;
const listHeader = document.getElementById('list-header') as HTMLElement;
const otpCountLabel = document.getElementById('otp-count-label') as HTMLSpanElement;
const btnMarkAllRead = document.getElementById('btn-mark-all-read') as HTMLButtonElement;
const btnMarkAllReadLabel = document.getElementById('btn-mark-all-read-label') as HTMLSpanElement;
const otpList = document.getElementById('otp-list') as HTMLElement;
const toastEl = document.getElementById('popup-toast') as HTMLDivElement;

let currentState: PopupStateResponse | null = null;
let toastTimer: ReturnType<typeof setTimeout> | null = null;
let refreshInFlight = false;
let refreshQueued = false;
let markAllBusy = false;

const downloadLinks = getDownloadLinks(detectDownloadRegion());

applyStaticI18n(document);

function svgDownloadIcon(size: number): SVGSVGElement {
  const ns = 'http://www.w3.org/2000/svg';
  const svg = document.createElementNS(ns, 'svg');
  svg.setAttribute('width', String(size));
  svg.setAttribute('height', String(size));
  svg.setAttribute('viewBox', '0 0 24 24');
  svg.setAttribute('fill', 'none');
  svg.setAttribute('stroke', 'currentColor');
  svg.setAttribute('stroke-width', '2');
  svg.setAttribute('stroke-linecap', 'round');
  svg.setAttribute('stroke-linejoin', 'round');
  svg.setAttribute('aria-hidden', 'true');
  for (const d of ['M21 15v4a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2v-4', 'M7 10l5 5 5-5', 'M12 15V3']) {
    const p = document.createElementNS(ns, 'path');
    p.setAttribute('d', d);
    svg.appendChild(p);
  }
  return svg;
}

function showToast(msg: string): void {
  toastEl.textContent = msg;
  toastEl.hidden = false;
  if (toastTimer !== null) clearTimeout(toastTimer);
  toastTimer = setTimeout(() => {
    toastEl.hidden = true;
  }, 2200);
}

function formatRemaining(expiresAt: string): string {
  const sec = Math.max(0, Math.floor((Date.parse(expiresAt) - Date.now()) / 1000));
  if (sec >= 3600) {
    const h = Math.floor(sec / 3600);
    const m = Math.floor((sec % 3600) / 60);
    const s = sec % 60;
    return `${h}:${String(m).padStart(2, '0')}:${String(s).padStart(2, '0')}`;
  }
  const m = Math.floor(sec / 60);
  const s = sec % 60;
  return `${m}:${String(s).padStart(2, '0')}`;
}

async function sendToSW<T>(msg: TrustedUIToSWMessage): Promise<T> {
  return (await chrome.runtime.sendMessage(msg)) as T;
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
    render(st);
  } finally {
    refreshInFlight = false;
    if (refreshQueued) {
      refreshQueued = false;
      void refresh();
    }
  }
}

function render(st: PopupStateResponse): void {
  setActiveLanguage(st.settings.language);
  applyStaticI18n(document);

  // Connection pill
  connDot.className =
    st.status.connectionState === 'connected'
      ? 'dot'
      : st.status.connectionState === 'connecting' || st.status.connectionState === 'auth_required'
        ? 'dot warn'
        : 'dot err';

  const statusLabels: Record<string, string> = {
    connected: t('connConnected'),
    connecting: t('connConnecting'),
    auth_required: t('connAuthRequired'),
    permission_required: t('connPermissionRequired'),
    disconnected: t('connDisconnected'),
  };
  connLabel.textContent = statusLabels[st.status.connectionState] || t('connDisconnectedShort');

  const showInstallPrompt = shouldShowClientInstallPrompt({
    connectionState: st.status.connectionState,
    hasEverConnected: st.status.hasEverConnected,
    serverUrl: st.status.serverUrl,
  });

  // Hide open-dashboard button while client has never been installed/connected yet
  btnDashboard.hidden = showInstallPrompt;

  // Auth box
  authBox.hidden = st.status.connectionState !== 'auth_required';

  // Error banner (suppressed in first-run install prompt so brand-new store users see calm guidance)
  if (
    !showInstallPrompt &&
    st.status.lastError &&
    st.status.connectionState !== 'connected' &&
    st.status.connectionState !== 'auth_required'
  ) {
    errorBox.textContent = st.status.lastError;
    errorBox.hidden = false;
  } else {
    errorBox.hidden = true;
  }

  // Toolbar (hidden during first-run install prompt)
  toolbarEl.hidden = showInstallPrompt;

  // Mode buttons
  modeDropdown.setAttribute('aria-pressed', String(st.settings.autofillMode === 'dropdown'));
  modeAuto.setAttribute('aria-pressed', String(st.settings.autofillMode === 'auto'));

  // Site pause button
  if (st.activeTabHost && !showInstallPrompt) {
    btnToggleSite.hidden = false;
    btnToggleSite.textContent = st.activeTabDisabled ? t('popupResumeSite') : t('popupPauseSite');
    btnToggleSite.title = st.activeTabHost;
  } else {
    btnToggleSite.hidden = true;
  }

  // List header with count + one-click mark-all-read
  listHeader.hidden = st.otps.length === 0;
  otpCountLabel.textContent = t('popupActiveCount', [st.otps.length]);
  btnMarkAllRead.disabled = markAllBusy || st.otps.length === 0;
  btnMarkAllReadLabel.textContent = markAllBusy ? t('commonWorking') : t('commonMarkAllRead');

  // OTP list
  otpList.replaceChildren();
  if (st.otps.length === 0) {
    if (showInstallPrompt) {
      const card = document.createElement('section');
      card.className = 'setup-card';

      const head = document.createElement('div');
      head.className = 'setup-head';
      const iconBox = document.createElement('span');
      iconBox.className = 'setup-icon';
      iconBox.appendChild(svgDownloadIcon(15));

      const copy = document.createElement('div');
      copy.className = 'setup-copy';
      const title = document.createElement('strong');
      title.textContent = t('popupSetupTitle');
      const desc = document.createElement('p');
      desc.textContent = t('popupSetupDesc');
      copy.append(title, desc);
      head.append(iconBox, copy);

      const actions = document.createElement('div');
      actions.className = 'setup-actions';

      const dlLink = document.createElement('a');
      dlLink.className = 'btn btn-primary';
      dlLink.href = downloadLinks.primaryUrl;
      dlLink.target = '_blank';
      dlLink.rel = 'noopener noreferrer';
      const dlText = document.createElement('span');
      dlText.textContent =
        downloadLinks.primaryProvider === 'gitcode'
          ? t('popupSetupDownloadGitcode')
          : t('popupSetupDownloadGithub');
      dlLink.append(svgDownloadIcon(14), dlText);

      const btnGuide = document.createElement('button');
      btnGuide.type = 'button';
      btnGuide.className = 'btn';
      btnGuide.textContent = t('popupSetupOpenGuide');
      btnGuide.addEventListener('click', () => {
        void sendToSW({ type: 'UI_OPEN_WELCOME' }).then(() => window.close());
      });

      actions.append(dlLink, btnGuide);

      const subrow = document.createElement('div');
      subrow.className = 'setup-subrow';
      const footnote = document.createElement('span');
      footnote.className = 'setup-footnote';
      footnote.textContent = t('popupSetupFootnote');

      const altLink = document.createElement('a');
      altLink.className = 'setup-alt-link';
      altLink.href = downloadLinks.altUrl;
      altLink.target = '_blank';
      altLink.rel = 'noopener noreferrer';
      altLink.textContent =
        downloadLinks.altProvider === 'github'
          ? t('popupSetupAltGithub')
          : t('popupSetupAltGitcode');

      subrow.append(footnote, altLink);
      card.append(head, actions, subrow);
      otpList.appendChild(card);
      return;
    }

    const empty = document.createElement('div');
    empty.className = 'empty-state';
    const title = document.createElement('strong');
    const desc = document.createElement('span');
    if (st.status.connectionState === 'connected') {
      title.textContent = t('popupEmptyConnectedTitle');
      desc.textContent = t('popupEmptyConnectedDesc');
    } else if (st.status.connectionState === 'auth_required') {
      title.textContent = t('popupEmptyAuthTitle');
      desc.textContent = t('popupEmptyAuthDesc');
    } else {
      title.textContent = t('popupEmptyOfflineTitle');
      desc.textContent = t('popupEmptyOfflineDesc', [st.status.serverUrl]);
    }
    empty.append(title, desc);
    otpList.appendChild(empty);
    return;
  }

  for (const item of st.otps) {
    const card = document.createElement('article');
    card.className = 'otp-card';

    const top = document.createElement('div');
    top.className = 'otp-top';

    const codeGroup = document.createElement('div');
    codeGroup.className = 'otp-code-group';
    const codeSpan = document.createElement('span');
    codeSpan.className = 'otp-code';
    codeSpan.setAttribute('translate', 'no');
    codeSpan.textContent = item.code;
    codeGroup.appendChild(codeSpan);

    if (item.fromSpam) {
      const sp = document.createElement('span');
      sp.className = 'pill spam';
      sp.textContent = t('badgeSpam');
      codeGroup.appendChild(sp);
    }

    if (item.simulated) {
      const p = document.createElement('span');
      p.className = 'pill sim';
      p.textContent = t('badgeSimulated');
      codeGroup.appendChild(p);
    } else if (item.matchLevel === 'exact_domain' || item.matchLevel === 'root_domain') {
      const p = document.createElement('span');
      p.className = 'pill match';
      p.textContent = t('badgeSiteMatch');
      codeGroup.appendChild(p);
    }

    const ttl = document.createElement('span');
    ttl.className = 'otp-ttl';
    ttl.setAttribute('data-expires-at', item.expiresAt);
    ttl.textContent = formatRemaining(item.expiresAt);

    top.append(codeGroup, ttl);

    const meta = document.createElement('div');
    meta.className = 'otp-meta';
    const chPill = document.createElement('span');
    chPill.className = item.channel === 'sms' ? 'pill sms' : 'pill email';
    chPill.textContent = item.channel === 'sms' ? t('channelSms') : t('channelEmail');
    const issuer = document.createElement('span');
    issuer.className = 'otp-issuer';
    issuer.textContent = item.issuer || t('defaultIssuerGeneric');
    const src = document.createElement('span');
    src.className = 'otp-source';
    src.textContent = item.sourceLabel ? `· ${item.sourceLabel}` : '';
    meta.append(chPill, issuer, src);

    const actions = document.createElement('div');
    actions.className = 'otp-actions';

    const btnCopy = document.createElement('button');
    btnCopy.type = 'button';
    btnCopy.className = 'btn btn-primary btn-sm';
    btnCopy.textContent = t('commonCopy');
    btnCopy.addEventListener('click', async () => {
      await navigator.clipboard.writeText(item.code);
      showToast(t('popupCopiedToast', [item.code]));
    });

    const btnFill = document.createElement('button');
    btnFill.type = 'button';
    btnFill.className = 'btn btn-sm';
    btnFill.textContent = t('popupFillPage');
    btnFill.addEventListener('click', async () => {
      const res = await sendToSW<{ ok: boolean; error?: string }>({
        type: 'UI_FILL_ACTIVE_TAB',
        otpId: item.id,
      });
      if (res.ok) {
        window.close();
      } else {
        showToast(res.error || t('popupNoInputToast'));
      }
    });

    const btnUsed = document.createElement('button');
    btnUsed.type = 'button';
    btnUsed.className = 'btn btn-sm';
    btnUsed.textContent = t('commonMarkRead');
    btnUsed.disabled = markAllBusy;
    btnUsed.addEventListener('click', async () => {
      if (markAllBusy) return;
      btnUsed.disabled = true;
      btnUsed.textContent = t('commonWorking');
      try {
        const res = await sendToSW<MarkReadBatchResponse>({ type: 'UI_MARK_USED', otpId: item.id });
        if (!res?.ok) {
          showToast(res?.reason === 'auth_required' ? t('popupNeedSecretToast') : t('popupMarkReadFailToast'));
        }
      } catch {
        showToast(t('popupMarkReadFailToast'));
      } finally {
        await refresh();
      }
    });

    actions.append(btnCopy, btnFill, btnUsed);
    card.append(top, meta, actions);
    otpList.appendChild(card);
  }
}

async function switchMode(mode: AutofillMode): Promise<void> {
  if (!currentState || currentState.settings.autofillMode === mode) return;
  await sendToSW({
    type: 'UI_SAVE_SETTINGS',
    settings: { ...currentState.settings, autofillMode: mode },
  });
  await refresh();
}

modeDropdown.addEventListener('click', () => void switchMode('dropdown'));
modeAuto.addEventListener('click', () => void switchMode('auto'));

btnToggleSite.addEventListener('click', async () => {
  if (!currentState?.activeTabHost) return;
  const nextDisabled = !currentState.activeTabDisabled;
  await sendToSW({
    type: 'UI_TOGGLE_SITE_DISABLED',
    host: currentState.activeTabHost,
    disabled: nextDisabled,
  });
  await refresh();
});

btnMarkAllRead.addEventListener('click', async () => {
  if (markAllBusy || !currentState || currentState.otps.length === 0) return;
  const otpIds = currentState.otps.map((o) => o.id);
  markAllBusy = true;
  render(currentState);
  try {
    const res = await sendToSW<MarkReadBatchResponse>({
      type: 'UI_MARK_ALL_USED',
      otpIds,
    });
    if (res?.ok) {
      if (res.markedCount > 0) {
        showToast(t('popupMarkAllDoneToast', [res.markedCount]));
      }
    } else if (res?.reason === 'auth_required') {
      showToast(t('popupNeedSecretToast'));
    } else if (res && res.markedCount > 0) {
      showToast(t('popupMarkAllPartialToast', [res.markedCount, res.failedCount]));
    } else {
      showToast(t('popupMarkAllFailToast'));
    }
  } catch {
    showToast(t('popupMarkAllFailToast'));
  } finally {
    markAllBusy = false;
    await refresh();
  }
});

btnSaveSecret.addEventListener('click', async () => {
  if (!currentState) return;
  const sec = secretInput.value.trim();
  if (!sec) {
    showToast(t('popupEnterSecretToast'));
    secretInput.focus();
    return;
  }
  await sendToSW({
    type: 'UI_SAVE_SETTINGS',
    settings: currentState.settings,
    sessionSecret: sec,
  });
  secretInput.value = '';
  showToast(t('popupConnectingSecretToast'));
  setTimeout(() => void refresh(), 500);
});

secretInput.addEventListener('keydown', (e) => {
  if (e.key === 'Enter') btnSaveSecret.click();
});

btnReconnect.addEventListener('click', async () => {
  await sendToSW({ type: 'UI_RECONNECT' });
  showToast(t('popupReconnectingToast'));
  setTimeout(() => void refresh(), 400);
});

btnDashboard.addEventListener('click', () => {
  const url = currentState?.settings.serverUrl || 'http://127.0.0.1:18492';
  void chrome.tabs.create({ url });
});

btnOptions.addEventListener('click', () => {
  void chrome.runtime.openOptionsPage();
});

// Live refresh whenever SW receives new/used/deleted OTPs or connection state changes.
chrome.runtime.onMessage.addListener((msg: { type?: string }) => {
  if (msg?.type === 'SW_POPUP_REFRESH') {
    void refresh();
  }
});

setInterval(() => {
  let hasExpired = false;
  otpList.querySelectorAll<HTMLElement>('[data-expires-at]').forEach((el) => {
    const exp = el.getAttribute('data-expires-at');
    if (!exp) return;
    if (Date.now() >= Date.parse(exp)) {
      hasExpired = true;
    } else {
      el.textContent = formatRemaining(exp);
    }
  });
  if (hasExpired) {
    void refresh();
  }
}, 1000);

void refresh();
