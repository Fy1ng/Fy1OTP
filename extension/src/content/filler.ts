import { isInputVisibleAndEditable, isTargetStillValid, type OTPTarget } from './detector';

export interface FillResult {
  ok: boolean;
  readback: string;
  reason?: string;
}

const nativeValueSetter = Object.getOwnPropertyDescriptor(
  window.HTMLInputElement.prototype,
  'value'
)?.set;

const nativeTextAreaSetter = Object.getOwnPropertyDescriptor(
  window.HTMLTextAreaElement.prototype,
  'value'
)?.set;

const BLOCKED_SUBMIT_KEYWORDS = [
  '重新发送',
  '重发',
  '获取验证码',
  '发送验证码',
  'resend',
  'send again',
  'send code',
  'cancel',
  '取消',
  '返回',
  '上一步',
  'back',
  'close',
  '关闭',
  '更换',
  '切换',
];

const POSITIVE_SUBMIT_KEYWORDS = [
  '验证',
  '确认',
  '登录',
  '登入',
  '下一步',
  '继续',
  '提交',
  '完成',
  'verify',
  'confirm',
  'continue',
  'submit',
  'sign in',
  'log in',
  'next',
];

function dispatchSyntheticPaste(el: HTMLElement, text: string): boolean {
  try {
    if (typeof ClipboardEvent === 'undefined') return false;
    let dt: DataTransfer | undefined;
    if (typeof DataTransfer !== 'undefined') {
      dt = new DataTransfer();
      dt.setData('text/plain', text);
    }
    const ev = new ClipboardEvent('paste', {
      bubbles: true,
      cancelable: true,
      composed: true,
      clipboardData: dt,
    });
    if (dt && !ev.clipboardData) {
      try {
        Object.defineProperty(ev, 'clipboardData', { value: dt, configurable: true });
      } catch {
        // ignore readonly clipboardData in strict environments
      }
    }
    el.dispatchEvent(ev);
    return true;
  } catch {
    return false;
  }
}

function setInputValueNative(input: HTMLInputElement, value: string, allowOverlay = false): boolean {
  if (!allowOverlay && !isInputVisibleAndEditable(input)) return false;
  if (allowOverlay && (!input.isConnected || input.disabled || input.readOnly)) return false;

  input.focus();

  // Respect cancelable beforeinput event per DOM/UI Events spec.
  if (typeof InputEvent !== 'undefined') {
    const bi = new InputEvent('beforeinput', {
      bubbles: true,
      cancelable: true,
      composed: true,
      inputType: 'insertText',
      data: value,
    });
    if (!input.dispatchEvent(bi)) {
      return false;
    }
  }

  if (nativeValueSetter) {
    nativeValueSetter.call(input, value);
  } else {
    input.value = value;
  }

  // Notify React 16-19 internal value tracker if present (triggers onChange cleanly).
  const tracker = (input as unknown as { _valueTracker?: { setValue?: (v: string) => void } })._valueTracker;
  if (tracker && typeof tracker.setValue === 'function') {
    tracker.setValue('');
  }

  if (typeof InputEvent !== 'undefined') {
    input.dispatchEvent(
      new InputEvent('input', {
        bubbles: true,
        composed: true,
        inputType: 'insertText',
        data: value,
      })
    );
  } else {
    input.dispatchEvent(new Event('input', { bubbles: true, composed: true }));
  }

  return true;
}

function dispatchKeyChar(input: HTMLInputElement, type: 'keydown' | 'keyup', ch: string): void {
  if (typeof KeyboardEvent === 'undefined') return;
  input.dispatchEvent(
    new KeyboardEvent(type, {
      key: ch,
      bubbles: true,
      cancelable: type === 'keydown',
      composed: true,
    })
  );
}

function normalizeForComparison(s: string): string {
  return s.replace(/[\s-]+/g, '').toLowerCase();
}

function isMaskedCodeMatch(readback: string, expectedCompactLen: number): boolean {
  if (expectedCompactLen <= 0) return false;
  const trimmed = (readback || '').trim();
  if (trimmed.length !== expectedCompactLen) return false;
  return /^[•●*·]+$/.test(trimmed);
}

