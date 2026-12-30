export interface OTPTarget {
  kind: 'single' | 'segmented';
  primary: HTMLInputElement;
  inputs: HTMLInputElement[];
  form: HTMLFormElement | null;
  score: number;
  /** True ONLY when explicit OTP semantics (autocomplete="one-time-code" or strong OTP keyword) are confirmed. */
  autoFillEligible: boolean;
  /** Visible wrapper element to anchor trigger pill & dropdown (e.g. 6 visual div slots for transparent single input). */
  anchorElement?: HTMLElement;
  /** True when `primary` is an overlaid/transparent single `<input>` backed by visual boxes. */
  isOverlayInput?: boolean;
  /** True when segmented boxes `1..N-1` start disabled/readOnly and unlock sequentially as earlier digits are filled. */
  sequentialUnlock?: boolean;
  /** True only for explicit user-triggered active-focus fallback targets (never eligible for auto/confirm). */
  isManualFallback?: boolean;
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

/**
 * Additional verification context phrases ONLY honored when paired with confirmed 4..8 square OTP box geometry
 * (never used on standalone generic single inputs, preventing false positives on normal forms).
 */
const BOX_GROUP_OTP_KEYWORDS = [
  '登录验证',
  '安全验证',
  '身份验证',
  '二次验证',
  '两步验证',
  '手机验证',
  '短信验证',
  '识别码',
  'verify your',
  'two-step',
  'two-factor',
  'sign-in verification',
  'login verification',
];

const SECRET_OR_CONFIG_NEGATIVE_KEYWORDS = [
  '密钥',
  '密钥值',
  '私钥',
  '公钥',
  '访问密钥',
  '运行时密钥',
  '环境变量',
  'secret',
  'secret_key',
  'secret-key',
  'api key',
  'api_key',
  'api-key',
  'apikey',
  'access key',
  'access_key',
  'access-key',
  'authkey',
  'auth_key',
  'auth-key',
  'private key',
  'private_key',
  'private-key',
  'client secret',
  'client_secret',
  'client-secret',
  'webhook secret',
  'environment variable',
  'env var',
];

const CONTEXT_NEGATIVE_KEYWORDS = [
  ...SECRET_OR_CONFIG_NEGATIVE_KEYWORDS,
  '图形验证码',
  '图片验证码',
  '人机验证',
  '滑块',
  'captcha',
  'recaptcha',
  'turnstile',
  'credit card',
  'card number',
  '银行卡',
  'cvv',
  'cvc',
  'postal',
  'zip code',
  '邮编',
  'coupon',
  'promo',
  '优惠码',
  '折扣码',
  '邀请码',
  'referral',
];

const NEGATIVE_KEYWORDS = [
  ...CONTEXT_NEGATIVE_KEYWORDS,
  'username',
  '用户名',
  '账号',
  '邮箱地址',
  '手机号',
  '电话号码',
  'phone number',
  'mobile number',
  'search',
  '搜索',
  'price',
  'amount',
  '金额',
  '数量',
  'quantity',
  '有效期',
  '超时时间',
  '过期时间',
  '冷却时间',
  '间隔时间',
  '尝试次数',
  '最大次数',
  '上限',
  '阈值',
  '端口号',
  'ttl',
  'timeout',
  'cooldown',
  'duration',
  'interval',
  'expiration',
  'max_attempts',
  'retry_limit',
];

function isSelfConsoleDocument(doc: Document | null | undefined): boolean {
  return Boolean(doc?.documentElement?.hasAttribute('data-fy1otp-console'));
}

function isSecretOrConfigField(
  fieldText: string,
  nearbyText: string,
  hasStrongFieldKw: boolean
): boolean {
  if (hasStrongFieldKw) return false;
  if (hasAnyKeyword(fieldText, SECRET_OR_CONFIG_NEGATIVE_KEYWORDS)) {
    return true;
  }
  if (
    nearbyText &&
    hasAnyKeyword(nearbyText, SECRET_OR_CONFIG_NEGATIVE_KEYWORDS) &&
    !hasAnyKeyword(nearbyText, STRONG_OTP_KEYWORDS)
  ) {
    return true;
  }
  return false;
}

function isNonOtpNumericRangeInput(el: HTMLInputElement): boolean {
  const rawMax = el.getAttribute('max');
  if (rawMax !== null && rawMax.trim() !== '') {
    const maxVal = Number(rawMax);
    // Standalone single OTP inputs hold at least 4 digits (0000..9999); max < 1000 is a config/count parameter.
    if (Number.isFinite(maxVal) && maxVal > 0 && maxVal < 1000) {
      return true;
    }
  }
  const rawStep = el.getAttribute('step');
  if (rawStep !== null && rawStep.trim() !== '' && rawStep.trim().toLowerCase() !== 'any') {
    const stepVal = Number(rawStep);
    if (Number.isFinite(stepVal) && stepVal !== 1) {
      return true;
    }
  }
  return false;
}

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

export function isElementRectVisible(el: HTMLElement): boolean {
  if (!el || !el.isConnected) return false;
  const style = window.getComputedStyle(el);
  if (
    style.display === 'none' ||
    style.visibility === 'hidden' ||
    (style.opacity !== '' && Number.parseFloat(style.opacity) === 0)
  ) {
    return false;
  }
  const rect = el.getBoundingClientRect();
  return rect.width >= 12 && rect.height >= 12;
}

export function isInputVisibleAndEditable(el: HTMLInputElement): boolean {
  if (!el || !el.isConnected) return false;
  if (el.disabled || el.readOnly) return false;
  const type = (el.getAttribute('type') || 'text').toLowerCase();
  if (EXCLUDED_INPUT_TYPES.has(type)) return false;
  return isElementRectVisible(el);
}

function isInputVisibleBoxIgnoringReadonly(el: HTMLInputElement): boolean {
  if (!el || !el.isConnected) return false;
  const type = (el.getAttribute('type') || 'text').toLowerCase();
  if (EXCLUDED_INPUT_TYPES.has(type)) return false;
  return isElementRectVisible(el);
}

function isOverlayInputEditable(el: HTMLInputElement): boolean {
  if (!el || !el.isConnected) return false;
  if (el.disabled || el.readOnly) return false;
  const type = (el.getAttribute('type') || 'text').toLowerCase();
  if (type !== 'text' && type !== 'tel' && type !== 'number' && type !== 'password') return false;
  const style = window.getComputedStyle(el);
  if (style.display === 'none' || style.visibility === 'hidden') return false;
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
    el.className && typeof el.className === 'string' ? el.className : '',
    getAssociatedLabelText(el),
  ]
    .filter(Boolean)
    .join(' ');
}

