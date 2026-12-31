import type {
  AccountSyncSession,
  DesktopBootstrap,
  DesktopNotifyMode,
  DesktopNotifyTrigger,
  DiscoveredLANServer,
  EmailAccount,
  OAuthCapability,
  OAuthFlowStatus,
  OTPEntry,
  PairedDevice,
  PairingSession,
  ServerInfo,
  ServerSettings,
} from './types';

export class APIError extends Error {
  status: number;
  constructor(status: number, message: string) {
    super(message);
    this.status = status;
  }
}

function normalizeServerErrorText(status: number, raw: string): string {
  const trimmed = raw.trim();
  if (!trimmed) {
    return `服务请求失败 (HTTP ${status})`;
  }
  const lower = trimmed.toLowerCase();
  if (lower.startsWith('<!doctype') || lower.startsWith('<html') || /<\/?[a-z][\s\S]*>/i.test(trimmed)) {
    if (status === 404) return '未检测到运行中的 Fy1OTP 服务接口 (HTTP 404)';
    if (status === 502 || status === 503 || status === 504) {
      return `后端服务暂时不可用或网关连接失败 (HTTP ${status})`;
    }
    return `服务返回了非预期页面响应 (HTTP ${status})`;
  }
  if (lower === 'not found' || lower === '404 page not found') {
    return '未检测到运行中的 Fy1OTP 服务接口, 请确认后台服务已启动或检查目标地址';
  }
  if (lower === 'unauthorized') {
    return '访问未授权, 请输入正确的访问密钥';
  }
  if (lower === 'forbidden') {
    return '当前主机或来源无权访问该接口';
  }
  return trimmed
    .replace(/connectex:\s*No connection could be made because the target machine actively refused it\.?/gi, '目标主机拒绝连接')
    .replace(/connection refused/gi, '目标主机拒绝连接')
    .replace(/i\/o timeout|context deadline exceeded/gi, '连接超时')
    .replace(/no such host/gi, '主机名无法解析');
}

export function humanizeConnectionError(
  err: unknown,
  opts?: { isRemote?: boolean; remoteUrl?: string }
): string {
  if (err instanceof APIError) {
    if (err.status === 404) {
      if (opts?.isRemote && opts.remoteUrl) {
        return `远程地址 ${opts.remoteUrl} 未响应 Fy1OTP 接口, 请检查地址与端口是否正确`;
      }
      return '未检测到运行中的 Fy1OTP 服务接口, 请确认后台服务已正常启动';
    }
    return normalizeServerErrorText(err.status, err.message);
  }
  const raw = err instanceof Error ? err.message.trim() : String(err ?? '').trim();
  const lower = raw.toLowerCase();
  if (
    !raw ||
    lower.includes('failed to fetch') ||
    lower.includes('networkerror') ||
    lower.includes('load failed') ||
    lower.includes('network request failed')
  ) {
    if (opts?.isRemote) {
      return opts.remoteUrl
        ? `无法连接到远程服务 ${opts.remoteUrl}, 请确认目标主机在线且网络可达`
        : '远程模式尚未配置可用的服务器地址';
    }
    return '无法连接到本机 Fy1OTP 服务, 请确认后台服务已启动';
  }
  return normalizeServerErrorText(0, raw);
}

async function req<T>(path: string, init?: RequestInit): Promise<T> {
  const res = await fetch(path, {
    credentials: 'same-origin',
    ...init,
    headers: {
      'Content-Type': 'application/json',
      ...(init?.headers ?? {}),
    },
  });
  const text = await res.text();
  let data: unknown = {};
  if (text) {
    try {
      data = JSON.parse(text);
    } catch {
      data = { error: text };
    }
  }
  if (!res.ok) {
    const rawMsg =
      typeof data === 'object' && data && 'error' in data && typeof (data as { error: unknown }).error === 'string'
        ? (data as { error: string }).error
        : '';
    throw new APIError(res.status, normalizeServerErrorText(res.status, rawMsg));
  }
  return data as T;
}