/**
 * Looks for 4..8 visible sibling inputs sharing the same form around `el`
 * (e.g. when a user focused Box 1 of an unrecognized 6-box OTP widget and triggered fallback fill).
 */
function findSiblingBoxGroup(el: HTMLInputElement): HTMLInputElement[] | null {
  const form = el.form || null;
  let cur: HTMLElement | null = el.parentElement;
  for (let depth = 0; depth < 3 && cur; depth++) {
    if (cur === document.body || cur === document.documentElement) break;
    const boxes = Array.from(cur.querySelectorAll<HTMLInputElement>('input')).filter((inp) => {
      if (!inp.isConnected) return false;
      const type = (inp.getAttribute('type') || 'text').toLowerCase();
      if (type !== 'text' && type !== 'tel' && type !== 'number' && type !== 'password') return false;
      if ((inp.form || null) !== form) return false;
      const st = window.getComputedStyle(inp);
      if (st.display === 'none' || st.visibility === 'hidden') return false;
      return true;
    });
    if (boxes.length >= 4 && boxes.length <= 8 && boxes.includes(el)) {
      return boxes;
    }
    if (boxes.length > 8) return null;
    cur = cur.parentElement;
  }
  return null;
}

function readBoxGroupValue(boxes: HTMLInputElement[]): string {
  return boxes.map((b) => b.value || '').join('');
}

/**
 * Checks BEFORE irreversible server `/used` consumption whether the target input(s)
 * can fit the full normalized OTP without truncation or partial boxes.
 */
export function canTargetFitCodeLength(target: OTPTarget, compactLength: number): boolean {
  if (compactLength <= 0) return false;
  if (target.kind === 'segmented') {
    return target.inputs.length === compactLength;
  }
  const ml = target.primary.maxLength;
  if (ml > 0 && compactLength > ml) {
    return false;
  }
  return true;
}

/**
 * Fills a single-box or segmented multi-box OTP target with framework-compatible events
 * and verifies actual DOM readback against the COMPLETE OTP (never allowing truncation).
 */
export function fillOTPTarget(target: OTPTarget, rawCode: string): FillResult {
  const code = (rawCode || '').trim();
  if (!code) return { ok: false, readback: '', reason: 'empty_code' };
  if (!isTargetStillValid(target)) {
    return { ok: false, readback: '', reason: 'target_invalid' };
  }

  const compact = code.replace(/[\s-]+/g, '');
  if (!canTargetFitCodeLength(target, compact.length)) {
    return { ok: false, readback: '', reason: 'length_mismatch' };
  }

  if (target.kind === 'single') {
    const inp = target.primary;
    let valueToFill = code;
    // If input restricts maxLength (e.g. 6) and code is hyphenated (e.g. "A3B-9K2" -> 7 chars), strip hyphen.
    if (inp.maxLength > 0 && valueToFill.length > inp.maxLength) {
      valueToFill = compact;
    }
    const allowOverlay = Boolean(target.isOverlayInput);
    if (!setInputValueNative(inp, valueToFill, allowOverlay)) {
      return { ok: false, readback: inp.value, reason: 'beforeinput_canceled' };
    }
    inp.dispatchEvent(new Event('change', { bubbles: true }));
    let readback = inp.value;
    if (normalizeForComparison(readback) !== normalizeForComparison(code)) {
      // Fallback for custom single-input OTP components that only react to paste events.
      dispatchSyntheticPaste(inp, valueToFill);
      inp.dispatchEvent(new Event('change', { bubbles: true }));
      readback = inp.value;
    }
    try {
      inp.setSelectionRange(inp.value.length, inp.value.length);
    } catch {
      // type="number" inputs do not support setSelectionRange
    }
    const ok = normalizeForComparison(readback) === normalizeForComparison(code);
    return { ok, readback, reason: ok ? undefined : 'readback_mismatch' };
  }

  // Segmented multi-box OTP filling: exact box-count match enforced above (no truncation!).
  const chars = Array.from(compact);
  if (chars.length !== target.inputs.length) {
    return { ok: false, readback: '', reason: 'length_mismatch' };
  }

  // Paste-first attempt on box 0: many React/Vue/Ant/Gitee 6-box components natively distribute
  // a pasted code across all boxes with full framework state sync.
  target.inputs[0].focus();
  dispatchSyntheticPaste(target.inputs[0], compact);
  if (normalizeForComparison(readSegmented(target)) === normalizeForComparison(code)) {
    const lastBox = target.inputs[chars.length - 1];
    lastBox.dispatchEvent(new Event('change', { bubbles: true }));
    lastBox.focus();
    return { ok: true, readback: readSegmented(target) };
  }

  for (let i = 0; i < chars.length; i++) {
    const box = target.inputs[i];
    if (!isInputVisibleAndEditable(box)) {
      return { ok: false, readback: readSegmented(target), reason: 'box_disconnected' };
    }
    // If a framework handler on box 0 already distributed characters into box i, don't overwrite redundantly.
    if (i > 0 && box.value === chars[i]) {
      continue;
    }
    dispatchKeyChar(box, 'keydown', chars[i]);
    if (!setInputValueNative(box, chars[i])) {
      return { ok: false, readback: readSegmented(target), reason: 'beforeinput_canceled' };
    }
    dispatchKeyChar(box, 'keyup', chars[i]);
  }
  const lastBox = target.inputs[chars.length - 1];
  lastBox.dispatchEvent(new Event('change', { bubbles: true }));
  lastBox.focus();

  const readback = readSegmented(target);
  const ok = normalizeForComparison(readback) === normalizeForComparison(code);
  return { ok, readback, reason: ok ? undefined : 'readback_mismatch' };
}