function collectShortTextBlocks(root: HTMLElement, limit = 24): string[] {
  const out: string[] = [];
  const seen = new Set<string>();
  const nodes = Array.from(root.querySelectorAll<HTMLElement>('h1, h2, h3, h4, legend, p, label, small, span, div'));
  for (const n of nodes) {
    if (out.length >= limit) break;
    if (n.tagName === 'DIV' || n.tagName === 'SPAN') {
      if (n.querySelector('form, input')) continue;
      if (n.children.length > 4) continue;
    }
    const t = (n.textContent || '').trim().replace(/\s+/g, ' ');
    if (t.length === 0 || t.length > 180 || seen.has(t)) continue;
    seen.add(t);
    out.push(t);
  }
  return out;
}

function getPrevElementSiblings(el: Element, limit: number): Element[] {
  const parent = el.parentElement;
  if (!parent) return [];
  const kids = Array.from(parent.children);
  const idx = kids.indexOf(el);
  if (idx <= 0) return [];
  const out: Element[] = [];
  for (let i = idx - 1; i >= 0 && out.length < limit; i--) {
    out.push(kids[i]);
  }
  return out;
}

function getNextElementSiblings(el: Element, limit: number): Element[] {
  const parent = el.parentElement;
  if (!parent) return [];
  const kids = Array.from(parent.children);
  const idx = kids.indexOf(el);
  if (idx < 0 || idx >= kids.length - 1) return [];
  const out: Element[] = [];
  for (let i = idx + 1; i < kids.length && out.length < limit; i++) {
    out.push(kids[i]);
  }
  return out;
}

