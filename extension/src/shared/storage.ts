import { parseAndValidateServerUrl } from './domain';
import { normalizeLanguagePref } from './i18n';
import { inferLegacyAlreadyConnected } from './onboarding';
import {
  DEFAULT_ONBOARDING_STATE,
  DEFAULT_SETTINGS,
  type AutofillMode,
  type ExtensionSettings,
  type OnboardingState,
  type TriggerPosition,
} from './types';

const SETTINGS_KEY = 'fy1otp_settings_v1';
const ONBOARDING_KEY = 'fy1otp_onboarding_v1';
const SESSION_SECRET_KEY = 'fy1otp_session_secret_v1';

interface OriginBoundSecret {
  origin: string;
  secret: string;
}

function sanitizeAutofillMode(raw: unknown): AutofillMode {
  if (raw === 'auto' || raw === 'dropdown') return raw;
  return DEFAULT_SETTINGS.autofillMode;
}

function sanitizeTriggerPosition(raw: unknown): TriggerPosition {
  if (raw === 'outside_right' || raw === 'outside_left' || raw === 'auto') return raw;
  return DEFAULT_SETTINGS.triggerPosition;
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
    language: normalizeLanguagePref(raw.language),
    autofillMode: sanitizeAutofillMode(raw.autofillMode),
    autoSubmit: Boolean(raw.autoSubmit),
    triggerPosition: sanitizeTriggerPosition(raw.triggerPosition),
    allowSpamAutofill: raw.allowSpamAutofill === true,
    autoCopyNewOtp: Boolean(raw.autoCopyNewOtp),
    disabledHosts: Array.isArray(raw.disabledHosts)
      ? raw.disabledHosts.filter((x): x is string => typeof x === 'string' && x.trim().length > 0)
      : [],
    trustedAnyOtpOrigins: Array.isArray(raw.trustedAnyOtpOrigins)
      ? raw.trustedAnyOtpOrigins.filter((x): x is string => typeof x === 'string' && x.trim().length > 0)
      : [],
  };
}

/**
 * Loads the session access secret bound strictly to `expectedOrigin`.
 * If the stored secret belongs to a different origin, returns '' so credentials
 * can NEVER leak across servers even under storage races.
 */
export async function loadSessionSecret(expectedOrigin?: string): Promise<string> {
  try {
    const res = await chrome.storage.session.get(SESSION_SECRET_KEY);
    const val = res?.[SESSION_SECRET_KEY];
    if (typeof val === 'string') {
      // Legacy plain-string fallback (upgraded on next save)
      return val;
    }
    if (val && typeof val === 'object') {
      const bound = val as Partial<OriginBoundSecret>;
      if (typeof bound.secret !== 'string' || !bound.secret) return '';
      if (expectedOrigin && bound.origin && bound.origin.toLowerCase() !== expectedOrigin.toLowerCase()) {
        return '';
      }
      return bound.secret;
    }
    return '';
  } catch {
    return '';
  }
}

export async function saveSessionSecret(secret: string, origin: string): Promise<void> {
  const trimmed = secret.trim();
  const cleanOrigin = origin.trim().toLowerCase();
  if (!trimmed || !cleanOrigin) {
    await chrome.storage.session.remove(SESSION_SECRET_KEY);
    return;
  }
  const bound: OriginBoundSecret = { origin: cleanOrigin, secret: trimmed };
  await chrome.storage.session.set({ [SESSION_SECRET_KEY]: bound });
}

export async function clearSessionSecret(): Promise<void> {
  await chrome.storage.session.remove(SESSION_SECRET_KEY);
}

/**
 * Persists non-secret settings to chrome.storage.local and enforces strict origin-bound credential hygiene:
 * - Clears or rebinds the session secret BEFORE updating serverUrl whenever the target origin changes,
 *   eliminating any race window where a new server could inherit an old server's credential.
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
    language: normalizeLanguagePref(next.language),
    autofillMode: sanitizeAutofillMode(next.autofillMode),
    autoSubmit: Boolean(next.autoSubmit),
    triggerPosition: sanitizeTriggerPosition(next.triggerPosition),
    allowSpamAutofill: next.allowSpamAutofill === true,
    autoCopyNewOtp: Boolean(next.autoCopyNewOtp),
    disabledHosts: dedupeList(next.disabledHosts),
    trustedAnyOtpOrigins: dedupeList(next.trustedAnyOtpOrigins),
  };

  const originChanged = !prevParsed.ok || prevParsed.origin !== nextParsed.origin;

  // Enforce credential isolation BEFORE writing new serverUrl so concurrent readers never see cross-origin secrets.
  if (opts?.clearSecret) {
    await clearSessionSecret();
  } else if (typeof opts?.sessionSecret === 'string' && opts.sessionSecret.trim() !== '') {
    await saveSessionSecret(opts.sessionSecret, nextParsed.origin);
  } else if (originChanged) {
    await clearSessionSecret();
  }

  await chrome.storage.local.set({ [SETTINGS_KEY]: sanitized });

  return { settings: sanitized, originChanged };
}

export async function loadOnboardingState(): Promise<OnboardingState> {
  const res = await chrome.storage.local.get([ONBOARDING_KEY, SETTINGS_KEY]);
  const raw = res?.[ONBOARDING_KEY] as Partial<OnboardingState> | undefined;
  if (raw && typeof raw === 'object') {
    return {
      hasEverConnected: raw.hasEverConnected === true,
      welcomeOpened: raw.welcomeOpened === true,
      step2Done: raw.step2Done === true,
    };
  }

  const rawSettings = res?.[SETTINGS_KEY] as Partial<ExtensionSettings> | undefined;
  if (inferLegacyAlreadyConnected(rawSettings)) {
    const migrated: OnboardingState = {
      hasEverConnected: true,
      welcomeOpened: true,
      step2Done: false,
    };
    await chrome.storage.local.set({ [ONBOARDING_KEY]: migrated });
    return migrated;
  }

  return { ...DEFAULT_ONBOARDING_STATE };
}

export async function updateOnboardingState(
  patch: Partial<OnboardingState>
): Promise<OnboardingState> {
  const cur = await loadOnboardingState();
  const next: OnboardingState = {
    hasEverConnected:
      patch.hasEverConnected !== undefined ? Boolean(patch.hasEverConnected) : cur.hasEverConnected,
    welcomeOpened:
      patch.welcomeOpened !== undefined ? Boolean(patch.welcomeOpened) : cur.welcomeOpened,
    step2Done: patch.step2Done !== undefined ? Boolean(patch.step2Done) : cur.step2Done,
  };
  if (
    next.hasEverConnected === cur.hasEverConnected &&
    next.welcomeOpened === cur.welcomeOpened &&
    next.step2Done === cur.step2Done
  ) {
    return cur;
  }
  await chrome.storage.local.set({ [ONBOARDING_KEY]: next });
  return next;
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