/**
 * Async variant of `fillOTPTarget` that handles:
 * - React/Vue async paste/state flush (microtask + short render tick before flagging mismatch),
 * - Sequential-unlock segmented boxes where box `i+1` unlocks after box `i` receives a digit,
 * - Sites that immediately auto-submit, clear, mask (`••••••`), or unmount the input on the final digit.
 */
export async function fillOTPTargetAsync(
  target: OTPTarget,
  rawCode: string,
  watcher?: FormSubmitWatcher
): Promise<FillResult> {
  const code = (rawCode || '').trim();
  if (!code) return { ok: false, readback: '', reason: 'empty_code' };
  if (!isTargetStillValid(target)) {
    return { ok: false, readback: '', reason: 'target_invalid' };
  }
  const compact = code.replace(/[\s-]+/g, '');
  if (!canTargetFitCodeLength(target, compact.length)) {
    return { ok: false, readback: '', reason: 'length_mismatch' };
  }

  const checkSatisfied = (readback: string, inputs: HTMLInputElement[]): boolean => {
    if (normalizeForComparison(readback) === normalizeForComparison(code)) return true;
    if (isMaskedCodeMatch(readback, compact.length)) return true;
    if (watcher?.hasSubmitted()) return true;
    if (inputs.some((i) => !i.isConnected)) return true;
    return false;
  };

  if (target.kind === 'single') {
    const res = fillOTPTarget(target, rawCode);
    if (res.ok || res.reason === 'beforeinput_canceled') {
      return res;
    }
    if (checkSatisfied(res.readback, target.inputs)) {
      return { ok: true, readback: res.readback || code };
    }
    // Give async React/Vue controlled inputs one render tick to commit state.
    await new Promise((r) => setTimeout(r, 32));
    const delayed = target.primary.value;
    if (checkSatisfied(delayed, target.inputs)) {
      return { ok: true, readback: delayed || code };
    }
    return { ok: false, readback: delayed, reason: res.reason || 'readback_mismatch' };
  }

  const chars = Array.from(compact);
  if (chars.length !== target.inputs.length) {
    return { ok: false, readback: '', reason: 'length_mismatch' };
  }

  // Paste-first attempt on box 0 with microtask yield for Vue/React state sync.
  target.inputs[0].focus();
  dispatchSyntheticPaste(target.inputs[0], compact);
  await Promise.resolve();
  let afterPaste = readSegmented(target);
  if (checkSatisfied(afterPaste, target.inputs)) {
    const lastBox = target.inputs[chars.length - 1];
    if (lastBox.isConnected) {
      lastBox.dispatchEvent(new Event('change', { bubbles: true }));
      lastBox.focus();
    }
    return { ok: true, readback: afterPaste || code };
  }

  for (let i = 0; i < chars.length; i++) {
    const box = target.inputs[i];
    if (i > 0 && target.sequentialUnlock && (box.disabled || box.readOnly)) {
      for (let wait = 0; wait < 3 && (box.disabled || box.readOnly); wait++) {
        await new Promise((r) => setTimeout(r, 16));
      }
    }
    if (!box.isConnected && watcher?.hasSubmitted()) {
      return { ok: true, readback: code };
    }
    if (!isInputVisibleAndEditable(box)) {
      return { ok: false, readback: readSegmented(target), reason: 'box_disconnected' };
    }
    if (i > 0 && box.value === chars[i]) {
      continue;
    }
    dispatchKeyChar(box, 'keydown', chars[i]);
    if (!setInputValueNative(box, chars[i])) {
      return { ok: false, readback: readSegmented(target), reason: 'beforeinput_canceled' };
    }
    dispatchKeyChar(box, 'keyup', chars[i]);
    if (target.sequentialUnlock) {
      await Promise.resolve();
    }
  }

  const lastBox = target.inputs[chars.length - 1];
  if (lastBox.isConnected) {
    lastBox.dispatchEvent(new Event('change', { bubbles: true }));
    lastBox.focus();
  }
  let readback = readSegmented(target);
  if (checkSatisfied(readback, target.inputs)) {
    return { ok: true, readback: readback || code };
  }
  await new Promise((r) => setTimeout(r, 32));
  readback = readSegmented(target);
  if (checkSatisfied(readback, target.inputs)) {
    return { ok: true, readback: readback || code };
  }
  return { ok: false, readback, reason: 'readback_mismatch' };
}

