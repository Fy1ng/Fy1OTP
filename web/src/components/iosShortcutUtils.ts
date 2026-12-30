export interface IosShortcutServerInfo {
  lanEnabled?: boolean;
  lanEndpoints?: string[];
}

export interface IosShortcutConfig {
  ready: boolean;
  endpoint: string;
  authEnabled: boolean;
  authHeaderName: string;
  authHeaderExample: string;
  jsonTemplate: string;
}

const FALLBACK_ENDPOINT_PLACEHOLDER = 'http://<电脑局域网IP>:18492/api/v1/ingest/sms';
export const IOS_SHORTCUT_JSON_TEMPLATE =
  '{ "body": "短信正文", "sender": "发件号码(可选)", "deviceName": "iPhone" }';

function isLoopbackBaseUrl(raw: string): boolean {
  try {
    const u = new URL(raw);
    const h = u.hostname.toLowerCase();
    return h === 'localhost' || h === '127.0.0.1' || h === '::1' || h === '[::1]';
  } catch {
    return false;
  }
}

function normalizeBaseUrl(raw: string): string | null {
  const trimmed = raw.trim();
  if (!trimmed) return null;
  try {
    const u = new URL(trimmed);
    if (u.protocol !== 'http:' && u.protocol !== 'https:') return null;
    return trimmed.replace(/\/+$/, '');
  } catch {
    return null;
  }
}

/**
 * Resolves the live HTTP POST ingest URL & payload metadata for iOS Shortcuts Personal Automation.
 * Never presents a 127.0.0.1 loopback address as an iPhone-reachable endpoint.
 */
export function buildIosShortcutConfig(
  info: IosShortcutServerInfo | null | undefined,
  authEnabled: boolean
): IosShortcutConfig {
  const endpoints = Array.isArray(info?.lanEndpoints) ? info.lanEndpoints : [];
  let reachableBase: string | null = null;

  if (info?.lanEnabled) {
    for (const candidate of endpoints) {
      const normalized = normalizeBaseUrl(candidate);
      if (normalized && !isLoopbackBaseUrl(normalized)) {
        reachableBase = normalized;
        break;
      }
    }
  }

  return {
    ready: Boolean(info?.lanEnabled && reachableBase),
    endpoint: reachableBase ? `${reachableBase}/api/v1/ingest/sms` : FALLBACK_ENDPOINT_PLACEHOLDER,
    authEnabled: Boolean(authEnabled),
    authHeaderName: 'Authorization',
    authHeaderExample: 'Bearer <你的访问密钥>',
    jsonTemplate: IOS_SHORTCUT_JSON_TEMPLATE,
  };
}
