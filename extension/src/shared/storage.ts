import { parseAndValidateServerUrl } from './domain';
import {
  DEFAULT_SETTINGS,
  type AutofillMode,
  type ExtensionSettings,
  type SpamAutofillPolicy,
  type TriggerPosition,
} from './types';

const SETTINGS_KEY = 'fy1otp_settings_v1';
const SESSION_SECRET_KEY = 'fy1otp_session_secret_v1';

function sanitizeAutofillMode(raw: unknown): AutofillMode {
  if (raw === 'auto' || raw === 'confirm' || raw === 'dropdown') return raw;
  return DEFAULT_SETTINGS.autofillMode;
}

function sanitizeTriggerPosition(raw: unknown): TriggerPosition {
  if (raw === 'outside_right' || raw === 'outside_left' || raw === 'auto') return raw;
  return DEFAULT_SETTINGS.triggerPosition;
}

function sanitizeSpamPolicy(raw: unknown): SpamAutofillPolicy {
  if (raw === 'manual' || raw === 'confirm') return raw;
  return DEFAULT_SETTINGS.spamAutofillPolicy;
}

/**
 * Restricts chrome.storage.session strictly to trusted extension contexts (SW, Popup, Options)
 * so injected content scripts can NEVER read the session access secret.
 */
export async function hardenSessionStorageAccess(): Promise<void> {
  try {
    if (chrome.storage?.session?.setAccessLevel) {
      await chrome.storage.session.setAccessLevel({ accessLevel: 'TRUSTED_CONTEXTS' });
    }
  } catch {
    // Non-fatal on browsers without setAccessLevel
  }
}

export async function loadSettings(): Promise<ExtensionSettings> {
  const res = await chrome.storage.local.get(SETTINGS_KEY);
  const raw = (res?.[SETTINGS_KEY] ?? {}) as Partial<ExtensionSettings>;
  const urlCheck = parseAndValidateServerUrl(raw.serverUrl || DEFAULT_SETTINGS.serverUrl);
  return {
    serverUrl: urlCheck.ok ? urlCheck.normalizedUrl : DEFAULT_SETTINGS.serverUrl,
    autofillMode: sanitizeAutofillMode(raw.autofillMode),
    autoSubmit: Boolean(raw.autoSubmit),
    triggerPosition: sanitizeTriggerPosition(raw.triggerPosition),
    spamAutofillPolicy: sanitizeSpamPolicy(raw.spamAutofillPolicy),
    autoCopyNewOtp: Boolean(raw.autoCopyNewOtp),
    disabledHosts: Array.isArray(raw.disabledHosts)
      ? raw.disabledHosts.filter((x): x is string => typeof x === 'string' && x.trim().length > 0)
      : [],
    trustedAnyOtpOrigins: Array.isArray(raw.trustedAnyOtpOrigins)
      ? raw.trustedAnyOtpOrigins.filter((x): x is string => typeof x === 'string' && x.trim().length > 0)
      : [],
  };
}

export async function loadSessionSecret(): Promise<string> {
  try {
    const res = await chrome.storage.session.get(SESSION_SECRET_KEY);
    const val = res?.[SESSION_SECRET_KEY];
    return typeof val === 'string' ? val : '';
  } catch {
    return '';
  }
}

export async function saveSessionSecret(secret: string): Promise<void> {
  const trimmed = secret.trim();
  if (!trimmed) {
    await chrome.storage.session.remove(SESSION_SECRET_KEY);
    return;
  }
  await chrome.storage.session.set({ [SESSION_SECRET_KEY]: trimmed });
}

export async function clearSessionSecret(): Promise<void> {
  await chrome.storage.session.remove(SESSION_SECRET_KEY);
}

/**
 * Persists non-secret settings to chrome.storage.local and enforces credential hygiene:
 * whenever serverUrl's origin changes, any previous session secret is wiped immediately
 * unless a brand-new secret is explicitly provided for the new server.
 */
export async function saveSettingsWithSecretHygiene(
  next: ExtensionSettings,
  opts?: { sessionSecret?: string; clearSecret?: boolean }
): Promise<{ settings: ExtensionSettings; originChanged: boolean }> {
  const prev = await loadSettings();
  const prevParsed = parseAndValidateServerUrl(prev.serverUrl);
  const nextParsed = parseAndValidateServerUrl(next.serverUrl);
  if (!nextParsed.ok) {
    throw new Error(nextParsed.error);
  }

  const sanitized: ExtensionSettings = {
    serverUrl: nextParsed.normalizedUrl,
    autofillMode: sanitizeAutofillMode(next.autofillMode),
    autoSubmit: Boolean(next.autoSubmit),
    triggerPosition: sanitizeTriggerPosition(next.triggerPosition),
    spamAutofillPolicy: sanitizeSpamPolicy(next.spamAutofillPolicy),
    autoCopyNewOtp: Boolean(next.autoCopyNewOtp),
    disabledHosts: dedupeList(next.disabledHosts),
    trustedAnyOtpOrigins: dedupeList(next.trustedAnyOtpOrigins),
  };

  const originChanged = !prevParsed.ok || prevParsed.origin !== nextParsed.origin;

  await chrome.storage.local.set({ [SETTINGS_KEY]: sanitized });

  if (opts?.clearSecret) {
    await clearSessionSecret();
  } else if (typeof opts?.sessionSecret === 'string' && opts.sessionSecret.trim() !== '') {
    await saveSessionSecret(opts.sessionSecret);
  } else if (originChanged) {
    // Security invariant: never carry old server credentials over to a different server origin.
    await clearSessionSecret();
  }

  return { settings: sanitized, originChanged };
}

function dedupeList(list: string[]): string[] {
  const seen = new Set<string>();
  const out: string[] = [];
  for (const raw of list || []) {
    const clean = raw.trim().toLowerCase();
    if (!clean || seen.has(clean)) continue;
    seen.add(clean);
    out.push(clean);
  }
  return out;
}