/**
 * Universal manual fallback (sync core): fills ANY explicitly user-focused editable element.
 */
export function fillActiveEditableFallback(el: HTMLElement, rawCode: string): FillResult {
  const code = (rawCode || '').trim();
  if (!code) return { ok: false, readback: '', reason: 'empty_code' };
  if (!el || !el.isConnected) return { ok: false, readback: '', reason: 'target_invalid' };

  const compact = code.replace(/[\s-]+/g, '');

  if (el instanceof HTMLInputElement) {
    if (el.disabled || el.readOnly) return { ok: false, readback: '', reason: 'target_invalid' };
    const siblingGroup = findSiblingBoxGroup(el);

    el.focus();
    dispatchSyntheticPaste(el, compact);
    if (normalizeForComparison(el.value) === normalizeForComparison(code)) {
      el.dispatchEvent(new Event('change', { bubbles: true }));
      return { ok: true, readback: el.value };
    }
    if (siblingGroup) {
      const grpVal = readBoxGroupValue(siblingGroup);
      if (normalizeForComparison(grpVal) === normalizeForComparison(code)) {
        const last = siblingGroup[siblingGroup.length - 1];
        last.dispatchEvent(new Event('change', { bubbles: true }));
        last.focus();
        return { ok: true, readback: grpVal };
      }
      if (siblingGroup.length === compact.length) {
        const chars = Array.from(compact);
        for (let i = 0; i < chars.length; i++) {
          const box = siblingGroup[i];
          if (box.disabled || box.readOnly) continue;
          if (i > 0 && box.value === chars[i]) continue;
          dispatchKeyChar(box, 'keydown', chars[i]);
          setInputValueNative(box, chars[i], true);
          dispatchKeyChar(box, 'keyup', chars[i]);
        }
        const finalGrp = readBoxGroupValue(siblingGroup);
        const last = siblingGroup[siblingGroup.length - 1];
        last.dispatchEvent(new Event('change', { bubbles: true }));
        last.focus();
        if (normalizeForComparison(finalGrp) === normalizeForComparison(code) || isMaskedCodeMatch(finalGrp, compact.length)) {
          return { ok: true, readback: finalGrp };
        }
      }
    }

    let val = code;
    if (el.maxLength > 0 && val.length > el.maxLength) {
      val = compact;
    }
    if (el.maxLength > 0 && val.length > el.maxLength) {
      return { ok: false, readback: el.value, reason: 'length_mismatch' };
    }
    if (!setInputValueNative(el, val, true)) {
      return { ok: false, readback: el.value, reason: 'beforeinput_canceled' };
    }
    el.dispatchEvent(new Event('change', { bubbles: true }));
    const ok = normalizeForComparison(el.value) === normalizeForComparison(code) || isMaskedCodeMatch(el.value, compact.length);
    return { ok, readback: el.value, reason: ok ? undefined : 'readback_mismatch' };
  }

  if (el instanceof HTMLTextAreaElement) {
    if (el.disabled || el.readOnly) return { ok: false, readback: '', reason: 'target_invalid' };
    el.focus();
    dispatchSyntheticPaste(el, code);
    if (normalizeForComparison(el.value) === normalizeForComparison(code)) {
      el.dispatchEvent(new Event('change', { bubbles: true }));
      return { ok: true, readback: el.value };
    }
    if (nativeTextAreaSetter) {
      nativeTextAreaSetter.call(el, code);
    } else {
      el.value = code;
    }
    el.dispatchEvent(new Event('input', { bubbles: true, composed: true }));
    el.dispatchEvent(new Event('change', { bubbles: true }));
    const ok = normalizeForComparison(el.value) === normalizeForComparison(code);
    return { ok, readback: el.value, reason: ok ? undefined : 'readback_mismatch' };
  }

  if (el.isContentEditable) {
    el.focus();
    dispatchSyntheticPaste(el, code);
    if (normalizeForComparison(el.textContent || '') === normalizeForComparison(code)) {
      return { ok: true, readback: el.textContent || '' };
    }
    try {
      document.execCommand('insertText', false, code);
    } catch {
      el.textContent = code;
    }
    if (normalizeForComparison(el.textContent || '') !== normalizeForComparison(code)) {
      el.textContent = code;
    }
    el.dispatchEvent(new Event('input', { bubbles: true, composed: true }));
    const readback = el.textContent || '';
    const ok = normalizeForComparison(readback) === normalizeForComparison(code);
    return { ok, readback, reason: ok ? undefined : 'readback_mismatch' };
  }

  return { ok: false, readback: '', reason: 'unsupported_element' };
}

