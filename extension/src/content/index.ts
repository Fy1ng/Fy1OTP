import type {
  ClaimOTPResponse,
  ConnectionState,
  ContentStateResponse,
  ContentToSWMessage,
  DesensitizedCandidate,
  SWToContentMessage,
} from '../shared/types';
import {
  detectOTPTargetForElement,
  findOTPTargetsInDocument,
  isTargetEmpty,
  isTargetStillValid,
  type OTPTarget,
} from './detector';
import {
  attemptSafeAutoSubmit,
  canTargetFitCodeLength,
  createFormSubmitWatcher,
  fillOTPTarget,
} from './filler';
import { OTPOverlay } from './overlay';

interface LocalContentState {
  connectionState: ConnectionState;
  lastError: string;
  autofillMode: 'dropdown' | 'auto';
  autoSubmit: boolean;
  siteDisabled: boolean;
  canAutoFillFrame: boolean;
  candidates: DesensitizedCandidate[];
  autoFillCandidateId: string | null;
}

let state: LocalContentState = {
  connectionState: 'disconnected',
  lastError: '',
  autofillMode: 'dropdown',
  autoSubmit: false,
  siteDisabled: false,
  canAutoFillFrame: false,
  candidates: [],
  autoFillCandidateId: null,
};

let activeTarget: OTPTarget | null = null;
let claimInFlight = false;
let suppressFocusDropdownUntil = 0;
const attemptedAutoFillIds = new Set<string>();
let scanDebounceTimer: ReturnType<typeof setTimeout> | null = null;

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
  onOpenOptions: () => {
    try {
      chrome.runtime.sendMessage({ type: 'CONTENT_OPEN_OPTIONS' } satisfies ContentToSWMessage);
    } catch {
      // ignore if extension context invalidated
    }
  },
  onDismiss: () => {
    overlay.update({ dropdownOpen: false });
  },
});

function syncOverlay(openDropdown?: boolean): void {
  if (state.siteDisabled || !activeTarget || !isTargetStillValid(activeTarget)) {
    overlay.hideAll();
    return;
  }
  const now = Date.now();
  const liveCandidates = state.candidates.filter((c) => now < Date.parse(c.expiresAt));
  overlay.update({
    connectionState: state.connectionState,
    lastError: state.lastError,
    candidates: liveCandidates,
    target: activeTarget,
    dropdownOpen: openDropdown !== undefined ? openDropdown : overlay.isDropdownOpen,
  });
}

