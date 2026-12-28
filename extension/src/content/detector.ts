export interface OTPTarget {
  kind: 'single' | 'segmented';
  primary: HTMLInputElement;
  inputs: HTMLInputElement[];
  form: HTMLFormElement | null;
  score: number;
  /** True ONLY when explicit OTP semantics (autocomplete="one-time-code" or strong OTP keyword) are confirmed. */
  autoFillEligible: boolean;
}

const EXCLUDED_INPUT_TYPES = new Set([
  'hidden',
  'checkbox',
  'radio',
  'submit',
  'button',
  'reset',
  'image',
  'file',
  'date',
  'datetime-local',
  'time',
  'month',
  'week',
  'color',
  'range',
  'email',
  'url',
  'search',
]);

const EXCLUDED_AUTOCOMPLETE = new Set([
  'username',
  'email',
  'tel',
  'tel-national',
  'tel-country-code',
  'current-password',
  'new-password',
  'cc-number',
  'cc-csc',
  'cc-exp',
  'cc-exp-month',
  'cc-exp-year',
  'cc-name',
  'postal-code',
  'street-address',
  'name',
  'given-name',
  'family-name',
  'organization',
  'bday',
]);

const STRONG_OTP_KEYWORDS = [
  '验证码',
  '校验码',
  '动态码',
  '短信码',
  '安全码',
  '动态口令',
  '一次性密码',
  '确认码',
  '邮箱验证',
  'verification code',
  'verification_code',
  'verification-code',
  'verify code',
  'verify_code',
  'verifycode',
  'security code',
  'security_code',
  'login code',
  'sign-in code',
  'signin code',
  'confirmation code',
  'authentication code',
  'auth code',
  'authcode',
  'sms code',
  'smscode',
  'email code',
  'emailcode',
  'vcode',
  'one-time',
  'onetime',
  'passcode',
  'totp',
  'otp',
  '2fa',
  'mfa',
];

const NEGATIVE_KEYWORDS = [
  '图形验证码',
  '图片验证码',
  '人机验证',
  '滑块',
  'captcha',
  'recaptcha',
  'turnstile',
  'username',
  '用户名',
  '账号',
  '邮箱地址',
  '手机号',
  '电话号码',
  'phone number',
  'mobile number',
  'credit card',
  'card number',
  '银行卡',
  'cvv',
  'cvc',
  'postal',
  'zip code',
  '邮编',
  'search',
  '搜索',
  'price',
  'amount',
  '金额',
  '数量',
  'quantity',
  'coupon',
  'promo',
  '优惠码',
  '折扣码',
  '邀请码',
  'referral',
];

function isASCIIWordChar(code: number): boolean {
  return (code >= 97 && code <= 122) || (code >= 65 && code <= 90) || (code >= 48 && code <= 57);
}

/**
 * Word-boundary safe keyword match for ASCII keywords (prevents "footprint" matching "otp")
 * while allowing CJK keywords to match cleanly inside Chinese labels.
 */
export function containsKeywordSafe(haystack: string, keyword: string): boolean {
  const lower = haystack.toLowerCase();
  const kw = keyword.toLowerCase();
  if (!kw) return false;
  const checkStart = isASCIIWordChar(kw.charCodeAt(0));
  const checkEnd = isASCIIWordChar(kw.charCodeAt(kw.length - 1));

  let idx = 0;
  while (idx <= lower.length - kw.length) {
    const pos = lower.indexOf(kw, idx);
    if (pos < 0) return false;
    const okStart = !checkStart || pos === 0 || !isASCIIWordChar(lower.charCodeAt(pos - 1));
    const end = pos + kw.length;
    const okEnd = !checkEnd || end >= lower.length || !isASCIIWordChar(lower.charCodeAt(end));
    if (okStart && okEnd) return true;
    idx = pos + 1;
  }
  return false;
}

