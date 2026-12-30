import { applyStaticI18n, setActiveLanguage, t } from '../shared/i18n';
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

applyStaticI18n(document);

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

  // Auth box
  authBox.hidden = st.status.connectionState !== 'auth_required';

  // Error banner
  if (
    st.status.lastError &&
    st.status.connectionState !== 'connected' &&
    st.status.connectionState !== 'auth_required'
  ) {
    errorBox.textContent = st.status.lastError;
    errorBox.hidden = false;
  } else {
    errorBox.hidden = true;
  }

  // Mode buttons
  modeDropdown.setAttribute('aria-pressed', String(st.settings.autofillMode === 'dropdown'));
  modeAuto.setAttribute('aria-pressed', String(st.settings.autofillMode === 'auto'));

  // Site pause button
  if (st.activeTabHost) {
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
