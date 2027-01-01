import { setActiveLanguage, t } from '../shared/i18n';
import type {
  AutofillMode,
  ClaimOTPResponse,
  ConnectionState,
  ContentStateResponse,
  ContentToSWMessage,
  DesensitizedCandidate,
  MarkReadBatchResponse,
  SWToContentMessage,
  TriggerPosition,
} from '../shared/types';
import {
  detectOTPTargetForElement,
  findDeepActiveEditable,
  findOTPTargetsInDocument,
  isTargetEmpty,
  isTargetStillValid,
  type OTPTarget,
} from './detector';
import {
  attemptSafeAutoSubmit,
  canTargetFitCodeLength,
  createFormSubmitWatcher,
  fillActiveEditableFallbackAsync,
  fillOTPTargetAsync,
} from './filler';
import { OTPOverlay } from './overlay';

interface LocalContentState {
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

let state: LocalContentState = {
  connectionState: 'disconnected',
  lastError: '',
  showInstallPrompt: false,
  autofillMode: 'dropdown',
  autoSubmit: false,
  triggerPosition: 'auto',
  allowSpamAutofill: false,
  siteDisabled: false,
  canAutoFillFrame: false,
  candidates: [],
  autoFillCandidateId: null,
};

let activeTarget: OTPTarget | null = null;
let claimInFlight = false;
let markReadInFlight = false;
let suppressFocusDropdownUntil = 0;
let lastReportedOtpPresence = false;
const attemptedAutoFillIds = new Set<string>();
let scanDebounceTimer: ReturnType<typeof setTimeout> | null = null;
let interactionRecheckTimerFast: ReturnType<typeof setTimeout> | null = null;
let interactionRecheckTimerSlow: ReturnType<typeof setTimeout> | null = null;

async function copyTextFallback(text: string): Promise<boolean> {
  try {
    await navigator.clipboard.writeText(text);
    return true;
  } catch {
    try {
      const ta = document.createElement('textarea');
      ta.value = text;
      ta.setAttribute('readonly', 'true');
      ta.style.position = 'fixed';
      ta.style.opacity = '0';
      document.body.appendChild(ta);
      ta.select();
      const ok = document.execCommand('copy');
      ta.remove();
      return ok;
    } catch {
      return false;
    }
  }
}

const overlay = new OTPOverlay({
  onSelectCandidate: (otpId) => {
    void claimAndFill(otpId, 'manual');
  },
  onMarkCandidateRead: (otpId) => {
    void markCandidateRead(otpId);
  },
  onMarkAllRead: (otpIds) => {
    void markAllCandidatesRead(otpIds);
  },
  onOpenOptions: () => {
    try {
      chrome.runtime.sendMessage({ type: 'CONTENT_OPEN_OPTIONS' } satisfies ContentToSWMessage);
    } catch {
      // ignore if extension context invalidated
    }
  },
  onOpenWelcome: () => {
    try {
      chrome.runtime.sendMessage({ type: 'CONTENT_OPEN_WELCOME' } satisfies ContentToSWMessage);
    } catch {
      // ignore if extension context invalidated
    }
  },
  onDismiss: () => {
    overlay.update({ dropdownOpen: false });
  },
});

function hasGenuineOtpTarget(): boolean {
  return findOTPTargetsInDocument(document).length > 0;
}

async function markCandidateRead(otpId: string): Promise<void> {
  if (!otpId || claimInFlight || markReadInFlight) return;
  markReadInFlight = true;
  overlay.update({ markingRead: true });
  try {
    const resp = (await chrome.runtime.sendMessage({
      type: 'CONTENT_MARK_READ',
      otpId,
    } satisfies ContentToSWMessage)) as MarkReadBatchResponse | undefined;
    await requestStateFromSW(hasGenuineOtpTarget());
    if (!resp?.ok) {
      overlay.showToast(
        resp?.reason === 'auth_required'
          ? t('contentNeedSecretToast')
          : t('contentMarkReadFailToast')
      );
    }
  } catch {
    overlay.showToast(t('contentMarkReadFailToast'));
  } finally {
    markReadInFlight = false;
    overlay.update({ markingRead: false });
  }
}

async function markAllCandidatesRead(otpIds: string[]): Promise<void> {
  if (otpIds.length === 0 || claimInFlight || markReadInFlight) return;
  markReadInFlight = true;
  overlay.update({ markingRead: true });
  try {
    const resp = (await chrome.runtime.sendMessage({
      type: 'CONTENT_MARK_ALL_READ',
      otpIds,
    } satisfies ContentToSWMessage)) as MarkReadBatchResponse | undefined;
    await requestStateFromSW(hasGenuineOtpTarget());
    if (resp?.ok) {
      if (resp.markedCount > 0) {
        overlay.showToast(t('popupMarkAllDoneToast', [resp.markedCount]), { persistMs: 2200 });
      }
    } else if (resp?.reason === 'auth_required') {
      overlay.showToast(t('contentNeedSecretToast'));
    } else if (resp && resp.markedCount > 0) {
      overlay.showToast(t('popupMarkAllPartialToast', [resp.markedCount, resp.failedCount]));
    } else {
      overlay.showToast(t('contentMarkAllFailToast'));
    }
  } catch {
    overlay.showToast(t('contentMarkAllFailToast'));
  } finally {
    markReadInFlight = false;
    overlay.update({ markingRead: false });
  }
}

function clearInteractionGeometryTimers(): void {
  if (interactionRecheckTimerFast !== null) {
    clearTimeout(interactionRecheckTimerFast);
    interactionRecheckTimerFast = null;
  }
  if (interactionRecheckTimerSlow !== null) {
    clearTimeout(interactionRecheckTimerSlow);
    interactionRecheckTimerSlow = null;
  }
}

/**
 * Coalesced geometry & hit-test occlusion recheck for cross-input interactions
 * (1Password / Bitwarden closed Shadow DOM dropdowns & site autocomplete menus
 * often open or close 0–200ms after focus/mouse/keyboard events without mutating light-DOM childList).
 */
function scheduleInteractionGeometryCheck(): void {
  if (state.siteDisabled || !activeTarget) {
    clearInteractionGeometryTimers();
    return;
  }
  overlay.scheduleReposition();
  clearInteractionGeometryTimers();
  interactionRecheckTimerFast = setTimeout(() => {
    interactionRecheckTimerFast = null;
    if (!state.siteDisabled && activeTarget) {
      overlay.scheduleReposition();
    }
  }, 60);
  interactionRecheckTimerSlow = setTimeout(() => {
    interactionRecheckTimerSlow = null;
    if (!state.siteDisabled && activeTarget) {
      overlay.scheduleReposition();
    }
  }, 200);
}

function syncOverlay(openDropdown?: boolean): void {
  if (state.siteDisabled || !activeTarget || !isTargetStillValid(activeTarget)) {
    clearInteractionGeometryTimers();
    overlay.hideAll();
    return;
  }
  const now = Date.now();
  const liveCandidates = state.candidates.filter((c) => now < Date.parse(c.expiresAt));

  overlay.update({
    connectionState: state.connectionState,
    lastError: state.lastError,
    showInstallPrompt: state.showInstallPrompt,
    candidates: liveCandidates,
    target: activeTarget,
    triggerPosition: state.triggerPosition,
    dropdownOpen: openDropdown !== undefined ? openDropdown : overlay.isDropdownOpen,
  });
}

async function requestStateFromSW(hasDetectedField: boolean): Promise<void> {
  lastReportedOtpPresence = hasDetectedField;
  try {
    const resp = (await chrome.runtime.sendMessage({
      type: 'CONTENT_GET_STATE',
      hasDetectedField,
    } satisfies ContentToSWMessage)) as ContentStateResponse | undefined;
    if (!resp || !resp.ok) return;
    applyStateUpdate(resp);
  } catch {
    // SW may be reloading; fail silently without polluting page console.
  }
}

function applyStateUpdate(next: Omit<ContentStateResponse, 'ok'>): void {
  if (next.language) {
    setActiveLanguage(next.language);
  }
  state = {
    connectionState: next.connectionState,
    lastError: next.lastError,
    showInstallPrompt: Boolean(next.showInstallPrompt),
    autofillMode: next.autofillMode,
    autoSubmit: next.autoSubmit,
    triggerPosition: next.triggerPosition || 'auto',
    allowSpamAutofill: Boolean(next.allowSpamAutofill),
    siteDisabled: next.siteDisabled,
    canAutoFillFrame: next.canAutoFillFrame,
    candidates: next.candidates || [],
    autoFillCandidateId: next.autoFillCandidateId || null,
  };

  if (state.siteDisabled) {
    overlay.hideAll();
    return;
  }

  syncOverlay();
  void maybeTriggerZeroConfirmAutoFill();
}

function getBestActiveTarget(): OTPTarget | null {
  if (activeTarget && isTargetStillValid(activeTarget)) {
    return activeTarget;
  }
  const detected = findOTPTargetsInDocument(document);
  if (detected.length > 0) {
    activeTarget = detected[0];
    return activeTarget;
  }
  activeTarget = null;
  return null;
}

function sameInputs(a: HTMLInputElement[], b: HTMLInputElement[]): boolean {
  if (a.length !== b.length) return false;
  for (let i = 0; i < a.length; i++) {
    if (a[i] !== b[i]) return false;
  }
  return true;
}

/**
 * Zero-confirm autofill target uniqueness invariant:
 * Requires strictly ONE unique, empty, explicitly OTP-semantic target in the document.
 * Multiple OTP targets or ambiguous numeric inputs always downgrade cleanly to manual selection.
 */
function findUniqueAutoFillTarget(): OTPTarget | null {
  const all = findOTPTargetsInDocument(document);
  const eligible = all.filter((t) => t.autoFillEligible && isTargetStillValid(t) && isTargetEmpty(t));
  if (eligible.length !== 1) return null;
  return eligible[0];
}

async function maybeTriggerZeroConfirmAutoFill(): Promise<void> {
  if (claimInFlight) return;
  if (state.siteDisabled || !state.canAutoFillFrame || state.autofillMode !== 'auto') return;
  if (document.visibilityState !== 'visible') return;

  const candId = state.autoFillCandidateId;
  if (!candId || attemptedAutoFillIds.has(candId)) return;

  const cand = state.candidates.find((c) => c.id === candId);
  if (!cand || (cand.fromSpam && !state.allowSpamAutofill)) return;

  const target = findUniqueAutoFillTarget();
  if (!target) return;

  // Pre-claim capacity check: never consume a 6-digit OTP for a 4-box input!
  if (!canTargetFitCodeLength(target, cand.compactLength)) {
    return;
  }

  activeTarget = target;
  attemptedAutoFillIds.add(candId);
  await claimAndFill(candId, 'auto', target);
}

async function claimAndFillFocusedFallback(otpId: string, focusedEl: HTMLElement): Promise<boolean> {
  if (claimInFlight) return false;
  claimInFlight = true;
  suppressFocusDropdownUntil = Date.now() + 1000;
  try {
    const resp = (await chrome.runtime.sendMessage({
      type: 'CONTENT_CLAIM_OTP',
      otpId,
      mode: 'manual',
    } satisfies ContentToSWMessage)) as ClaimOTPResponse | undefined;

    if (!resp || !resp.ok || !resp.code) {
      const reasonText =
        resp?.reason === 'already_used'
          ? t('contentAlreadyUsedToast')
          : resp?.reason === 'expired' || resp?.reason === 'not_found_or_expired'
            ? t('contentExpiredToast')
            : t('contentClaimFailToast');
      overlay.showToast(reasonText);
      void requestStateFromSW(Boolean(activeTarget));
      return false;
    }

    const issuerLabel = resp.issuer || t('defaultIssuerGeneric');
    const focusedForm =
      focusedEl instanceof HTMLInputElement || focusedEl instanceof HTMLTextAreaElement
        ? focusedEl.form
        : focusedEl.closest('form');
    const submitWatcher = createFormSubmitWatcher(focusedForm);
    try {
      const fillRes = await fillActiveEditableFallbackAsync(focusedEl, resp.code, submitWatcher);
      overlay.update({ dropdownOpen: false });
      if (!fillRes.ok) {
        overlay.showToast(t('contentWriteRejectedToast', [issuerLabel]), {
          actionLabel: t('contentCopyCodeAction'),
          onAction: () => {
            void copyTextFallback(resp.code!);
          },
          persistMs: 12_000,
        });
        return false;
      }
      overlay.showToast(t('contentFilledToast', [issuerLabel]), { persistMs: 2500 });
      return true;
    } finally {
      submitWatcher.dispose();
    }
  } finally {
    claimInFlight = false;
  }
}

async function claimAndFill(
  otpId: string,
  mode: 'manual' | 'auto',
  explicitTarget?: OTPTarget
): Promise<boolean> {
  if (claimInFlight) return false;

  // Pre-flight check BEFORE irreversible server-side /used consumption!
  const target = explicitTarget || getBestActiveTarget();
  if (!target || !isTargetStillValid(target)) {
    if (mode !== 'auto') {
      overlay.showToast(t('contentNoTargetToast'));
    }
    return false;
  }
  if (mode === 'auto') {
    if (!target.autoFillEligible || !isTargetEmpty(target) || document.visibilityState !== 'visible') {
      return false;
    }
  }

  // Pre-claim capacity check against known desensitized candidate length.
  let knownCand = state.candidates.find((c) => c.id === otpId);
  if (!knownCand && mode !== 'auto') {
    await requestStateFromSW(true);
    knownCand = state.candidates.find((c) => c.id === otpId);
  }
  if (knownCand && !canTargetFitCodeLength(target, knownCand.compactLength)) {
    if (mode !== 'auto') {
      overlay.showToast(t('contentLengthMismatchToast'));
    }
    return false;
  }

  // Track user typing during async /used HTTP round-trip so we never clobber user input!
  let userTypedDuringClaim = false;
  const onUserInput = () => {
    userTypedDuringClaim = true;
  };
  for (const inp of target.inputs) {
    inp.addEventListener('input', onUserInput, true);
  }
  const expectedKind = target.kind;
  const expectedForm = target.form;
  const expectedInputs = [...target.inputs];

  claimInFlight = true;
  suppressFocusDropdownUntil = Date.now() + 1000;
  try {
    const resp = (await chrome.runtime.sendMessage({
      type: 'CONTENT_CLAIM_OTP',
      otpId,
      mode,
    } satisfies ContentToSWMessage)) as ClaimOTPResponse | undefined;

    for (const inp of expectedInputs) {
      inp.removeEventListener('input', onUserInput, true);
    }

    if (!resp || !resp.ok || !resp.code) {
      if (mode !== 'auto') {
        const reasonText =
          resp?.reason === 'already_used'
            ? t('contentAlreadyUsedToast')
            : resp?.reason === 'expired' || resp?.reason === 'not_found_or_expired'
              ? t('contentExpiredToast')
              : t('contentClaimFailToast');
        overlay.showToast(reasonText);
      }
      void requestStateFromSW(Boolean(activeTarget));
      return false;
    }

    const claimedCode = resp.code;
    const issuerLabel = resp.issuer || t('defaultIssuerGeneric');

    const reDetected =
      target.isManualFallback && mode === 'manual'
        ? null
        : isTargetStillValid(target)
          ? detectOTPTargetForElement(target.primary)
          : null;
    const targetIdentityIntact =
      target.isManualFallback && mode === 'manual'
        ? isTargetStillValid(target) && target.primary === expectedInputs[0]
        : reDetected !== null &&
          reDetected.kind === expectedKind &&
          reDetected.form === expectedForm &&
          sameInputs(reDetected.inputs, expectedInputs);

    let uniqueAutoTargetStillIntact = true;
    if (mode === 'auto') {
      const uniqueNow = findUniqueAutoFillTarget();
      uniqueAutoTargetStillIntact =
        uniqueNow !== null &&
        uniqueNow.kind === expectedKind &&
        uniqueNow.form === expectedForm &&
        sameInputs(uniqueNow.inputs, expectedInputs);
    }

    const policyStillAllowed =
      !state.siteDisabled &&
      (mode === 'manual' ||
        (state.autofillMode === 'auto' &&
          state.canAutoFillFrame &&
          (!knownCand?.fromSpam || state.allowSpamAutofill) &&
          document.visibilityState === 'visible' &&
          Boolean(reDetected?.autoFillEligible) &&
          uniqueAutoTargetStillIntact));

    const inputUntouched = !userTypedDuringClaim && (mode !== 'auto' || isTargetEmpty(target));

    const submitWatcher = createFormSubmitWatcher(expectedForm);
    try {
      const canFillNow = targetIdentityIntact && policyStillAllowed && inputUntouched;
      const fillRes = canFillNow
        ? target.isManualFallback
          ? await fillActiveEditableFallbackAsync(target.primary, claimedCode, submitWatcher)
          : await fillOTPTargetAsync(target, claimedCode, submitWatcher)
        : { ok: false, readback: '' };

      overlay.update({ dropdownOpen: false });
      suppressFocusDropdownUntil = Date.now() + 1000;

      if (!fillRes.ok) {
        overlay.showToast(t('contentInputChangedToast', [issuerLabel]), {
          actionLabel: t('contentCopyCodeAction'),
          onAction: () => {
            void copyTextFallback(claimedCode);
          },
          persistMs: 12_000,
        });
        return false;
      }

      // Optional guarded POST-only auto-submit: ONLY in `auto` mode.
      if (mode === 'auto' && state.autoSubmit && (!knownCand?.fromSpam || state.allowSpamAutofill)) {
        const submitted = await attemptSafeAutoSubmit(
          target,
          claimedCode,
          submitWatcher,
          () => {
            if (
              state.siteDisabled ||
              state.autofillMode !== 'auto' ||
              !state.autoSubmit ||
              !state.canAutoFillFrame ||
              (knownCand?.fromSpam && !state.allowSpamAutofill)
            ) {
              return false;
            }
            const cur = detectOTPTargetForElement(target.primary);
            return (
              cur !== null &&
              cur.autoFillEligible &&
              cur.kind === expectedKind &&
              cur.form === expectedForm &&
              sameInputs(cur.inputs, expectedInputs)
            );
          },
          250
        );
        overlay.showToast(
          submitted
            ? t('contentAutoFilledSubmittedToast', [issuerLabel])
            : t('contentAutoFilledToast', [issuerLabel]),
          { persistMs: 3500 }
        );
      } else if (mode === 'auto') {
        overlay.showToast(t('contentAutoFilledToast', [issuerLabel]), { persistMs: 3500 });
      } else {
        overlay.showToast(t('contentFilledToast', [issuerLabel]), { persistMs: 2500 });
      }
      return true;
    } finally {
      submitWatcher.dispose();
    }
  } finally {
    for (const inp of expectedInputs) {
      inp.removeEventListener('input', onUserInput, true);
    }
    claimInFlight = false;
  }
}

function handleFocusIn(ev: FocusEvent): void {
  const path = typeof ev.composedPath === 'function' ? ev.composedPath() : [];
  const el = path[0] instanceof HTMLInputElement ? path[0] : ev.target;
  if (!(el instanceof HTMLInputElement)) {
    scheduleInteractionGeometryCheck();
    return;
  }
  if (claimInFlight || Date.now() < suppressFocusDropdownUntil) {
    scheduleInteractionGeometryCheck();
    return;
  }
  const detected = detectOTPTargetForElement(el);
  if (!detected) {
    if (overlay.isDropdownOpen) {
      overlay.update({ dropdownOpen: false });
    }
    scheduleInteractionGeometryCheck();
    return;
  }
  activeTarget = detected;
  scheduleInteractionGeometryCheck();
  const shouldAutoOpen = isTargetEmpty(detected);
  void requestStateFromSW(true).then(() => {
    if (claimInFlight || Date.now() < suppressFocusDropdownUntil) return;
    if (!state.siteDisabled && activeTarget && isTargetStillValid(activeTarget)) {
      syncOverlay(shouldAutoOpen ? true : false);
    }
  });
}

function handleKeyDown(ev: KeyboardEvent): void {
  scheduleInteractionGeometryCheck();
  if (!overlay.isDropdownOpen) return;
  if (ev.key === 'ArrowDown') {
    ev.preventDefault();
    overlay.moveSelection(1);
  } else if (ev.key === 'ArrowUp') {
    ev.preventDefault();
    overlay.moveSelection(-1);
  } else if (ev.key === 'Enter') {
    if (overlay.confirmSelection()) {
      ev.preventDefault();
      ev.stopPropagation();
    }
  } else if (ev.key === 'Escape') {
    ev.preventDefault();
    ev.stopPropagation();
    overlay.update({ dropdownOpen: false });
    activeTarget?.primary.focus();
  }
}

function handlePointerDown(ev: MouseEvent): void {
  scheduleInteractionGeometryCheck();
  if (!overlay.isDropdownOpen) return;
  if (overlay.isEventInsideOverlay(ev)) return;
  if (activeTarget && ev.target instanceof Node && activeTarget.inputs.some((i) => i === ev.target)) {
    return;
  }
  overlay.update({ dropdownOpen: false });
}

function scheduleDocumentScan(): void {
  if (scanDebounceTimer !== null) return;
  scanDebounceTimer = setTimeout(() => {
    scanDebounceTimer = null;
    if (activeTarget && !isTargetStillValid(activeTarget)) {
      activeTarget = null;
      overlay.hideAll();
    }
    const targets = findOTPTargetsInDocument(document);
    if (targets.length > 0) {
      if (!activeTarget || (activeTarget.isManualFallback && !overlay.isDropdownOpen)) {
        activeTarget = targets[0];
      }
      void requestStateFromSW(true);
    } else {
      // Preserve an active manual fallback target (Alt+Shift+O / context menu on a regular input),
      // while ALWAYS clearing true OTP presence so desktop notifications are never falsely suppressed.
      const keepManualFallback = Boolean(
        activeTarget && activeTarget.isManualFallback && isTargetStillValid(activeTarget)
      );
      if (!keepManualFallback) {
        activeTarget = null;
        overlay.hideAll();
      }
      if (lastReportedOtpPresence) {
        void requestStateFromSW(false);
      }
    }
  }, 150);
}

async function handleManualTrigger(
  msg: Extract<SWToContentMessage, { type: 'SW_TRIGGER_MANUAL_FILL' }>
): Promise<{ ok: boolean; error?: string }> {
  const realOtpTargets = findOTPTargetsInDocument(document);
  const heuristicTarget =
    activeTarget && !activeTarget.isManualFallback && isTargetStillValid(activeTarget)
      ? activeTarget
      : realOtpTargets[0] ?? null;
  const deepFocused = msg.preferFocused ? findDeepActiveEditable(document) : null;

  // Report ONLY genuine OTP field detection to presence tracking (never inflate generic or manual-fallback inputs).
  await requestStateFromSW(realOtpTargets.length > 0);

  const liveCandidates = state.candidates.filter((c) => Date.now() < Date.parse(c.expiresAt));
  const chosenOtpId = msg.otpId || (msg.directFillLatest ? liveCandidates[0]?.id : undefined);

  if (heuristicTarget) {
    activeTarget = heuristicTarget;
    if (chosenOtpId) {
      const ok = await claimAndFill(chosenOtpId, 'manual', heuristicTarget);
      return { ok, error: ok ? undefined : t('contentFillIncompleteErr') };
    }
    if (msg.directFillLatest) {
      const noCodeMsg = t('contentNoActiveCodeToast');
      overlay.showToast(noCodeMsg);
      return { ok: false, error: noCodeMsg };
    }
    syncOverlay(true);
    return { ok: true };
  }

  // Universal Active-Focus Fallback: works even on unrecognized custom DOM!
  if (deepFocused) {
    if (chosenOtpId) {
      const ok = await claimAndFillFocusedFallback(chosenOtpId, deepFocused);
      return { ok, error: ok ? undefined : t('contentFillIncompleteErr') };
    }
    if (msg.directFillLatest) {
      const noCodeMsg = t('contentNoActiveCodeToast');
      overlay.showToast(noCodeMsg);
      return { ok: false, error: noCodeMsg };
    }
    // Alt+Shift+O on an unrecognized focused input: wrap it temporarily as an ad-hoc manual target so dropdown opens!
    if (deepFocused instanceof HTMLInputElement) {
      const anchor = deepFocused.getBoundingClientRect().width >= 12 ? deepFocused : deepFocused.parentElement || deepFocused;
      activeTarget = {
        kind: 'single',
        primary: deepFocused,
        inputs: [deepFocused],
        anchorElement: anchor,
        isOverlayInput: anchor !== deepFocused,
        isManualFallback: true,
        form: deepFocused.form || null,
        score: 50,
        autoFillEligible: false,
      };
      syncOverlay(true);
      return { ok: true };
    }
    if (liveCandidates[0]) {
      const ok = await claimAndFillFocusedFallback(liveCandidates[0].id, deepFocused);
      return { ok, error: ok ? undefined : t('contentFillIncompleteErr') };
    }
    const noCodeMsg = t('contentNoActiveCodeToast');
    overlay.showToast(noCodeMsg);
    return { ok: false, error: noCodeMsg };
  }

  const clickFirstMsg = t('contentClickInputFirstToast');
  overlay.showToast(clickFirstMsg);
  return { ok: false, error: clickFirstMsg };
}

// Listen for SW push updates and manual fill commands (strictly frame-targeted).
chrome.runtime.onMessage.addListener((msg: SWToContentMessage, _sender, sendResponse) => {
  if (msg.type === 'SW_STATE_UPDATE') {
    applyStateUpdate(msg);
    sendResponse({ ok: true });
    return;
  }
  if (msg.type === 'SW_TRIGGER_MANUAL_FILL') {
    void handleManualTrigger(msg).then((res) => sendResponse(res));
    return true;
  }
  if (msg.type === 'SW_PROBE_OTP_FIELD') {
    const targets = findOTPTargetsInDocument(document);
    const hasOtpField = targets.length > 0;
    lastReportedOtpPresence = hasOtpField;
    sendResponse({ ok: true, hasOtpField });
    return;
  }
});

// Event wiring
document.addEventListener('focusin', handleFocusIn, true);
document.addEventListener(
  'focusout',
  () => {
    scheduleInteractionGeometryCheck();
  },
  true
);
document.addEventListener('keydown', handleKeyDown, true);
document.addEventListener('mousedown', handlePointerDown, true);
document.addEventListener(
  'click',
  () => {
    scheduleInteractionGeometryCheck();
  },
  true
);
window.addEventListener('pagehide', () => {
  clearInteractionGeometryTimers();
  if (lastReportedOtpPresence) {
    lastReportedOtpPresence = false;
    try {
      void chrome.runtime.sendMessage({
        type: 'CONTENT_GET_STATE',
        hasDetectedField: false,
      } satisfies ContentToSWMessage);
    } catch {
      // ignore unload race
    }
  }
});
window.addEventListener(
  'scroll',
  () => {
    if (activeTarget) overlay.scheduleReposition();
  },
  true
);
window.addEventListener('resize', () => {
  if (activeTarget) overlay.scheduleReposition();
});
document.addEventListener('visibilitychange', () => {
  if (document.visibilityState === 'visible' && activeTarget) {
    void requestStateFromSW(hasGenuineOtpTarget());
  }
});

const mo = new MutationObserver(() => {
  if (activeTarget) {
    overlay.scheduleReposition();
  }
  scheduleDocumentScan();
});
if (document.documentElement) {
  mo.observe(document.documentElement, {
    childList: true,
    subtree: true,
    attributes: true,
    attributeFilter: [
      'style',
      'class',
      'hidden',
      'type',
      'disabled',
      'readonly',
      'autocomplete',
      'inputmode',
      'maxlength',
      'pattern',
      'name',
      'id',
      'placeholder',
      'aria-label',
      'aria-labelledby',
      'aria-hidden',
      'data-testid',
      'max',
      'step',
      'for',
    ],
  });
}

// Initial scan after document_idle injection.
scheduleDocumentScan();
