import { parseAndValidateServerUrl } from '../shared/domain';
import type {
  AutofillMode,
  ExtensionSettings,
  PopupStateResponse,
  TestConnectionResponse,
  TriggerPosition,
  TrustedUIToSWMessage,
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

function showBanner(msg: string, ok: boolean): void {
  formBanner.textContent = msg;
  formBanner.className = ok ? 'banner ok' : 'banner err';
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

async function ensureHostPermissionIfNeeded(rawUrl: string): Promise<{ ok: true } | { ok: false; error: string }> {
  const parsed = parseAndValidateServerUrl(rawUrl);
  if (!parsed.ok) return { ok: false, error: parsed.error };
  if (parsed.isLoopback) return { ok: true };
  if (!chrome.permissions?.request) return { ok: true };

  const pattern = `${parsed.origin}/*`;
  const already = await chrome.permissions.contains({ origins: [pattern] });
  if (already) return { ok: true };
  const granted = await chrome.permissions.request({ origins: [pattern] });
  if (!granted) {
    return { ok: false, error: `未获得访问 ${parsed.origin} 的网络权限, 无法连接该远程服务` };
  }
  return { ok: true };
}

async function sendToSW<T>(msg: TrustedUIToSWMessage): Promise<T> {
  return (await chrome.runtime.sendMessage(msg)) as T;
}

async function loadInitial(): Promise<void> {
  const st = await sendToSW<PopupStateResponse>({ type: 'UI_GET_STATE' });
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

  if (st.status.hasSessionSecret) {
    secretInput.placeholder = '当前浏览器会话已保存密钥 (留空保持不变)';
    secretStatus.textContent = '当前会话已载入访问密钥 (仅内存保存, 更换服务地址时自动清空).';
  }
  updateModeVisibility();
}

form.querySelectorAll<HTMLInputElement>('input[name="autofillMode"]').forEach((r) => {
  r.addEventListener('change', updateModeVisibility);
});

wireSpamAutofillConfirmation({
  checkbox: allowSpamAutofillCheck,
  dialog: spamConfirmDialog,
  cancelBtn: btnSpamCancel,
  confirmBtn: btnSpamConfirm,
  onConfirmed: () => {
    showBanner('已勾选「允许垃圾箱验证码自动填入」, 请点击下方「保存设置」生效', true);
  },
});

btnClearSecret.addEventListener('click', async () => {
  const st = await sendToSW<PopupStateResponse>({ type: 'UI_GET_STATE' });
  await sendToSW({
    type: 'UI_SAVE_SETTINGS',
    settings: st.settings,
    clearSecret: true,
  });
  secretInput.value = '';
  secretInput.placeholder = '未开启保护请留空';
  secretStatus.textContent = '已清除当前会话访问密钥.';
  showBanner('已清除会话访问密钥', true);
});

btnTest.addEventListener('click', async () => {
  testResult.className = 'test-result';
  testResult.textContent = '正在测试连接与实时通道…';

  const perm = await ensureHostPermissionIfNeeded(serverUrlInput.value);
  if (!perm.ok) {
    testResult.className = 'test-result err';
    testResult.textContent = perm.error;
    return;
  }

  const res = await sendToSW<TestConnectionResponse>({
    type: 'UI_TEST_CONNECTION',
    serverUrl: serverUrlInput.value,
    sessionSecret: secretInput.value.trim() || undefined,
  });
  testResult.className = res.ok ? 'test-result ok' : 'test-result err';
  testResult.textContent = res.message;
});

form.addEventListener('submit', async (e) => {
  e.preventDefault();
  formBanner.hidden = true;

  const urlCheck = parseAndValidateServerUrl(serverUrlInput.value);
  if (!urlCheck.ok) {
    showBanner(urlCheck.error, false);
    serverUrlInput.focus();
    return;
  }

  const originCheck = validateTrustedOrigins(parseLines(trustedOriginsText.value));
  if (!originCheck.ok) {
    showBanner(originCheck.error, false);
    trustedOriginsText.focus();
    return;
  }

  const perm = await ensureHostPermissionIfNeeded(urlCheck.normalizedUrl);
  if (!perm.ok) {
    showBanner(perm.error, false);
    return;
  }

  const settings: ExtensionSettings = {
    serverUrl: urlCheck.normalizedUrl,
    autofillMode: getSelectedMode(),
    autoSubmit: autoSubmitCheck.checked,
    triggerPosition: getSelectedTriggerPosition(),
    allowSpamAutofill: allowSpamAutofillCheck.checked,
    autoCopyNewOtp: autoCopyCheck.checked,
    disabledHosts: parseLines(disabledHostsText.value),
    trustedAnyOtpOrigins: originCheck.origins,
  };

  const res = await sendToSW<{ ok: boolean; error?: string }>({
    type: 'UI_SAVE_SETTINGS',
    settings,
    sessionSecret: secretInput.value.trim() || undefined,
  });

  if (!res.ok) {
    showBanner(res.error || '保存失败', false);
    return;
  }
  secretInput.value = '';
  showBanner('设置已保存并重新同步实时连接', true);
  await loadInitial();
});

void loadInitial();
