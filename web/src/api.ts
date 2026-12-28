import type {
  DesktopBootstrap,
  DiscoveredLANServer,
  EmailAccount,
  OAuthCapability,
  OAuthFlowStatus,
  OTPEntry,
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
    const msg =
      typeof data === 'object' && data && 'error' in data && typeof (data as { error: unknown }).error === 'string'
        ? (data as { error: string }).error
        : `请求失败 (${res.status})`;
    throw new APIError(res.status, msg);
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
  }) {
    return req<DesktopBootstrap>('/_desktop/prefs', {
      method: 'PUT',
      body: JSON.stringify(body),
    });
  },

  openDesktopURL(url: string) {
    return req<{ opened: boolean }>('/_desktop/open-url', {
      method: 'POST',
      body: JSON.stringify({ url }),
    });
  },

  discoverDesktopLAN(signal?: AbortSignal) {
    return req<{ items: DiscoveredLANServer[]; via: string }>('/_desktop/discover', {
      method: 'POST',
      signal,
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
