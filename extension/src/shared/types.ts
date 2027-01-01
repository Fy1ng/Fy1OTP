import type { ExtensionLanguage } from './i18n';

export type AutofillMode = 'dropdown' | 'auto';

export type TriggerPosition = 'auto' | 'outside_right' | 'outside_left';

export type MatchLevel = 'exact_domain' | 'root_domain' | 'brand_only' | 'none';

export type ConnectionState =
  | 'connecting'
  | 'connected'
  | 'disconnected'
  | 'auth_required'
  | 'permission_required';

export interface OTPEntry {
  id: string;
  dedupeKey: string;
  code: string;
  channel: 'sms' | 'email' | string;
  sourceLabel: string;
  issuer: string;
  domainHints: string[];
  sender: string;
  snippet: string;
  redacted: boolean;
  simulated: boolean;
  fromSpam?: boolean;
  sourceTimestamp?: string;
  receivedAt: string;
  expiresAt: string;
  usedAt: string | null;
  matchConfidence?: 'high' | 'medium' | 'none';
  matchScore?: number;
}

/**
 * Candidate metadata sent to web page content scripts for inline dropdown display.
 * Carries the plaintext OTP code for direct display inside the closed Shadow DOM dropdown,
 * while omitting raw SMS/email body snippets and raw sender addresses.
 */
export interface DesensitizedCandidate {
  id: string;
  channel: 'sms' | 'email' | string;
  issuer: string;
  sourceLabel: string;
  code: string;
  codeLength: number;
  compactLength: number;
  receivedAt: string;
  expiresAt: string;
  matchLevel: MatchLevel;
  autoFillTrusted: boolean;
  simulated: boolean;
  fromSpam: boolean;
}

/**
 * Persisted non-secret user preferences in chrome.storage.local.
 * Sensitive authSecret is NEVER stored here (kept strictly in chrome.storage.session TRUSTED_CONTEXTS).
 */
export interface ExtensionSettings {
  serverUrl: string;
  language: ExtensionLanguage;
  autofillMode: AutofillMode;
  autoSubmit: boolean;
  triggerPosition: TriggerPosition;
  allowSpamAutofill: boolean;
  autoCopyNewOtp: boolean;
  disabledHosts: string[];
  /**
   * Explicit per-origin allowlist where the user intentionally permits zero-confirm autofill
   * for a single fresh unambiguous OTP even when SMS/email has no domain hint (e.g. campus SSO).
   * Global autofillMode='auto' NEVER weakens the strict domain baseline without explicit per-origin opt-in.
   */
  trustedAnyOtpOrigins: string[];
}

export const DEFAULT_SETTINGS: ExtensionSettings = {
  serverUrl: 'http://127.0.0.1:18492',
  language: 'auto',
  autofillMode: 'dropdown',
  autoSubmit: false,
  triggerPosition: 'auto',
  allowSpamAutofill: false,
  autoCopyNewOtp: false,
  disabledHosts: [],
  trustedAnyOtpOrigins: [],
};

export interface OnboardingState {
  hasEverConnected: boolean;
  welcomeOpened: boolean;
  step2Done: boolean;
}

export const DEFAULT_ONBOARDING_STATE: OnboardingState = {
  hasEverConnected: false,
  welcomeOpened: false,
  step2Done: false,
};

export interface StatusSnapshot {
  connectionState: ConnectionState;
  lastError: string;
  serverUrl: string;
  serverVersion: string;
  authRequired: boolean;
  hasSessionSecret: boolean;
  hasEverConnected: boolean;
  activeCount: number;
  lastSeq: number;
}

// ---------- Runtime Messaging Protocol (Content/Popup/Options <-> Service Worker) ----------

export type ContentToSWMessage =
  | { type: 'CONTENT_GET_STATE'; hasDetectedField: boolean }
  | { type: 'CONTENT_CLAIM_OTP'; otpId: string; mode: 'manual' | 'auto' }
  | { type: 'CONTENT_MARK_READ'; otpId: string }
  | { type: 'CONTENT_MARK_ALL_READ'; otpIds?: string[] }
  | { type: 'CONTENT_OPEN_OPTIONS' }
  | { type: 'CONTENT_OPEN_WELCOME' };

export type SWToContentMessage =
  | {
      type: 'SW_STATE_UPDATE';
      language: ExtensionLanguage;
      connectionState: ConnectionState;
      lastError: string;
      showInstallPrompt: boolean;
      autofillMode: AutofillMode;
      autoSubmit: boolean;
      triggerPosition: TriggerPosition;
      allowSpamAutofill: boolean;
      siteDisabled: boolean;
      canAutoFillFrame: boolean;
      candidates: DesensitizedCandidate[];
      autoFillCandidateId: string | null;
    }
  | {
      type: 'SW_TRIGGER_MANUAL_FILL';
      otpId?: string;
      preferFocused?: boolean;
      directFillLatest?: boolean;
    }
  | {
      type: 'SW_PROBE_OTP_FIELD';
    };

export type TrustedUIToSWMessage =
  | { type: 'UI_GET_STATE'; tabId?: number; tabOrigin?: string }
  | {
      type: 'UI_SAVE_SETTINGS';
      settings: ExtensionSettings;
      sessionSecret?: string;
      clearSecret?: boolean;
      silentDiscoveryGuard?: { expectedServerUrl: string };
    }
  | { type: 'UI_TEST_CONNECTION'; serverUrl: string; sessionSecret?: string }
  | { type: 'UI_MARK_USED'; otpId: string }
  | { type: 'UI_MARK_ALL_USED'; otpIds?: string[] }
  | { type: 'UI_DELETE_OTP'; otpId: string }
  | { type: 'UI_FILL_ACTIVE_TAB'; otpId: string }
  | { type: 'UI_TOGGLE_SITE_DISABLED'; host: string; disabled: boolean }
  | { type: 'UI_RECONNECT' }
  | { type: 'UI_OPEN_WELCOME' }
  | { type: 'UI_SET_ONBOARDING_STEP2_DONE'; done: boolean };

export interface ContentStateResponse {
  ok: boolean;
  language: ExtensionLanguage;
  connectionState: ConnectionState;
  lastError: string;
  showInstallPrompt: boolean;
  autofillMode: AutofillMode;
  autoSubmit: boolean;
  triggerPosition: TriggerPosition;
  allowSpamAutofill: boolean;
  siteDisabled: boolean;
  canAutoFillFrame: boolean;
  candidates: DesensitizedCandidate[];
  autoFillCandidateId: string | null;
}

export interface ClaimOTPResponse {
  ok: boolean;
  changed?: boolean;
  code?: string;
  issuer?: string;
  sourceLabel?: string;
  reason?: string;
}

export interface MarkReadBatchResponse {
  ok: boolean;
  markedCount: number;
  failedCount: number;
  reason?: string;
}

export interface PopupStateResponse {
  status: StatusSnapshot;
  settings: ExtensionSettings;
  onboarding: OnboardingState;
  otps: Array<OTPEntry & { matchLevel: MatchLevel; autoFillTrusted: boolean }>;
  activeTabHost: string;
  activeTabOrigin: string;
  activeTabDisabled: boolean;
}

export interface TestConnectionResponse {
  ok: boolean;
  message: string;
  authRequired?: boolean;
  wsVerified?: boolean;
  version?: string;
}