export function isInputVisibleAndEditable(el: HTMLInputElement): boolean {
  if (!el || !el.isConnected) return false;
  if (el.disabled || el.readOnly) return false;
  const type = (el.getAttribute('type') || 'text').toLowerCase();
  if (EXCLUDED_INPUT_TYPES.has(type)) return false;

  const style = window.getComputedStyle(el);
  if (
    style.display === 'none' ||
    style.visibility === 'hidden' ||
    (style.opacity !== '' && Number.parseFloat(style.opacity) === 0)
  ) {
    return false;
  }
  const rect = el.getBoundingClientRect();
  if (rect.width < 12 || rect.height < 12) return false;
  return true;
}

function getAssociatedLabelText(el: HTMLInputElement): string {
  const parts: string[] = [];
  if (el.labels && el.labels.length > 0) {
    for (const lbl of Array.from(el.labels)) {
      if (lbl.textContent) parts.push(lbl.textContent.trim());
    }
  }
  const labelledBy = el.getAttribute('aria-labelledby');
  if (labelledBy) {
    for (const id of labelledBy.split(/\s+/)) {
      const ref = document.getElementById(id);
      if (ref?.textContent) parts.push(ref.textContent.trim());
    }
  }
  if (el.id) {
    try {
      const lbl = document.querySelector(`label[for="${CSS.escape(el.id)}"]`);
      if (lbl?.textContent) parts.push(lbl.textContent.trim());
    } catch {
      // ignore CSS.escape edge cases
    }
  }
  const closestLabel = el.closest('label');
  if (closestLabel?.textContent) {
    parts.push(closestLabel.textContent.trim());
  }
  return parts.join(' ');
}

function getFieldSignalsText(el: HTMLInputElement): string {
  return [
    el.name || '',
    el.id || '',
    el.placeholder || '',
    el.getAttribute('aria-label') || '',
    el.getAttribute('data-testid') || '',
    getAssociatedLabelText(el),
  ]
    .filter(Boolean)
    .join(' ');
}

function getNearbyContextText(el: HTMLInputElement): string {
  const container = el.closest('form, fieldset, [role="dialog"], section, main') || el.parentElement;
  if (!container) return '';
  const headings = Array.from(container.querySelectorAll('h1, h2, h3, legend, p, label'))
    .slice(0, 6)
    .map((n) => n.textContent?.trim() || '')
    .filter((t) => t.length > 0 && t.length <= 140);

  // Real-world login cards commonly place heading/instruction text immediately BEFORE <form>.
  // Walk backwards ONLY over immediately preceding siblings and stop at another <form>
  // so headings belonging to a later or different form can never contaminate this form's semantics.
  if (
    container.tagName === 'FORM' &&
    container.parentElement &&
    container.parentElement !== document.body &&
    container.parentElement !== document.documentElement
  ) {
    let prev = container.previousElementSibling;
    for (let steps = 0; steps < 4 && prev; steps++, prev = prev.previousElementSibling) {
      if (prev.tagName === 'FORM' || prev.querySelector('form')) {
        break;
      }
      if (/^(H1|H2|H3|P|HEADER|LABEL)$/.test(prev.tagName)) {
        const t = prev.textContent?.trim() || '';
        if (t.length > 0 && t.length <= 140) {
          headings.push(t);
        }
      }
    }
  }
  return headings.join(' ');
}

function hasAnyKeyword(text: string, list: string[]): boolean {
  for (const kw of list) {
    if (containsKeywordSafe(text, kw)) return true;
  }
  return false;
}

/**
 * Detects a segmented multi-box OTP group (4 to 8 adjacent narrow/maxlength=1 inputs)
 * belonging to the SAME form (or all form-less) containing `anchor`.
 * Rejects credit card 4x4 groups, cross-form groupings, and date triples.
 * Zero-confirm `autoFillEligible` requires explicit OTP semantics.
 */
