import { parseAndValidateServerUrl } from './domain';
import { DEFAULT_SETTINGS, type ConnectionState, type ExtensionSettings } from './types';

export type DownloadRegion = 'cn' | 'global';
export type DownloadProvider = 'gitcode' | 'github';

export const GITCODE_RELEASES_URL = 'https://gitcode.com/Fy1ng/Fy1OTP/releases';
export const GITCODE_REPO_URL = 'https://gitcode.com/Fy1ng/Fy1OTP';
export const GITHUB_RELEASES_URL = 'https://github.com/Fy1ng/Fy1OTP/releases/latest';
export const GITHUB_REPO_URL = 'https://github.com/Fy1ng/Fy1OTP';

export interface DownloadLinks {
  region: DownloadRegion;
  primaryProvider: DownloadProvider;
  primaryUrl: string;
  altProvider: DownloadProvider;
  altUrl: string;
  docsUrl: string;
}

const CN_MAINLAND_TIMEZONES = new Set([
  'asia/shanghai',
  'asia/chongqing',
  'asia/chungking',
  'asia/harbin',
  'asia/urumqi',
  'asia/kashgar',
  'prc',
]);

/**
 * Zero-network region detection using the browser's local system timezone.
 * Preserves Fy1OTP's zero-external-requests privacy boundary and avoids VPN/proxy IP misdetection.
 */
export function detectDownloadRegion(explicitTimeZone?: string): DownloadRegion {
  let raw = typeof explicitTimeZone === 'string' ? explicitTimeZone.trim() : '';
  if (!raw) {
    try {
      raw = Intl.DateTimeFormat().resolvedOptions().timeZone || '';
    } catch {
      raw = '';
    }
  }
  const normalized = raw.trim().toLowerCase();
  if (normalized && CN_MAINLAND_TIMEZONES.has(normalized)) {
    return 'cn';
  }
  return 'global';
}

/**
 * Symmetric download routing:
 * - China mainland timezone -> GitCode primary + GitHub mirror
 * - Outside China mainland  -> GitHub primary + GitCode mirror
 */
export function getDownloadLinks(region: DownloadRegion = detectDownloadRegion()): DownloadLinks {
  if (region === 'cn') {
    return {
      region: 'cn',
      primaryProvider: 'gitcode',
      primaryUrl: GITCODE_RELEASES_URL,
      altProvider: 'github',
      altUrl: GITHUB_RELEASES_URL,
      docsUrl: GITCODE_REPO_URL,
    };
  }
  return {
    region: 'global',
    primaryProvider: 'github',
    primaryUrl: GITHUB_RELEASES_URL,
    altProvider: 'gitcode',
    altUrl: GITCODE_RELEASES_URL,
    docsUrl: GITHUB_REPO_URL,
  };
}

/**
 * Checks whether `rawUrl` points to the default local Fy1OTP desktop port (127.0.0.1:18492 or localhost:18492).
 */
export function isDefaultLocalServerUrl(rawUrl: string): boolean {
  const parsed = parseAndValidateServerUrl(rawUrl || DEFAULT_SETTINGS.serverUrl);
  if (!parsed.ok) return false;
  return (
    parsed.normalizedUrl === 'http://127.0.0.1:18492' ||
    parsed.normalizedUrl === 'http://localhost:18492'
  );
}

/**
 * Determines whether the extension should show the first-run "download & start client" guidance
 * instead of the normal disconnected error view.
 *
 * Strictly requires ALL three conditions:
 * 1. Currently `disconnected` (never overrides `connecting`, `auth_required`, `permission_required`, or `connected`)
 * 2. The extension has NEVER successfully connected to any server yet
 * 3. Still targeting the default local desktop URL (users who explicitly configured a LAN/remote URL
 *    should see normal connection diagnostics rather than a prompt to download the local desktop app)
 */
export function shouldShowClientInstallPrompt(input: {
  connectionState: ConnectionState;
  hasEverConnected: boolean;
  serverUrl: string;
}): boolean {
  if (input.hasEverConnected) return false;
  if (input.connectionState !== 'disconnected') return false;
  return isDefaultLocalServerUrl(input.serverUrl);
}

/**
 * Smooth upgrade heuristic for existing users updating from a version prior to onboarding tracking.
 * If an existing settings object already contains non-default server or user customization,
 * treat the user as already onboarded so they are not greeted with a brand-new install prompt.
 */
export function inferLegacyAlreadyConnected(rawSettings: Partial<ExtensionSettings> | undefined): boolean {
  if (!rawSettings || typeof rawSettings !== 'object') return false;
  if (typeof rawSettings.serverUrl === 'string' && rawSettings.serverUrl.trim()) {
    if (!isDefaultLocalServerUrl(rawSettings.serverUrl)) {
      return true;
    }
  }
  if (rawSettings.autofillMode === 'auto') return true;
  if (rawSettings.autoSubmit === true) return true;
  if (rawSettings.allowSpamAutofill === true) return true;
  if (rawSettings.autoCopyNewOtp === true) return true;
  if (Array.isArray(rawSettings.disabledHosts) && rawSettings.disabledHosts.length > 0) return true;
  if (Array.isArray(rawSettings.trustedAnyOtpOrigins) && rawSettings.trustedAnyOtpOrigins.length > 0) {
    return true;
  }
  return false;
}

/**
 * Opens the built-in onboarding page strictly once on a brand-new extension install,
 * never on extension updates or browser updates.
 */
export function shouldOpenWelcomeOnInstall(
  details: { reason?: string } | undefined,
  alreadyOpened: boolean
): boolean {
  if (alreadyOpened) return false;
  return details?.reason === 'install';
}