async function requestStateFromSW(hasDetectedField: boolean): Promise<void> {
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
  state = {
    connectionState: next.connectionState,
    lastError: next.lastError,
    autofillMode: next.autofillMode,
    autoSubmit: next.autoSubmit,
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
 * Zero-confirm target uniqueness invariant:
 * Auto-fill requires strictly ONE unique, empty, explicitly OTP-semantic target in the document.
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
  if (!cand) return;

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

async function claimAndFill(
  otpId: string,
  mode: 'manual' | 'auto',
  explicitTarget?: OTPTarget
): Promise<boolean> {
  if (claimInFlight) return false;

  // Pre-flight check BEFORE irreversible server-side /used consumption!
  const target = explicitTarget || getBestActiveTarget();
  if (!target || !isTargetStillValid(target)) {
    if (mode === 'manual') {
      overlay.showToast('当前页面未检测到可用的验证码输入框');
    }
    return false;
  }
  if (mode === 'auto') {
    if (!target.autoFillEligible || !isTargetEmpty(target) || document.visibilityState !== 'visible') {
      return false;
    }
  }

  // Pre-claim capacity check against known desensitized candidate length.
  // If local candidate cache has not synced yet in manual mode, refresh once before consuming `/used`.
  let knownCand = state.candidates.find((c) => c.id === otpId);
  if (!knownCand && mode === 'manual') {
    await requestStateFromSW(true);
    knownCand = state.candidates.find((c) => c.id === otpId);
  }
  if (knownCand && !canTargetFitCodeLength(target, knownCand.compactLength)) {
    if (mode === 'manual') {
      overlay.showToast('当前输入框格数与验证码长度不匹配, 请从扩展弹窗复制');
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
      if (mode === 'manual') {
        const reasonText =
          resp?.reason === 'already_used'
            ? '该验证码已在其他页面使用, 可从扩展弹窗复制'
            : resp?.reason === 'expired' || resp?.reason === 'not_found_or_expired'
              ? '该验证码已过期'
              : '领取验证码失败, 请检查与 Fy1OTP 的连接';
        overlay.showToast(reasonText);
      }
      void requestStateFromSW(Boolean(activeTarget));
      return false;
    }

    const claimedCode = resp.code;
    const issuerLabel = resp.issuer || '验证码';

    // Re-verify ALL post-claim preconditions: policy, visibility, user non-interference,
    // target re-detection semantics, form ownership, exact input node identity, AND
    // in auto mode, re-verify global uniqueness via findUniqueAutoFillTarget() (guards against
    // a second OTP input appearing while `/used` was in flight!).
    const reDetected = isTargetStillValid(target) ? detectOTPTargetForElement(target.primary) : null;
    const targetIdentityIntact =
      reDetected !== null &&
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
          document.visibilityState === 'visible' &&
          Boolean(reDetected?.autoFillEligible) &&
          uniqueAutoTargetStillIntact));

    const inputUntouched = !userTypedDuringClaim && (mode === 'manual' || isTargetEmpty(target));

    // Attach submit watcher BEFORE filling so if the page's own SPA handler auto-submits on the last digit,
    // we detect it immediately and never double-submit!
    const submitWatcher = createFormSubmitWatcher(expectedForm);
    try {
      const canFillNow = targetIdentityIntact && policyStillAllowed && inputUntouched;
      const fillRes = canFillNow ? fillOTPTarget(target, claimedCode) : { ok: false, readback: '' };

      overlay.update({ dropdownOpen: false });
      suppressFocusDropdownUntil = Date.now() + 1000;

      if (!fillRes.ok) {
        overlay.showToast(`已领取 ${issuerLabel} 验证码, 但页面输入状态已变化, 请手动粘贴`, {
          actionLabel: '复制验证码',
          onAction: () => {
            void copyTextFallback(claimedCode);
          },
          persistMs: 12_000,
        });
        return false;
      }

      // Optional guarded POST-only auto-submit (re-verifies live policy, exact node identity, OTP semantics & watcher).
      if (mode === 'auto' && state.autoSubmit) {
        const submitted = await attemptSafeAutoSubmit(
          target,
          claimedCode,
          submitWatcher,
          () => {
            if (
              state.siteDisabled ||
              state.autofillMode !== 'auto' ||
              !state.autoSubmit ||
              !state.canAutoFillFrame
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
            ? `已自动填入并提交 ${issuerLabel} 验证码`
            : `已自动填入 ${issuerLabel} 验证码`,
          { persistMs: 3500 }
        );
      } else if (mode === 'auto') {
        overlay.showToast(`已自动填入 ${issuerLabel} 验证码`, { persistMs: 3500 });
      } else {
        overlay.showToast(`已填入 ${issuerLabel} 验证码`, { persistMs: 2500 });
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
  const el = ev.target;
  if (!(el instanceof HTMLInputElement)) return;
  if (claimInFlight || Date.now() < suppressFocusDropdownUntil) return;
  const detected = detectOTPTargetForElement(el);
  if (!detected) {
    if (overlay.isDropdownOpen) {
      overlay.update({ dropdownOpen: false });
    }
    return;
  }
  activeTarget = detected;
  const shouldAutoOpen = isTargetEmpty(detected);
  void requestStateFromSW(true).then(() => {
    if (claimInFlight || Date.now() < suppressFocusDropdownUntil) return;
    if (!state.siteDisabled && activeTarget && isTargetStillValid(activeTarget)) {
      syncOverlay(shouldAutoOpen ? true : false);
    }
  });
}

function handleKeyDown(ev: KeyboardEvent): void {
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
      if (!activeTarget) {
        activeTarget = targets[0];
      }
      void requestStateFromSW(true);
    } else if (!activeTarget) {
      overlay.hideAll();
    }
  }, 150);
}

// Listen for SW push updates and manual fill commands (strictly frame-targeted).
chrome.runtime.onMessage.addListener((msg: SWToContentMessage, _sender, sendResponse) => {
  if (msg.type === 'SW_STATE_UPDATE') {
    applyStateUpdate(msg);
    sendResponse({ ok: true });
    return;
  }
  if (msg.type === 'SW_TRIGGER_MANUAL_FILL') {
    const target = getBestActiveTarget();
    if (!target) {
      overlay.showToast('当前页面未找到可填入的验证码框');
      sendResponse({ ok: false, error: '当前页面未找到可填入的验证码框' });
      return;
    }
    if (msg.otpId) {
      void claimAndFill(msg.otpId, 'manual', target).then((ok) => {
        sendResponse({ ok, error: ok ? undefined : '填入未完成, 请查看页面提示' });
      });
      return true;
    }
    void requestStateFromSW(true).then(() => {
      syncOverlay(true);
      sendResponse({ ok: true });
    });
    return true;
  }
});

// Event wiring
document.addEventListener('focusin', handleFocusIn, true);
document.addEventListener('keydown', handleKeyDown, true);
document.addEventListener('mousedown', handlePointerDown, true);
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
    void requestStateFromSW(true);
  }
});

const mo = new MutationObserver(() => {
  scheduleDocumentScan();
});
if (document.documentElement) {
  mo.observe(document.documentElement, { childList: true, subtree: true });
}

// Initial scan after document_idle injection.
scheduleDocumentScan();