/**
 * Async universal fallback that also handles async React/Vue paste distribution across sibling boxes,
 * sequential-unlock boxes, and immediate SPA auto-submit/unmount without false failure toasts.
 */
export async function fillActiveEditableFallbackAsync(
  el: HTMLElement,
  rawCode: string,
  watcher?: FormSubmitWatcher
): Promise<FillResult> {
  const code = (rawCode || '').trim();
  if (!code) return { ok: false, readback: '', reason: 'empty_code' };
  if (!el || !el.isConnected) return { ok: false, readback: '', reason: 'target_invalid' };

  const compact = code.replace(/[\s-]+/g, '');
  if (!(el instanceof HTMLInputElement)) {
    const res = fillActiveEditableFallback(el, rawCode);
    if (res.ok || watcher?.hasSubmitted() || !el.isConnected) {
      return { ok: true, readback: res.readback || code };
    }
    return res;
  }

  if (el.disabled || el.readOnly) return { ok: false, readback: '', reason: 'target_invalid' };
  const siblingGroup = findSiblingBoxGroup(el);

  const checkDone = (): FillResult | null => {
    if (watcher?.hasSubmitted() || !el.isConnected) {
      return { ok: true, readback: code };
    }
    if (normalizeForComparison(el.value) === normalizeForComparison(code) || isMaskedCodeMatch(el.value, compact.length)) {
      return { ok: true, readback: el.value };
    }
    if (siblingGroup) {
      const grpVal = readBoxGroupValue(siblingGroup);
      if (normalizeForComparison(grpVal) === normalizeForComparison(code) || isMaskedCodeMatch(grpVal, compact.length)) {
        return { ok: true, readback: grpVal };
      }
      if (siblingGroup.some((b) => !b.isConnected)) {
        return { ok: true, readback: grpVal || code };
      }
    }
    return null;
  };

  // 1. Always try synthetic paste FIRST (even if el.maxLength === 1, since 6-box widgets listen to paste!).
  el.focus();
  dispatchSyntheticPaste(el, compact);
  await Promise.resolve();
  const pastedSync = checkDone();
  if (pastedSync) {
    if (el.isConnected) el.dispatchEvent(new Event('change', { bubbles: true }));
    return pastedSync;
  }

  // Brief render tick for async Vue/React paste handlers that distribute digits on nextTick.
  await new Promise((r) => setTimeout(r, 32));
  const pastedAsync = checkDone();
  if (pastedAsync) {
    if (el.isConnected) el.dispatchEvent(new Event('change', { bubbles: true }));
    return pastedAsync;
  }

  // 2. If focused inside an unrecognized 4..8-box sibling group matching code length, fill all boxes sequentially.
  if (siblingGroup && siblingGroup.length === compact.length) {
    const chars = Array.from(compact);
    for (let i = 0; i < chars.length; i++) {
      const box = siblingGroup[i];
      if (i > 0 && (box.disabled || box.readOnly)) {
        for (let wait = 0; wait < 3 && (box.disabled || box.readOnly); wait++) {
          await new Promise((r) => setTimeout(r, 16));
        }
      }
      if (!box.isConnected && watcher?.hasSubmitted()) {
        return { ok: true, readback: code };
      }
      if (box.disabled || box.readOnly) continue;
      if (i > 0 && box.value === chars[i]) continue;
      dispatchKeyChar(box, 'keydown', chars[i]);
      setInputValueNative(box, chars[i], true);
      dispatchKeyChar(box, 'keyup', chars[i]);
      await Promise.resolve();
    }
    const last = siblingGroup[siblingGroup.length - 1];
    if (last.isConnected) {
      last.dispatchEvent(new Event('change', { bubbles: true }));
      last.focus();
    }
    const grpOk = checkDone();
    if (grpOk) return grpOk;
    await new Promise((r) => setTimeout(r, 32));
    const grpDelayed = checkDone();
    if (grpDelayed) return grpDelayed;
    return { ok: false, readback: readBoxGroupValue(siblingGroup), reason: 'readback_mismatch' };
  }

  // 3. Genuine single input fallback.
  let val = code;
  if (el.maxLength > 0 && val.length > el.maxLength) {
    val = compact;
  }
  if (el.maxLength > 0 && val.length > el.maxLength) {
    return { ok: false, readback: el.value, reason: 'length_mismatch' };
  }
  if (!setInputValueNative(el, val, true)) {
    return { ok: false, readback: el.value, reason: 'beforeinput_canceled' };
  }
  if (el.isConnected) {
    el.dispatchEvent(new Event('change', { bubbles: true }));
  }
  const singleOk = checkDone();
  if (singleOk) return singleOk;
  await new Promise((r) => setTimeout(r, 32));
  const singleDelayed = checkDone();
  if (singleDelayed) return singleDelayed;
  return { ok: false, readback: el.value, reason: 'readback_mismatch' };
}