export const api = {
  async getDesktopBootstrap(): Promise<DesktopBootstrap | null> {
    try {
      const res = await fetch('/_desktop/bootstrap', { credentials: 'same-origin' });
      if (!res.ok) return null;
      return (await res.json()) as DesktopBootstrap;
    } catch {
      return null;
    }
  },

  updateDesktopPrefs(body: {
    mode?: 'local' | 'remote';
    remoteUrl?: string;
    newRemoteToken?: string;
    clearRemoteToken?: boolean;
    startHidden?: boolean;
    autoStart?: boolean;
    notifyMode?: DesktopNotifyMode;
    notifyTrigger?: DesktopNotifyTrigger;
    notifyDurationSec?: number;
    notifySound?: boolean;
    notifyHideCodeInNative?: boolean;
  }) {
    return req<DesktopBootstrap>('/_desktop/prefs', {
      method: 'PUT',
      body: JSON.stringify(body),
    });
  },

  testDesktopNotification(preview?: {
    notifyMode?: DesktopNotifyMode;
    notifyTrigger?: DesktopNotifyTrigger;
    notifyDurationSec?: number;
    notifySound?: boolean;
  }) {
    return req<{ ok: boolean }>('/_desktop/notify/test', {
      method: 'POST',
      body: JSON.stringify(preview ?? {}),
    });
  },

  openDesktopURL(url: string) {
    return req<{ opened: boolean }>('/_desktop/open-url', {
      method: 'POST',
      body: JSON.stringify({ url }),
    });
  },

  discoverDesktopLAN(opts?: { signal?: AbortSignal; includeSubnetFallback?: boolean }) {
    return req<{ items: DiscoveredLANServer[]; via: string }>('/_desktop/discover', {
      method: 'POST',
      body: JSON.stringify({ includeSubnetFallback: Boolean(opts?.includeSubnetFallback) }),
      signal: opts?.signal,
    });
  },

  ensureDesktopFirewall() {
    return req<DesktopBootstrap>('/_desktop/ensure-firewall', {
      method: 'POST',
    });
  },

  minimizeDesktopWindow() {
    return req<{ ok: boolean }>('/_desktop/window/minimize', {
      method: 'POST',
    });
  },

  toggleMaximizeDesktopWindow() {
    return req<{ maximized: boolean }>('/_desktop/window/toggle-maximize', {
      method: 'POST',
    });
  },

  closeDesktopWindow() {
    return req<{ ok: boolean }>('/_desktop/window/close', {
      method: 'POST',
    });
  },

  copyDesktopSecret(text: string) {
    return req<{ ok: boolean }>('/_desktop/clipboard/copy', {
      method: 'POST',
      body: JSON.stringify({ text }),
    });
  },

  health() {
    return req<{ service?: string; status: string; version: string; authRequired: boolean }>('/api/v1/health');
  },

  loginSession(secret: string) {
    return req<{ authenticated: boolean }>('/api/v1/auth/session', {
      method: 'POST',
      body: JSON.stringify({ secret }),
    });
  },

  logoutSession() {
    return req<{ authenticated: boolean }>('/api/v1/auth/session', { method: 'DELETE' });
  },

  info() {
    return req<ServerInfo>('/api/v1/info');
  },

  listOTPs(includeUsed = true) {
    return req<{ seq: number; items: OTPEntry[] }>(`/api/v1/otps?includeUsed=${includeUsed}`);
  },

  markUsed(id: string) {
    return req<{ changed: boolean; otp: OTPEntry }>(`/api/v1/otps/${encodeURIComponent(id)}/used`, {
      method: 'POST',
    });
  },

  deleteOTP(id: string) {
    return req<{ deleted: boolean }>(`/api/v1/otps/${encodeURIComponent(id)}`, { method: 'DELETE' });
  },

  clearOTPs() {
    return req<{ cleared: boolean }>('/api/v1/otps/clear', { method: 'POST' });
  },

  simulateOTP(body: { channel: 'sms' | 'email'; sender?: string; subject?: string; body: string }) {
    return req<{ accepted: boolean; reason?: string; otp?: OTPEntry }>('/api/v1/ingest/simulate', {
      method: 'POST',
      body: JSON.stringify(body),
    });
  },

  createPairing() {
    return req<PairingSession>('/api/v1/pairing/session', { method: 'POST' });
  },

  createAccountSyncSession(accountIds: string[]) {
    return req<AccountSyncSession>('/api/v1/accounts/sync/session', {
      method: 'POST',
      body: JSON.stringify({ accountIds }),
    });
  },

  cancelAccountSyncSession(syncId: string) {
    return req<{ cancelled: boolean }>(`/api/v1/accounts/sync/session/${encodeURIComponent(syncId)}`, {
      method: 'DELETE',
    });
  },

  listDevices() {
    return req<{ devices: PairedDevice[] }>('/api/v1/devices');
  },

  deleteDevice(id: string) {
    return req<{ deleted: boolean }>(`/api/v1/devices/${encodeURIComponent(id)}`, {
      method: 'DELETE',
    });
  },

  listAccounts() {
    return req<{ accounts: EmailAccount[] }>('/api/v1/accounts');
  },

  createAccount(body: Record<string, unknown>) {
    return req<EmailAccount>('/api/v1/accounts', {
      method: 'POST',
      body: JSON.stringify(body),
    });
  },

  updateAccount(id: string, body: Record<string, unknown>) {
    return req<EmailAccount>(`/api/v1/accounts/${encodeURIComponent(id)}`, {
      method: 'PUT',
      body: JSON.stringify(body),
    });
  },

  deleteAccount(id: string) {
    return req<{ deleted: boolean }>(`/api/v1/accounts/${encodeURIComponent(id)}`, {
      method: 'DELETE',
    });
  },

  reorderAccounts(ids: string[]) {
    return req<{ accounts: EmailAccount[] }>('/api/v1/accounts/reorder', {
      method: 'PUT',
      body: JSON.stringify({ ids }),
    });
  },

  testAccount(id: string) {
    return req<{ ok: boolean; message: string }>(`/api/v1/accounts/${encodeURIComponent(id)}/test`, {
      method: 'POST',
    });
  },

  checkAccountNow(id: string) {
    return req<{ triggered: boolean }>(`/api/v1/accounts/${encodeURIComponent(id)}/check-now`, {
      method: 'POST',
    });
  },

  checkAllAccountsNow() {
    return req<{ triggered: number }>('/api/v1/accounts/check-now', {
      method: 'POST',
    });
  },

  getSettings() {
    return req<ServerSettings>('/api/v1/settings');
  },

  updateSettings(body: Record<string, unknown>) {
    return req<ServerSettings>('/api/v1/settings', {
      method: 'PUT',
      body: JSON.stringify(body),
    });
  },

  getOAuthProviders() {
    return req<{ isLoopback: boolean; providers: OAuthCapability[] }>('/api/v1/oauth/providers');
  },

  startOAuth(body: {
    provider: string;
    mode: string;
    accountId: string;
    clientId?: string;
    clientSecret?: string;
    tenant?: string;
  }) {
    return req<OAuthFlowStatus>('/api/v1/oauth/start', {
      method: 'POST',
      body: JSON.stringify(body),
    });
  },

  oauthStatus(flowId: string) {
    return req<OAuthFlowStatus>(`/api/v1/oauth/status/${encodeURIComponent(flowId)}`);
  },
};

export function wsURL(): string {
  const proto = window.location.protocol === 'https:' ? 'wss:' : 'ws:';
  return `${proto}//${window.location.host}/ws`;
}