export function detectSegmentedGroup(anchor: HTMLInputElement): OTPTarget | null {
  if (!isInputVisibleAndEditable(anchor)) return null;
  if (!isSingleCharOtpCell(anchor)) return null;

  const anchorForm = anchor.form || null;
  const container = findSegmentedContainer(anchor, anchorForm);
  if (!container) return null;

  const candidates = Array.from(container.querySelectorAll<HTMLInputElement>('input')).filter(
    (inp) =>
      isInputVisibleAndEditable(inp) &&
      isSingleCharOtpCell(inp) &&
      (inp.form || null) === anchorForm
  );
  if (candidates.length < 4 || candidates.length > 8) return null;
  if (!candidates.includes(anchor)) return null;

  // Reject if inputs have conflicting autocomplete like cc-number or explicit negative cues.
  const combinedSignals =
    candidates.map((c) => getFieldSignalsText(c)).join(' ') + ' ' + getNearbyContextText(anchor);
  for (const c of candidates) {
    const ac = (c.getAttribute('autocomplete') || '').trim().toLowerCase();
    if (EXCLUDED_AUTOCOMPLETE.has(ac)) return null;
  }
  const hasOneTimeAC = candidates.some(
    (c) => (c.getAttribute('autocomplete') || '').trim().toLowerCase() === 'one-time-code'
  );
  const hasStrongSemantics = hasOneTimeAC || hasAnyKeyword(combinedSignals, STRONG_OTP_KEYWORDS);
  if (hasAnyKeyword(combinedSignals, NEGATIVE_KEYWORDS) && !hasStrongSemantics) {
    return null;
  }

  let score = 80;
  if (hasOneTimeAC) {
    score = 120;
  } else if (hasStrongSemantics) {
    score = 105;
  }

  return {
    kind: 'segmented',
    primary: candidates[0],
    inputs: candidates,
    form: anchorForm,
    score,
    autoFillEligible: hasStrongSemantics,
  };
}

function isSingleCharOtpCell(el: HTMLInputElement): boolean {
  const type = (el.getAttribute('type') || 'text').toLowerCase();
  if (type !== 'text' && type !== 'tel' && type !== 'number' && type !== 'password') {
    return false;
  }
  const ml = el.maxLength;
  if (ml === 1) return true;
  if (ml > 1 && ml <= 4) {
    // Reject 4-digit credit card segments; allow maxlength=6 on first box ONLY if siblings are maxlength=1.
    return false;
  }
  const rect = el.getBoundingClientRect();
  const inputMode = (el.getAttribute('inputmode') || '').toLowerCase();
  return rect.width > 0 && rect.width <= 64 && (inputMode === 'numeric' || inputMode === 'decimal' || type === 'tel' || type === 'number');
}

function findSegmentedContainer(el: HTMLInputElement, anchorForm: HTMLFormElement | null): HTMLElement | null {
  let cur: HTMLElement | null = el.parentElement;
  for (let depth = 0; depth < 4 && cur; depth++) {
    const cells = Array.from(cur.querySelectorAll<HTMLInputElement>('input')).filter(
      (inp) =>
        isInputVisibleAndEditable(inp) &&
        isSingleCharOtpCell(inp) &&
        (inp.form || null) === anchorForm
    );
    if (cells.length >= 4 && cells.length <= 8) {
      return cur;
    }
    if (cells.length > 8) {
      return null;
    }
    cur = cur.parentElement;
  }
  return null;
}

/**
 * Scores a single input element as a candidate OTP field.
 * Returns null if excluded or below precision threshold.
 */