function readSegmented(target: OTPTarget): string {
  return target.inputs.map((inp) => inp.value || '').join('');
}

function isElementVisible(el: HTMLElement): boolean {
  if (!el.isConnected) return false;
  const st = window.getComputedStyle(el);
  if (
    st.display === 'none' ||
    st.visibility === 'hidden' ||
    (st.opacity !== '' && Number.parseFloat(st.opacity) === 0)
  ) {
    return false;
  }
  const r = el.getBoundingClientRect();
  return r.width > 0 && r.height > 0;
}

function isButtonEnabled(btn: HTMLButtonElement | HTMLInputElement): boolean {
  if (btn.disabled) return false;
  if (btn.getAttribute('aria-disabled') === 'true') return false;
  if (btn.getAttribute('aria-busy') === 'true') return false;
  return true;
}

function buttonLabelText(btn: HTMLButtonElement | HTMLInputElement): string {
  if (btn instanceof HTMLInputElement) {
    return `${btn.value || ''} ${btn.getAttribute('aria-label') || ''}`.trim().toLowerCase();
  }
  return `${btn.textContent || ''} ${btn.getAttribute('aria-label') || ''}`.trim().toLowerCase();
}

function hasOtherEmptyRequiredFields(form: HTMLFormElement, otpInputs: Set<HTMLInputElement>): boolean {
  const controls = Array.from(form.querySelectorAll<HTMLInputElement | HTMLSelectElement | HTMLTextAreaElement>('input, select, textarea'));
  for (const ctrl of controls) {
    if (ctrl instanceof HTMLInputElement && otpInputs.has(ctrl)) continue;
    if (ctrl.disabled) continue;
    if (ctrl instanceof HTMLInputElement && (ctrl.type === 'hidden' || ctrl.type === 'submit' || ctrl.type === 'button')) {
      continue;
    }
    if (!isElementVisible(ctrl)) continue;
    if (ctrl.required) {
      if (ctrl instanceof HTMLInputElement && (ctrl.type === 'checkbox' || ctrl.type === 'radio')) {
        if (!ctrl.checked) return true;
      } else if (ctrl.value.trim() === '') {
        return true;
      }
    }
  }
  return false;
}