function getNearbyContextText(el: HTMLElement, groupContainer?: HTMLElement | null): string {
  const anchor = groupContainer || el;
  const form = anchor.closest('form');
  const snippets: string[] = [];
  const seen = new Set<string>();
  const pushSnippet = (raw: string | null | undefined) => {
    const t = (raw || '').trim().replace(/\s+/g, ' ');
    if (t.length === 0 || t.length > 180 || seen.has(t)) return;
    seen.add(t);
    snippets.push(t);
  };

  if (form) {
    for (const s of collectShortTextBlocks(form, 24)) pushSnippet(s);

    // Real-world login cards commonly place heading/instruction text immediately BEFORE <form>,
    // or hint paragraphs immediately AFTER </form> (e.g. Gitee "一条包含验证码的信息已发送至你的邮箱...").
    // Use parent.children indexing (immune to HTMLFormElement named-control DOM clobbering!).
    if (
      form.parentElement &&
      form.parentElement !== document.body &&
      form.parentElement !== document.documentElement
    ) {
      for (const prev of getPrevElementSiblings(form, 5)) {
        if (prev.tagName === 'FORM' || prev.querySelector('form')) {
          break;
        }
        if (!prev.querySelector('input')) {
          pushSnippet(prev.textContent);
        }
      }

      // Collect non-heading trailing hints AFTER </form>, ONLY if no subsequent <form> sibling exists
      // (preserves strict cross-form isolation so trailing headings belonging to a later <form> never bleed!).
      const trailingCandidates: string[] = [];
      let hitAnotherForm = false;
      for (const next of getNextElementSiblings(form, 5)) {
        if (next.tagName === 'FORM' || next.querySelector('form')) {
          hitAnotherForm = true;
          break;
        }
        if (next.querySelector('input')) break;
        if (!/^H[1-6]$/.test(next.tagName)) {
          const t = (next.textContent || '').trim().replace(/\s+/g, ' ');
          if (t.length > 0 && t.length <= 180) {
            trailingCandidates.push(t);
          }
        }
      }
      if (!hitAnotherForm) {
        for (const t of trailingCandidates) pushSnippet(t);
      }
    }
    return snippets.join(' ');
  }

  // Form-less SPA cards (e.g. Gitee / Vue / React verification views):
  // Radiate OUTWARD from `anchor` (the 6-box group wrapper) checking BOTH preceding AND following
  // siblings at each ancestor level (1..4) so top-of-<main> navbar links can NEVER crowd out nearby hints!
  let cur: HTMLElement | null = anchor;
  for (let depth = 0; depth < 4 && cur; depth++) {
    if (cur === document.body || cur === document.documentElement) break;

    for (const prev of getPrevElementSiblings(cur, 5)) {
      if (prev.tagName === 'FORM' || prev.querySelector('form, input')) break;
      pushSnippet(prev.textContent);
      for (const s of collectShortTextBlocks(prev as HTMLElement, 6)) pushSnippet(s);
    }

    for (const next of getNextElementSiblings(cur, 5)) {
      if (next.tagName === 'FORM' || next.querySelector('form, input')) break;
      pushSnippet(next.textContent);
      for (const s of collectShortTextBlocks(next as HTMLElement, 6)) pushSnippet(s);
    }

    const parent: HTMLElement | null = cur.parentElement;
    if (!parent || parent === document.body || parent === document.documentElement || parent.querySelector('form')) {
      break;
    }
    cur = parent;
  }

  return snippets.join(' ');
}

function hasAnyKeyword(text: string, list: string[]): boolean {
  for (const kw of list) {
    if (containsKeywordSafe(text, kw)) return true;
  }
  return false;
}

function isHorizontallyAlignedRow(elements: HTMLElement[]): boolean {
  if (elements.length < 4) return false;
  const rects = elements.map((e) => e.getBoundingClientRect());
  const baseTop = rects[0].top;
  return rects.every((r) => Math.abs(r.top - baseTop) <= 24);
}

function isStrictSingleCharOtpCell(el: HTMLInputElement): boolean {
  const type = (el.getAttribute('type') || 'text').toLowerCase();
  if (type !== 'text' && type !== 'tel' && type !== 'number' && type !== 'password') {
    return false;
  }
  const ml = el.maxLength;
  if (ml === 1) return true;
  if (ml > 1 && ml <= 4) {
    // Reject 4-digit credit card segments.
    return false;
  }
  const rect = el.getBoundingClientRect();
  const inputMode = (el.getAttribute('inputmode') || '').toLowerCase();
  return (
    rect.width > 0 &&
    rect.width <= 64 &&
    (inputMode === 'numeric' || inputMode === 'decimal' || type === 'tel' || type === 'number')
  );
}

/**
 * Matches plain square `<input type="text">` OTP boxes (e.g. Gitee, Ant Design, Vue custom 6-box widgets)
 * that omit both `maxlength="1"` and `inputmode="numeric"`.
 * Precision invariant: callers MUST pair this with strong OTP context semantics!
 */