export function detectOTPTargetForElement(el: HTMLInputElement): OTPTarget | null {
  if (!isInputVisibleAndEditable(el)) return null;

  // 1. Check segmented multi-box group first.
  const seg = detectSegmentedGroup(el);
  if (seg) return seg;

  const ac = (el.getAttribute('autocomplete') || '').trim().toLowerCase();
  if (EXCLUDED_AUTOCOMPLETE.has(ac)) return null;

  const type = (el.getAttribute('type') || 'text').toLowerCase();
  const fieldText = getFieldSignalsText(el);
  const hasStrongFieldKw = hasAnyKeyword(fieldText, STRONG_OTP_KEYWORDS);

  // Strict password field protection: never hijack normal password inputs!
  if (type === 'password') {
    const isPasswordLabeled =
      containsKeywordSafe(fieldText, 'password') ||
      containsKeywordSafe(fieldText, 'passphrase') ||
      (fieldText.includes('密码') && !fieldText.includes('动态密码') && !fieldText.includes('一次性密码'));
    if (ac !== 'one-time-code' && (!hasStrongFieldKw || isPasswordLabeled)) {
      return null;
    }
  }

  // Reject explicit negative fields (graphic captcha, phone, email, card, zip, search, coupon).
  if (hasAnyKeyword(fieldText, NEGATIVE_KEYWORDS) && ac !== 'one-time-code') {
    return null;
  }

  let score = 0;

  if (ac === 'one-time-code') {
    score += 100;
  }
  if (hasStrongFieldKw) {
    score += 75;
  }

  // Supporting numeric/length constraints boost confidence when paired with context.
  const inputMode = (el.getAttribute('inputmode') || '').toLowerCase();
  const ml = el.maxLength;
  const pattern = el.getAttribute('pattern') || '';
  const hasOtpLength = ml >= 4 && ml <= 8;
  const hasDigitHint = inputMode === 'numeric' || type === 'tel' || /\\d\{[4-8]\}|\[0-9\]\{[4-8]\}/.test(pattern);

  if (hasOtpLength) score += 15;
  if (hasDigitHint) score += 10;

  // If field text itself has generic "code"/"口令" + nearby OTP heading context.
  let hasNearbyStrongContext = false;
  if (score < 70) {
    const hasGenericCode =
      containsKeywordSafe(fieldText, 'code') ||
      containsKeywordSafe(fieldText, 'pin') ||
      fieldText.includes('口令');
    if (hasGenericCode) {
      const nearby = getNearbyContextText(el);
      if (hasAnyKeyword(nearby, STRONG_OTP_KEYWORDS) && !hasAnyKeyword(nearby, NEGATIVE_KEYWORDS)) {
        score += 55;
        hasNearbyStrongContext = true;
      }
    }
  }

  if (score < 70) return null;

  return {
    kind: 'single',
    primary: el,
    inputs: [el],
    form: el.form || null,
    score,
    autoFillEligible: ac === 'one-time-code' || hasStrongFieldKw || hasNearbyStrongContext,
  };
}

/**
 * Scans the current document for all unique visible OTP targets sorted by confidence score.
 */
export function findOTPTargetsInDocument(doc: Document = document): OTPTarget[] {
  const inputs = Array.from(doc.querySelectorAll<HTMLInputElement>('input'));
  const seenInputs = new Set<HTMLInputElement>();
  const targets: OTPTarget[] = [];

  for (const inp of inputs) {
    if (seenInputs.has(inp)) continue;
    const target = detectOTPTargetForElement(inp);
    if (!target) continue;
    for (const member of target.inputs) {
      seenInputs.add(member);
    }
    targets.push(target);
  }

  targets.sort((a, b) => b.score - a.score);
  return targets;
}

export function getTargetBoundingRect(target: OTPTarget): DOMRect {
  if (target.kind === 'single' || target.inputs.length <= 1) {
    return target.primary.getBoundingClientRect();
  }
  let left = Infinity;
  let top = Infinity;
  let right = -Infinity;
  let bottom = -Infinity;
  for (const inp of target.inputs) {
    const r = inp.getBoundingClientRect();
    if (r.left < left) left = r.left;
    if (r.top < top) top = r.top;
    if (r.right > right) right = r.right;
    if (r.bottom > bottom) bottom = r.bottom;
  }
  return new DOMRect(left, top, Math.max(0, right - left), Math.max(0, bottom - top));
}

export function isTargetEmpty(target: OTPTarget): boolean {
  return target.inputs.every((inp) => inp.value.trim() === '');
}

export function isTargetStillValid(target: OTPTarget): boolean {
  return target.inputs.length > 0 && target.inputs.every((inp) => isInputVisibleAndEditable(inp));
}