export interface FormSubmitWatcher {
  hasSubmitted: () => boolean;
  dispose: () => void;
}

function isEffectivePostSubmission(
  form: HTMLFormElement,
  btn: HTMLButtonElement | HTMLInputElement
): boolean {
  // Per HTML spec, method/formmethod are ASCII case-insensitive with NO whitespace trimming,
  // and an explicitly present empty formmethod="" overrides form.method to invalid-value default ("get").
  if (btn.hasAttribute('formmethod')) {
    return btn.getAttribute('formmethod')?.toLowerCase() === 'post';
  }
  return form.getAttribute('method')?.toLowerCase() === 'post';
}

/**
 * Watches a target form BEFORE filling so that if the page's own SPA handler auto-submits
 * immediately upon receiving the final digit (including brief async loading/busy/disabled states
 * that clear before the delay elapses), `attemptSafeAutoSubmit` will NOT double-submit.
 */
export function createFormSubmitWatcher(form: HTMLFormElement | null): FormSubmitWatcher {
  let submitted = false;
  const onSubmit = () => {
    submitted = true;
  };
  const onNav = () => {
    submitted = true;
  };
  let mo: MutationObserver | null = null;
  if (form) {
    form.addEventListener('submit', onSubmit, true);
    if (typeof MutationObserver !== 'undefined') {
      mo = new MutationObserver((records) => {
        for (const rec of records) {
          const el = rec.target;
          if (!(el instanceof Element)) continue;
          if (
            el.getAttribute('aria-busy') === 'true' ||
            el.getAttribute('data-loading') === 'true' ||
            el.getAttribute('aria-disabled') === 'true' ||
            (el instanceof HTMLButtonElement && el.disabled) ||
            (el instanceof HTMLInputElement && el.type === 'submit' && el.disabled)
          ) {
            submitted = true;
            break;
          }
        }
      });
      mo.observe(form, {
        subtree: true,
        attributes: true,
        attributeFilter: ['aria-busy', 'data-loading', 'disabled', 'aria-disabled'],
      });
    }
  }
  window.addEventListener('beforeunload', onNav);
  window.addEventListener('pagehide', onNav);
  window.addEventListener('hashchange', onNav);
  window.addEventListener('popstate', onNav);

  return {
    hasSubmitted: () => submitted,
    dispose: () => {
      if (form) {
        form.removeEventListener('submit', onSubmit, true);
      }
      mo?.disconnect();
      window.removeEventListener('beforeunload', onNav);
      window.removeEventListener('pagehide', onNav);
      window.removeEventListener('hashchange', onNav);
      window.removeEventListener('popstate', onNav);
    },
  };
}

function resolveControlForm(ctrl: HTMLButtonElement | HTMLInputElement): HTMLFormElement | null {
  const attr = ctrl.getAttribute('form');
  if (attr !== null) {
    const ref = attr.trim() ? document.getElementById(attr.trim()) : null;
    return ref instanceof HTMLFormElement ? ref : null;
  }
  return ctrl.form || null;
}

/**
 * Finds an unambiguous POST submit button strictly owned by `target.form`.
 * Enforces HTML spec submission rules:
 * - Form-less buttons are NEVER auto-submitted.
 * - Omitted `method` defaults to GET -> rejected.
 * - `method="dialog"` or `formmethod` override != `post` -> rejected.
 * - Buttons owned by a different form (`btn.form !== target.form`) -> rejected.
 */
