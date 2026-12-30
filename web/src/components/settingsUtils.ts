export type RuntimeMode = 'local' | 'remote';

export interface RuntimeModeOption {
  value: RuntimeMode;
  label: string;
  hint: string;
}

export const RUNTIME_MODE_OPTIONS: readonly RuntimeModeOption[] = [
  {
    value: 'local',
    label: '本机独立运行',
    hint: '内嵌后台核心在本机运行，适合单机日常使用。',
  },
  {
    value: 'remote',
    label: '远程控制面板',
    hint: '作为轻面板连接局域网或家庭主机上的无头 Fy1OTP 服务。',
  },
] as const;

export function getRuntimeModeIndex(mode: RuntimeMode): number {
  const idx = RUNTIME_MODE_OPTIONS.findIndex((opt) => opt.value === mode);
  return idx >= 0 ? idx : 0;
}

export function getRuntimeModeOption(mode: RuntimeMode): RuntimeModeOption {
  return RUNTIME_MODE_OPTIONS[getRuntimeModeIndex(mode)];
}

export function nextRuntimeModeByKey(current: RuntimeMode, key: string): RuntimeMode | null {
  const len = RUNTIME_MODE_OPTIONS.length;
  const idx = getRuntimeModeIndex(current);
  switch (key) {
    case 'ArrowRight':
    case 'ArrowDown':
      return RUNTIME_MODE_OPTIONS[(idx + 1) % len].value;
    case 'ArrowLeft':
    case 'ArrowUp':
      return RUNTIME_MODE_OPTIONS[(idx - 1 + len) % len].value;
    case 'Home':
      return RUNTIME_MODE_OPTIONS[0].value;
    case 'End':
      return RUNTIME_MODE_OPTIONS[len - 1].value;
    default:
      return null;
  }
}

export function normalizeRemoteUrl(raw: string | null | undefined): string {
  return (raw ?? '').trim().replace(/\/+$/, '');
}

export interface DesktopRuntimeDraft {
  mode: RuntimeMode;
  remoteUrl: string;
  newRemoteToken: string;
}

export interface DesktopRuntimeSaved {
  mode: RuntimeMode;
  remoteUrl: string;
}

export function isDesktopRuntimeDirty(
  draft: DesktopRuntimeDraft,
  saved: DesktopRuntimeSaved | null | undefined
): boolean {
  if (!saved) return false;
  if (draft.mode !== saved.mode) return true;
  if (draft.mode === 'remote') {
    if (normalizeRemoteUrl(draft.remoteUrl) !== normalizeRemoteUrl(saved.remoteUrl)) {
      return true;
    }
    if (draft.newRemoteToken.trim() !== '') {
      return true;
    }
  }
  return false;
}

export function normalizeAllowedHosts(raw: string | readonly string[] | null | undefined): string[] {
  if (!raw) return [];
  const items = typeof raw === 'string' ? raw.split(',') : raw;
  return items.map((s) => s.trim()).filter(Boolean);
}

export interface ServerSettingsDraft {
  lanEnabled: boolean;
  listenAddr: string;
  otpTtlSeconds: number;
  globalProxy: string;
  monitorSpam: boolean;
  allowedHostsText: string;
  authEnabled: boolean;
  newSharedSecret: string;
}

export interface ServerSettingsSaved {
  lanEnabled: boolean;
  listenAddr: string;
  otpTtlSeconds: number;
  globalProxy: string;
  monitorSpam?: boolean;
  allowedHosts?: readonly string[];
  authEnabled: boolean;
}

export function isServerSettingsDirty(
  draft: ServerSettingsDraft,
  saved: ServerSettingsSaved | null | undefined
): boolean {
  if (!saved) return false;
  if (draft.lanEnabled !== saved.lanEnabled) return true;
  if (draft.listenAddr.trim() !== (saved.listenAddr ?? '').trim()) return true;
  if (Number(draft.otpTtlSeconds) !== Number(saved.otpTtlSeconds)) return true;
  if (draft.globalProxy.trim() !== (saved.globalProxy ?? '').trim()) return true;
  if (Boolean(draft.monitorSpam) !== Boolean(saved.monitorSpam ?? true)) return true;
  if (draft.authEnabled !== saved.authEnabled) return true;
  if (draft.authEnabled && draft.newSharedSecret.trim() !== '') return true;

  const draftHosts = normalizeAllowedHosts(draft.allowedHostsText);
  const savedHosts = normalizeAllowedHosts(saved.allowedHosts);
  if (draftHosts.length !== savedHosts.length) return true;
  for (let i = 0; i < draftHosts.length; i++) {
    if (draftHosts[i] !== savedHosts[i]) return true;
  }
  return false;
}

export function isLoopbackListenAddr(raw: string): boolean {
  const trimmed = raw.trim();
  if (!trimmed) return true;
  const colon = trimmed.lastIndexOf(':');
  const hostPart = (colon >= 0 ? trimmed.slice(0, colon) : trimmed)
    .replace(/^\[|\]$/g, '')
    .toLowerCase();
  const isIpv4Loopback = /^127(?:\.(?:25[0-5]|2[0-4]\d|1?\d?\d)){3}$/.test(hostPart);
  return (
    isIpv4Loopback ||
    hostPart === 'localhost' ||
    hostPart === '::1' ||
    hostPart === '0:0:0:0:0:0:0:1'
  );
}

export function toggleLanListenAddr(listenAddr: string, lanEnabled: boolean): string {
  const trimmed = listenAddr.trim();
  const lastColon = trimmed.lastIndexOf(':');
  const rawPort = lastColon >= 0 ? Number(trimmed.slice(lastColon + 1)) : 0;
  const port = Number.isInteger(rawPort) && rawPort >= 1 && rawPort <= 65535 ? rawPort : 18492;
  return lanEnabled ? `0.0.0.0:${port}` : `127.0.0.1:${port}`;
}
