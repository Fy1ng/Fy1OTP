import { parseAndValidateServerUrl } from '../shared/domain';
import {
  DEFAULT_SETTINGS,
  type AutofillMode,
  type ExtensionSettings,
  type PopupStateResponse,
  type TestConnectionResponse,
  type TriggerPosition,
  type TrustedUIToSWMessage,
} from '../shared/types';
import { wireSpamAutofillConfirmation } from './spam-confirm';

const form = document.getElementById('settings-form') as HTMLFormElement;
const serverUrlInput = document.getElementById('server-url') as HTMLInputElement;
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
let lastSavedSettings: ExtensionSettings = { ...DEFAULT_SETTINGS };
let saveChain: Promise<void> = Promise.resolve();
let textDebounceTimer: ReturnType<typeof setTimeout> | null = null;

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
  spamAutofillHint.textContent =
    mode === 'auto'
      ? '开启后, 在「零确认自动填入」模式下, 命中当前网站域名的垃圾邮件验证码也会自动填入; 关闭时仅在下拉列表和扩展弹窗中标出「垃圾箱」供手动选用.'
      : '当前为「下拉确认填入」模式, 该开关在切换为「零确认自动填入」后生效; 下拉列表中始终可手动选用标有「垃圾箱」的验证码.';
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
        return { ok: false, error: `无效的站点源 "${line}": 必须以 http:// 或 https:// 开头` };
      }
      out.push(u.origin);
    } catch {
      return { ok: false, error: `无效的站点源 "${line}": 请填写完整源 (例如 https://sso.whpu.edu.cn)` };
    }
  }
  return { ok: true, origins: out };
}

async function hasHostPermission(rawUrl: string): Promise<{ ok: true; origin: string } | { ok: false; needsGrant: boolean; origin?: string; error: string }> {
  const parsed = parseAndValidateServerUrl(rawUrl);
  if (!parsed.ok) return { ok: false, needsGrant: false, error: parsed.error };
  if (parsed.isLoopback || !chrome.permissions?.contains) {
    return { ok: true, origin: parsed.origin };
  }
  const already = await chrome.permissions.contains({ origins: [`${parsed.origin}/*`] });
  if (already) return { ok: true, origin: parsed.origin };
  return {
    ok: false,
    needsGrant: true,
    origin: parsed.origin,
    error: `连接远程地址 ${parsed.origin} 需要授予网络访问权限`,
  };
}

async function requestHostPermission(rawUrl: string): Promise<{ ok: true } | { ok: false; error: string }> {
  const parsed = parseAndValidateServerUrl(rawUrl);
  if (!parsed.ok) return { ok: false, error: parsed.error };
  if (parsed.isLoopback || !chrome.permissions?.request) return { ok: true };
  const pattern = `${parsed.origin}/*`;
  if (chrome.permissions?.contains && (await chrome.permissions.contains({ origins: [pattern] }))) {
    return { ok: true };
  }
  try {
    const granted = await chrome.permissions.request({ origins: [pattern] });
    if (!granted) {
      return { ok: false, error: `未获得访问 ${parsed.origin} 的网络权限, 无法连接该远程服务` };
    }
    return { ok: true };
  } catch {
    return { ok: false, error: `连接远程地址 ${parsed.origin} 需要点击按钮授予网络访问权限` };
  }
}

async function sendToSW<T>(msg: TrustedUIToSWMessage): Promise<T> {
  return (await chrome.runtime.sendMessage(msg)) as T;
}

function updateSecretHint(hasSecret: boolean): void {
  if (hasSecret) {
    secretInput.placeholder = '当前浏览器会话已保存密钥 (留空保持不变)';
    secretStatus.textContent = '当前会话已载入访问密钥 (仅内存保存, 更换服务地址时自动清空).';
  } else {
    secretInput.placeholder = '未开启保护请留空';
    secretStatus.textContent = '仅保存在当前浏览器会话内存中, 不落盘; 更换服务地址时自动清空旧密钥.';
  }
}

interface AutoSaveOptions {
  includeSecret?: boolean;
  strictUrl?: boolean;
  allowPermissionPrompt?: boolean;
}

function queueAutoSave(opts: AutoSaveOptions = {}): Promise<void> {
  if (!initialized) return Promise.resolve();
  const run = saveChain.then(() => performAutoSave(opts));
  saveChain = run.catch(() => undefined);
  return run;
}