function isSquareOtpCell(el: HTMLInputElement): boolean {
  const type = (el.getAttribute('type') || 'text').toLowerCase();
  if (type !== 'text' && type !== 'tel' && type !== 'number' && type !== 'password') {
    return false;
  }
  const ml = el.maxLength;
  if (ml > 1 && ml <= 4) {
    // Reject 2-4 char date/credit-card segments.
    return false;
  }
  const rect = el.getBoundingClientRect();
  if (rect.width < 24 || rect.width > 88 || rect.height < 24 || rect.height > 88) {
    return false;
  }
  const ratio = rect.width / rect.height;
  return ratio >= 0.55 && ratio <= 1.85;
}

function findSegmentedContainer(
  el: HTMLInputElement,
  anchorForm: HTMLFormElement | null,
  predicate: (inp: HTMLInputElement) => boolean
): HTMLElement | null {
  let cur: HTMLElement | null = el.parentElement;
  for (let depth = 0; depth < 4 && cur; depth++) {
    const cells = Array.from(cur.querySelectorAll<HTMLInputElement>('input')).filter(
      (inp) => predicate(inp) && (inp.form || null) === anchorForm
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
 * Finds a visible wrapper rendering 4..8 square visual slot elements (`<div>`/`<span>`/`<li>`/`<label>`)
 * around a transparent, clipped, 0px, or offscreen single `<input>` (Shadcn `input-otp`, Gitee, Vue, Alipay).
 * Allows each visual slot to contain decorative inner nodes (such as a blinking caret `<div>`/`<span>`).
 */
function findVisualSlotContainer(el: HTMLInputElement): HTMLElement | null {
  let cur: HTMLElement | null = el.parentElement;
  for (let depth = 0; depth < 4 && cur; depth++) {
    if (cur === document.body || cur === document.documentElement) break;
    if (!isElementRectVisible(cur)) {
      cur = cur.parentElement;
      continue;
    }
    const rawBoxes = Array.from(cur.querySelectorAll<HTMLElement>('div, span, li, label')).filter((node) => {
      if (node === el || node.contains(el)) return false;
      if (node.querySelector('input, form')) return false;
      if (!isElementRectVisible(node)) return false;
      const r = node.getBoundingClientRect();
      if (r.width < 24 || r.width > 96 || r.height < 24 || r.height > 96) return false;
      const ratio = r.width / r.height;
      return ratio >= 0.45 && ratio <= 2.0;
    });

    // Deduplicate nested box wrappers: keep outermost square slots that don't contain another matched square slot.
    const visualBoxes = rawBoxes.filter(
      (node) => !rawBoxes.some((other) => other !== node && node.contains(other))
    );

    if (visualBoxes.length >= 4 && visualBoxes.length <= 8 && isHorizontallyAlignedRow(visualBoxes)) {
      // Return the tightest common row container holding all visual boxes so trigger pill anchors right beside box N!
      const firstParent = visualBoxes[0].parentElement;
      if (
        firstParent &&
        visualBoxes.every((b) => firstParent.contains(b)) &&
        isElementRectVisible(firstParent)
      ) {
        return firstParent;
      }
      return cur;
    }
    cur = cur.parentElement;
  }
  return null;
}

/**
 * Detects a transparent/overlaid/offscreen single `<input>` paired with 4..8 visual box elements
 * (Shadcn `input-otp`, Gitee, Vue, Alipay pattern).
 */
export function detectOverlaySingleOTP(el: HTMLInputElement): OTPTarget | null {
  if (!isOverlayInputEditable(el)) return null;
  const ac = (el.getAttribute('autocomplete') || '').trim().toLowerCase();
  if (EXCLUDED_AUTOCOMPLETE.has(ac)) return null;

  const slotContainer = findVisualSlotContainer(el);
  const style = window.getComputedStyle(el);
  const rect = el.getBoundingClientRect();
  const isVisuallyHiddenOverlay =
    (style.opacity !== '' && Number.parseFloat(style.opacity) < 0.05) ||
    rect.width < 12 ||
    rect.height < 12 ||
    rect.right < 0 ||
    rect.bottom < 0 ||
    style.color === 'transparent' ||
    (style.clip && style.clip !== 'auto') ||
    (style.clipPath && style.clipPath !== 'none');

  let anchorEl: HTMLElement | null = slotContainer;
  if (!anchorEl) {
    // Fallback ONLY when the transparent/tiny input is actively focused and explicitly OTP-labeled.
    if (
      isVisuallyHiddenOverlay &&
      document.activeElement === el &&
      el.parentElement &&
      isElementRectVisible(el.parentElement)
    ) {
      const pr = el.parentElement.getBoundingClientRect();
      if (pr.height <= 160 && pr.width <= 680) {
        anchorEl = el.parentElement;
      }
    }
  }
  if (!anchorEl) return null;

  if (!isVisuallyHiddenOverlay && !slotContainer) return null;

  const type = (el.getAttribute('type') || 'text').toLowerCase();
  const fieldText = getFieldSignalsText(el);
  const nearbyText = getNearbyContextText(anchorEl, anchorEl);
  const combined = `${fieldText} ${nearbyText}`;
  const hasStrongFieldKw = hasAnyKeyword(fieldText, STRONG_OTP_KEYWORDS);
  const hasStrongCombinedKw =
    ac === 'one-time-code' ||
    hasStrongFieldKw ||
    hasAnyKeyword(combined, STRONG_OTP_KEYWORDS) ||
    (Boolean(slotContainer) && hasAnyKeyword(combined, BOX_GROUP_OTP_KEYWORDS));

  if (type === 'password') {
    const isPasswordLabeled =
      containsKeywordSafe(fieldText, 'password') ||
      containsKeywordSafe(fieldText, 'passphrase') ||
      (fieldText.includes('密码') && !fieldText.includes('动态密码') && !fieldText.includes('一次性密码'));
    if (ac !== 'one-time-code' && (!hasStrongFieldKw || isPasswordLabeled)) {
      return null;
    }
  }

  if (isSecretOrConfigField(fieldText, nearbyText, hasStrongFieldKw)) {
    return null;
  }

  if (hasAnyKeyword(fieldText, NEGATIVE_KEYWORDS) && ac !== 'one-time-code') {
    return null;
  }

  const pageLoginCue =
    Boolean(slotContainer) &&
    hasAnyKeyword(document.title || '', [...STRONG_OTP_KEYWORDS, ...BOX_GROUP_OTP_KEYWORDS, '登录', '验证', 'login', 'verify', 'auth']);

  if (!hasStrongCombinedKw && !pageLoginCue) return null;
  if (hasAnyKeyword(nearbyText, CONTEXT_NEGATIVE_KEYWORDS) && ac !== 'one-time-code' && !hasStrongFieldKw) {
    return null;
  }

  return {
    kind: 'single',
    primary: el,
    inputs: [el],
    anchorElement: anchorEl,
    isOverlayInput: true,
    form: el.form || null,
    score: ac === 'one-time-code' ? 118 : hasStrongCombinedKw ? 104 : 86,
    autoFillEligible: hasStrongCombinedKw,
  };
}

/**
 * Detects a segmented multi-box OTP group (4 to 8 adjacent narrow/maxlength=1 or plain square inputs,
 * including sequential-unlock boxes where boxes 2..N start disabled/readOnly) belonging to the SAME form.
 * Rejects credit card 4x4 groups, cross-form groupings, and date triples.
 * Zero-confirm `autoFillEligible` requires explicit OTP semantics.
 */
export function detectSegmentedGroup(anchor: HTMLInputElement): OTPTarget | null {
  if (!isInputVisibleBoxIgnoringReadonly(anchor)) return null;
  const anchorForm = anchor.form || null;

  // Pass 1: Classic strict single-char cells (all editable).
  if (isInputVisibleAndEditable(anchor) && isStrictSingleCharOtpCell(anchor)) {
    const container = findSegmentedContainer(
      anchor,
      anchorForm,
      (inp) => isInputVisibleAndEditable(inp) && isStrictSingleCharOtpCell(inp)
    );
    if (container) {
      const candidates = Array.from(container.querySelectorAll<HTMLInputElement>('input')).filter(
        (inp) =>
          isInputVisibleAndEditable(inp) &&
          isStrictSingleCharOtpCell(inp) &&
          (inp.form || null) === anchorForm
      );
      if (candidates.length >= 4 && candidates.length <= 8 && candidates.includes(anchor)) {
        const res = finalizeSegmentedGroup(candidates, anchor, container, anchorForm, false, false);
        if (res) return res;
      }
    }
  }

  // Pass 2: Plain square `<input type="text">` boxes (e.g. Gitee / Vue / Ant Design without maxlength=1)
  // AND sequential-unlock boxes (box 0 editable, boxes 1..N-1 initially disabled/readOnly).
  if (isStrictSingleCharOtpCell(anchor) || isSquareOtpCell(anchor)) {
    const container = findSegmentedContainer(
      anchor,
      anchorForm,
      (inp) => isInputVisibleBoxIgnoringReadonly(inp) && (isStrictSingleCharOtpCell(inp) || isSquareOtpCell(inp))
    );
    if (container) {
      const candidates = Array.from(container.querySelectorAll<HTMLInputElement>('input')).filter(
        (inp) =>
          isInputVisibleBoxIgnoringReadonly(inp) &&
          (isStrictSingleCharOtpCell(inp) || isSquareOtpCell(inp)) &&
          (inp.form || null) === anchorForm
      );
      if (
        candidates.length >= 4 &&
        candidates.length <= 8 &&
        candidates.includes(anchor) &&
        isInputVisibleAndEditable(candidates[0]) &&
        isHorizontallyAlignedRow(candidates)
      ) {
        const sequentialUnlock = candidates.slice(1).some((c) => c.disabled || c.readOnly);
        return finalizeSegmentedGroup(candidates, anchor, container, anchorForm, true, sequentialUnlock);
      }
    }
  }

  return null;
}

function finalizeSegmentedGroup(
  candidates: HTMLInputElement[],
  anchor: HTMLInputElement,
  groupContainer: HTMLElement,
  anchorForm: HTMLFormElement | null,
  requireStrongSemantics: boolean,
  sequentialUnlock: boolean
): OTPTarget | null {
  for (const c of candidates) {
    const ac = (c.getAttribute('autocomplete') || '').trim().toLowerCase();
    if (EXCLUDED_AUTOCOMPLETE.has(ac)) return null;
  }

  const fieldsSignals = candidates.map((c) => getFieldSignalsText(c)).join(' ');
  const nearbySignals = getNearbyContextText(anchor, groupContainer);
  const combinedSignals = `${fieldsSignals} ${nearbySignals}`;
  const hasOneTimeAC = candidates.some(
    (c) => (c.getAttribute('autocomplete') || '').trim().toLowerCase() === 'one-time-code'
  );
  const hasStrongSemantics = hasOneTimeAC || hasAnyKeyword(combinedSignals, STRONG_OTP_KEYWORDS);
  const hasBoxGroupSemantics = hasStrongSemantics || hasAnyKeyword(combinedSignals, BOX_GROUP_OTP_KEYWORDS);
  const hasPageLoginCue = hasAnyKeyword(document.title || '', [
    ...STRONG_OTP_KEYWORDS,
    ...BOX_GROUP_OTP_KEYWORDS,
    '登录',
    '验证',
    'login',
    'verify',
    'auth',
  ]);

  if (
    (hasAnyKeyword(fieldsSignals, NEGATIVE_KEYWORDS) || hasAnyKeyword(nearbySignals, CONTEXT_NEGATIVE_KEYWORDS)) &&
    !hasStrongSemantics
  ) {
    return null;
  }

  if (requireStrongSemantics && !hasBoxGroupSemantics) {
    // Allow manual-only dropdown pill on 4..8 uniform square boxes on a login/verification page,
    // while strictly blocking silent zero-confirm and rejecting unrelated config/matrix pages!
    if (!hasPageLoginCue) {
      return null;
    }
    return {
      kind: 'segmented',
      primary: candidates[0],
      inputs: candidates,
      form: anchorForm,
      score: 85,
      autoFillEligible: false,
      sequentialUnlock: sequentialUnlock || undefined,
    };
  }

  let score = 80;
  if (hasOneTimeAC) {
    score = 120;
  } else if (hasBoxGroupSemantics) {
    score = 105;
  }

  return {
    kind: 'segmented',
    primary: candidates[0],
    inputs: candidates,
    form: anchorForm,
    score,
    autoFillEligible: hasBoxGroupSemantics,
    sequentialUnlock: sequentialUnlock || undefined,
  };
}

/**
 * Scores a single input element as a candidate OTP field.
 * Returns null if excluded or below precision threshold.
 */
export function detectOTPTargetForElement(el: HTMLInputElement): OTPTarget | null {
  if (isSelfConsoleDocument(el?.ownerDocument)) return null;

  // 1. Check transparent/overlaid single `<input>` over visual boxes first (handles opacity:0 / 1x1 inputs!).
  const overlayTarget = detectOverlaySingleOTP(el);
  if (overlayTarget) return overlayTarget;

  // 2. Check segmented multi-box group (strict single-char, plain square boxes, and sequential-unlock).
  const seg = detectSegmentedGroup(el);
  if (seg) return seg;

  if (!isInputVisibleAndEditable(el)) return null;

  const ac = (el.getAttribute('autocomplete') || '').trim().toLowerCase();
  if (EXCLUDED_AUTOCOMPLETE.has(ac)) return null;

  const type = (el.getAttribute('type') || 'text').toLowerCase();
  if (type === 'number' && ac !== 'one-time-code' && isNonOtpNumericRangeInput(el)) {
    return null;
  }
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

  // Reject API-key / secret / env-var fields even when sites abuse autocomplete="one-time-code"
  // as an anti-password-manager autofill hack (e.g. "添加密钥" / "Add Secret" dialogs).
  if (!hasStrongFieldKw && hasAnyKeyword(fieldText, SECRET_OR_CONFIG_NEGATIVE_KEYWORDS)) {
    return null;
  }
  if (ac === 'one-time-code' && !hasStrongFieldKw) {
    const nearbyForSecretCheck = getNearbyContextText(el);
    if (isSecretOrConfigField(fieldText, nearbyForSecretCheck, false)) {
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
      if (hasAnyKeyword(nearby, STRONG_OTP_KEYWORDS) && !hasAnyKeyword(nearby, CONTEXT_NEGATIVE_KEYWORDS)) {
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

function collectAllInputsDeep(root: Document | ShadowRoot | Element, depth = 0, out: HTMLInputElement[] = []): HTMLInputElement[] {
  if (depth > 8) return out;
  const elements = root.querySelectorAll('*');
  for (const el of Array.from(elements)) {
    if (el instanceof HTMLInputElement) {
      out.push(el);
    }
    if (el.shadowRoot) {
      collectAllInputsDeep(el.shadowRoot, depth + 1, out);
    }
  }
  return out;
}

/**
 * Scans the current document (including open Shadow DOMs) for all unique visible OTP targets sorted by confidence score.
 */
export function findOTPTargetsInDocument(doc: Document = document): OTPTarget[] {
  if (isSelfConsoleDocument(doc)) return [];
  const inputs = collectAllInputsDeep(doc);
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

/**
 * Walks `document.activeElement` through open Shadow DOMs to locate the truly focused editable element
 * for universal manual fallback (context menu / Alt+Shift+O / Popup "填入当前页").
 */
export function findDeepActiveEditable(doc: Document = document): HTMLElement | null {
  let cur: Element | null = doc.activeElement;
  let guard = 0;
  while (cur && guard++ < 12) {
    if (cur.shadowRoot && cur.shadowRoot.activeElement) {
      cur = cur.shadowRoot.activeElement;
      continue;
    }
    break;
  }
  if (!cur || !(cur instanceof HTMLElement)) return null;
  if (cur instanceof HTMLInputElement) {
    const type = (cur.getAttribute('type') || 'text').toLowerCase();
    if (EXCLUDED_INPUT_TYPES.has(type) || cur.disabled || cur.readOnly) return null;
    return cur;
  }
  if (cur instanceof HTMLTextAreaElement) {
    return !cur.disabled && !cur.readOnly ? cur : null;
  }
  if (cur.isContentEditable) {
    return cur;
  }
  return null;
}

export function getTargetBoundingRect(target: OTPTarget): DOMRect {
  if (target.anchorElement && target.anchorElement.isConnected) {
    return target.anchorElement.getBoundingClientRect();
  }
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
  if (target.inputs.length === 0) return false;
  if (target.isOverlayInput) {
    return (
      isOverlayInputEditable(target.primary) &&
      Boolean(target.anchorElement && isElementRectVisible(target.anchorElement))
    );
  }
  if (target.sequentialUnlock) {
    return (
      isInputVisibleAndEditable(target.inputs[0]) &&
      target.inputs.slice(1).every((inp) => isInputVisibleBoxIgnoringReadonly(inp))
    );
  }
  return target.inputs.every((inp) => isInputVisibleAndEditable(inp));
}