export function findSafeSubmitButton(target: OTPTarget): HTMLButtonElement | HTMLInputElement | null {
  const form = target.form;
  if (!form || !form.isConnected) {
    return null;
  }
  if (form.getAttribute('aria-busy') === 'true' || form.getAttribute('data-loading') === 'true') {
    return null;
  }

  const otpSet = new Set(target.inputs);
  if (hasOtherEmptyRequiredFields(form, otpSet)) {
    return null;
  }
  if (typeof form.checkValidity === 'function' && !form.checkValidity()) {
    return null;
  }

  // Collect buttons inside the form or associated via form="<id>".
  const buttonSet = new Set<HTMLButtonElement | HTMLInputElement>();
  form.querySelectorAll<HTMLButtonElement | HTMLInputElement>('button, input[type="submit"]').forEach((b) => {
    buttonSet.add(b);
  });
  if (form.id) {
    try {
      document
        .querySelectorAll<HTMLButtonElement | HTMLInputElement>(
          `button[form="${CSS.escape(form.id)}"], input[type="submit"][form="${CSS.escape(form.id)}"]`
        )
        .forEach((b) => buttonSet.add(b));
    } catch {
      // ignore CSS.escape edge cases
    }
  }

  const validCandidates: Array<{ btn: HTMLButtonElement | HTMLInputElement; priority: number }> = [];

  for (const btn of buttonSet) {
    if (resolveControlForm(btn) !== form) continue;
    if (!isElementVisible(btn) || !isButtonEnabled(btn)) continue;

    const isExplicitSubmit =
      (btn instanceof HTMLInputElement && btn.type === 'submit') ||
      (btn instanceof HTMLButtonElement && btn.type === 'submit');
    if (!isExplicitSubmit) continue;

    // Strict HTML-spec effective POST check (no whitespace trimming; empty formmethod="" -> GET).
    if (!isEffectivePostSubmission(form, btn)) continue;

    const label = buttonLabelText(btn);
    if (BLOCKED_SUBMIT_KEYWORDS.some((kw) => label.includes(kw))) {
      continue;
    }

    const hasPositiveText = POSITIVE_SUBMIT_KEYWORDS.some((kw) => label.includes(kw));
    validCandidates.push({ btn, priority: hasPositiveText ? 3 : 2 });
  }

  if (validCandidates.length === 0) return null;
  validCandidates.sort((a, b) => b.priority - a.priority);

  // Refuse ambiguous multiple top-priority buttons so we never click the wrong action.
  const topPriority = validCandidates[0].priority;
  const topMatches = validCandidates.filter((c) => c.priority === topPriority);
  if (topMatches.length !== 1) return null;
  return topMatches[0].btn;
}

/**
 * Safely attempts to click an unambiguous POST submit button after waiting `delayMs` for SPA updates,
 * aborting immediately if the page/form already submitted, navigated, became busy, or lost focus/state.
 */
export async function attemptSafeAutoSubmit(
  target: OTPTarget,
  expectedCode: string,
  watcher?: FormSubmitWatcher,
  canStillSubmit?: () => boolean,
  delayMs = 250
): Promise<boolean> {
  const beforeHref = window.location.href;
  await new Promise((r) => setTimeout(r, delayMs));

  if (watcher?.hasSubmitted()) return false;
  if (canStillSubmit && !canStillSubmit()) return false;
  if (document.visibilityState !== 'visible') return false;
  if (window.location.href !== beforeHref) return false;
  if (!isTargetStillValid(target)) return false;

  // Confirm filled code is still present intact (if site already cleared/submitted, abort).
  const currentVal = target.kind === 'single' ? target.primary.value : readSegmented(target);
  if (normalizeForComparison(currentVal) !== normalizeForComparison(expectedCode)) {
    return false;
  }

  // Abort if any busy/loading indicator appeared inside the form while waiting.
  if (target.form?.querySelector('[aria-busy="true"], [data-loading="true"]')) {
    return false;
  }

  const btn = findSafeSubmitButton(target);
  if (!btn) return false;
  btn.click();
  return true;
}