async function performAutoSave(opts: AutoSaveOptions): Promise<void> {
  let effectiveServerUrl = lastSavedSettings.serverUrl;
  let bannerError: { msg: string; action?: { label: string; onClick: () => void } } | null = null;

  const urlCheck = parseAndValidateServerUrl(serverUrlInput.value);
  if (urlCheck.ok) {
    const permCheck = await hasHostPermission(urlCheck.normalizedUrl);
    if (permCheck.ok) {
      effectiveServerUrl = urlCheck.normalizedUrl;
    } else if (permCheck.needsGrant) {
      if (opts.allowPermissionPrompt) {
        const granted = await requestHostPermission(urlCheck.normalizedUrl);
        if (granted.ok) {
          effectiveServerUrl = urlCheck.normalizedUrl;
        } else {
          bannerError = {
            msg: granted.error,
            action: {
              label: '授予权限并连接',
              onClick: () => {
                void queueAutoSave({ strictUrl: true, allowPermissionPrompt: true, includeSecret: true });
              },
            },
          };
        }
      } else {
        bannerError = {
          msg: permCheck.error,
          action: {
            label: '授予权限并连接',
            onClick: () => {
              void queueAutoSave({ strictUrl: true, allowPermissionPrompt: true, includeSecret: true });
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

  let effectiveOrigins = lastSavedSettings.trustedAnyOtpOrigins;
  const originCheck = validateTrustedOrigins(parseLines(trustedOriginsText.value));
  if (originCheck.ok) {
    effectiveOrigins = originCheck.origins;
  } else if (!bannerError) {
    bannerError = { msg: originCheck.error };
  }

  const nextSettings: ExtensionSettings = {
    serverUrl: effectiveServerUrl,
    autofillMode: getSelectedMode(),
    autoSubmit: autoSubmitCheck.checked,
    triggerPosition: getSelectedTriggerPosition(),
    allowSpamAutofill: allowSpamAutofillCheck.checked,
    autoCopyNewOtp: autoCopyCheck.checked,
    disabledHosts: parseLines(disabledHostsText.value),
    trustedAnyOtpOrigins: effectiveOrigins,
  };

  const pendingSecret = opts.includeSecret ? secretInput.value.trim() : '';

  const res = await sendToSW<{ ok: boolean; settings?: ExtensionSettings; error?: string }>({
    type: 'UI_SAVE_SETTINGS',
    settings: nextSettings,
    sessionSecret: pendingSecret || undefined,
  });

  if (!res.ok) {
    showErrorBanner(res.error || '自动保存失败');
    return;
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

  if (pendingSecret) {
    secretInput.value = '';
    updateSecretHint(true);
  } else if (prevOrigin && nextOrigin && prevOrigin !== nextOrigin) {
    updateSecretHint(false);
  }

  if (bannerError) {
    showErrorBanner(bannerError.msg, bannerError.action);
  } else {
    hideBanner();
  }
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

async function loadInitial(): Promise<void> {
  const st = await sendToSW<PopupStateResponse>({ type: 'UI_GET_STATE' });
  lastSavedSettings = { ...st.settings };
  serverUrlInput.value = st.settings.serverUrl;
  const radio = form.querySelector<HTMLInputElement>(
    `input[name="autofillMode"][value="${st.settings.autofillMode}"]`
  );
  if (radio) radio.checked = true;
  const posRadio = form.querySelector<HTMLInputElement>(
    `input[name="triggerPosition"][value="${st.settings.triggerPosition || 'auto'}"]`
  );
  if (posRadio) posRadio.checked = true;
  allowSpamAutofillCheck.checked = Boolean(st.settings.allowSpamAutofill);
  autoSubmitCheck.checked = st.settings.autoSubmit;
  autoCopyCheck.checked = Boolean(st.settings.autoCopyNewOtp);
  disabledHostsText.value = st.settings.disabledHosts.join('\n');
  trustedOriginsText.value = st.settings.trustedAnyOtpOrigins.join('\n');

  updateSecretHint(st.status.hasSessionSecret);
  updateModeVisibility();
  initialized = true;
}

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

// Connection inputs: auto-save on change (blur / Enter) so half-typed URLs/secrets never reset sessions
serverUrlInput.addEventListener('change', () => {
  void queueAutoSave({ strictUrl: true, includeSecret: true });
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
  if (textDebounceTimer !== null) {
    flushTextareaSave();
  }
});

// Pressing Enter inside any single-line input triggers immediate save without page reload
form.addEventListener('submit', (e) => {
  e.preventDefault();
  if (textDebounceTimer !== null) {
    clearTimeout(textDebounceTimer);
    textDebounceTimer = null;
  }
  void queueAutoSave({ strictUrl: true, includeSecret: true, allowPermissionPrompt: true });
});

btnClearSecret.addEventListener('click', () => {
  const run = saveChain.then(async () => {
    const res = await sendToSW<{ ok: boolean; settings?: ExtensionSettings; error?: string }>({
      type: 'UI_SAVE_SETTINGS',
      settings: lastSavedSettings,
      clearSecret: true,
    });
    if (!res.ok) {
      showErrorBanner(res.error || '清除会话密钥失败');
      return;
    }
    secretInput.value = '';
    updateSecretHint(false);
    hideBanner();
  });
  saveChain = run.catch(() => undefined);
});

btnTest.addEventListener('click', async () => {
  testResult.className = 'test-result';
  testResult.textContent = '正在测试连接与实时通道…';

  const perm = await requestHostPermission(serverUrlInput.value);
  if (!perm.ok) {
    testResult.className = 'test-result err';
    testResult.textContent = perm.error;
    return;
  }

  // Permission is now granted; persist valid serverUrl/secret if it was waiting on grant.
  void queueAutoSave({ strictUrl: true, includeSecret: true });

  const res = await sendToSW<TestConnectionResponse>({
    type: 'UI_TEST_CONNECTION',
    serverUrl: serverUrlInput.value,
    sessionSecret: secretInput.value.trim() || undefined,
  });
  testResult.className = res.ok ? 'test-result ok' : 'test-result err';
  testResult.textContent = res.message;
});

void loadInitial();
