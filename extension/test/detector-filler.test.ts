import { beforeEach, describe, expect, it, vi } from 'vitest';
import {
  containsKeywordSafe,
  detectOTPTargetForElement,
  findDeepActiveEditable,
  findOTPTargetsInDocument,
  getTargetBoundingRect,
} from '../src/content/detector';
import {
  attemptSafeAutoSubmit,
  canTargetFitCodeLength,
  createFormSubmitWatcher,
  fillActiveEditableFallback,
  fillActiveEditableFallbackAsync,
  fillOTPTarget,
  fillOTPTargetAsync,
  findSafeSubmitButton,
} from '../src/content/filler';
import { detectRightEdgeObstacleLeft } from '../src/content/overlay';

function mockRect(el: HTMLElement, width = 220, height = 38, left = 20, top = 20): void {
  Object.defineProperty(el, 'getBoundingClientRect', {
    configurable: true,
    value: () => new DOMRect(left, top, width, height),
  });
}

describe('OTP detector & filler', () => {
  beforeEach(() => {
    document.body.innerHTML = '';
  });

  it('enforces ASCII word boundaries on short keywords (footprint != otp)', () => {
    expect(containsKeywordSafe('carbon footprint input', 'otp')).toBe(false);
    expect(containsKeywordSafe('enter otp code', 'otp')).toBe(true);
    expect(containsKeywordSafe('请输入短信验证码', '验证码')).toBe(true);
  });

  it('detects single-box autocomplete="one-time-code" and rejects negative traps', () => {
    document.body.innerHTML = `
      <form method="post">
        <label for="search">Search</label><input id="search" type="search" />
        <label for="pw">Password</label><input id="pw" type="password" name="password" />
        <label for="phone">手机号</label><input id="phone" type="tel" autocomplete="tel" />
        <label for="cap">图形验证码</label><input id="cap" type="text" placeholder="请输入图形验证码" />
        <label for="fp">Carbon footprint</label><input id="fp" type="text" name="footprint" />
        <label for="otp">Verification code</label><input id="otp" type="text" autocomplete="one-time-code" />
      </form>
    `;
    document.querySelectorAll<HTMLElement>('input').forEach((el) => mockRect(el));

    const targets = findOTPTargetsInDocument(document);
    expect(targets.length).toBe(1);
    expect(targets[0].kind).toBe('single');
    expect(targets[0].primary.id).toBe('otp');
  });

  it('detects and fills 6-box segmented OTP inputs and verifies DOM readback', () => {
    document.body.innerHTML = `
      <form method="post" action="/verify">
        <p>Enter your 6-digit verification code</p>
        <div class="otp-group">
          <input type="text" maxlength="1" inputmode="numeric" />
          <input type="text" maxlength="1" inputmode="numeric" />
          <input type="text" maxlength="1" inputmode="numeric" />
          <input type="text" maxlength="1" inputmode="numeric" />
          <input type="text" maxlength="1" inputmode="numeric" />
          <input type="text" maxlength="1" inputmode="numeric" />
        </div>
        <button type="button">重新发送</button>
        <button type="submit" id="verify-btn">确认验证</button>
      </form>
    `;
    const inputs = Array.from(document.querySelectorAll<HTMLInputElement>('input'));
    inputs.forEach((inp) => mockRect(inp, 42, 46));
    document.querySelectorAll<HTMLElement>('button').forEach((b) => mockRect(b, 100, 36));

    const target = detectOTPTargetForElement(inputs[0]);
    expect(target).not.toBeNull();
    expect(target?.kind).toBe('segmented');
    expect(target?.inputs.length).toBe(6);

    const inputSpy = vi.fn();
    inputs.forEach((inp) => inp.addEventListener('input', inputSpy));

    const res = fillOTPTarget(target!, '482910');
    expect(res.ok).toBe(true);
    expect(res.readback).toBe('482910');
    expect(inputs.map((i) => i.value).join('')).toBe('482910');
    expect(inputSpy).toHaveBeenCalledTimes(6);

    const submitBtn = findSafeSubmitButton(target!);
    expect(submitBtn?.id).toBe('verify-btn');
  });

  it('respects canceled beforeinput and reports readback failure honestly', () => {
    document.body.innerHTML = `<input id="otp" type="text" autocomplete="one-time-code" />`;
    const inp = document.getElementById('otp') as HTMLInputElement;
    mockRect(inp);
    inp.addEventListener('beforeinput', (e) => e.preventDefault());

    const target = detectOTPTargetForElement(inp)!;
    const res = fillOTPTarget(target, '123456');
    expect(res.ok).toBe(false);
    expect(res.reason).toBe('beforeinput_canceled');
    expect(inp.value).toBe('');
  });

  it('blocks auto-submit on default GET, formmethod=get override, dialog, form-less, cross-form, and incomplete required forms', () => {
    // 1. Default GET form (omitted BOTH method AND action -> HTML defaults to GET!)
    document.body.innerHTML = `
      <form>
        <input id="otp-default-get" type="text" autocomplete="one-time-code" value="123456" />
        <button type="submit">Verify</button>
      </form>
    `;
    document.querySelectorAll<HTMLElement>('input, button').forEach((el) => mockRect(el, 120, 36));
    expect(findSafeSubmitButton(detectOTPTargetForElement(document.getElementById('otp-default-get') as HTMLInputElement)!)).toBeNull();

    // 2. POST form overridden by button formmethod="get" -> MUST NOT click!
    document.body.innerHTML = `
      <form method="post" action="/verify">
        <input id="otp-override" type="text" autocomplete="one-time-code" value="123456" />
        <button type="submit" formmethod="get">Verify</button>
      </form>
    `;
    document.querySelectorAll<HTMLElement>('input, button').forEach((el) => mockRect(el, 120, 36));
    expect(findSafeSubmitButton(detectOTPTargetForElement(document.getElementById('otp-override') as HTMLInputElement)!)).toBeNull();

    // 3. method="dialog" -> MUST NOT click!
    document.body.innerHTML = `
      <form method="dialog">
        <input id="otp-dialog" type="text" autocomplete="one-time-code" value="123456" />
        <button type="submit">Confirm</button>
      </form>
    `;
    document.querySelectorAll<HTMLElement>('input, button').forEach((el) => mockRect(el, 120, 36));
    expect(findSafeSubmitButton(detectOTPTargetForElement(document.getElementById('otp-dialog') as HTMLInputElement)!)).toBeNull();

    // 4. Form-less input + button outside any <form> -> MUST NOT click!
    document.body.innerHTML = `
      <div>
        <input id="otp-noform" type="text" autocomplete="one-time-code" value="123456" />
        <button type="button">确认验证</button>
      </div>
    `;
    document.querySelectorAll<HTMLElement>('input, button').forEach((el) => mockRect(el, 120, 36));
    expect(findSafeSubmitButton(detectOTPTargetForElement(document.getElementById('otp-noform') as HTMLInputElement)!)).toBeNull();

    // 5. Button pointing to a different form via form="other" -> MUST NOT click!
    document.body.innerHTML = `
      <form id="other" method="post"></form>
      <form id="mine" method="post">
        <input id="otp-xform" type="text" autocomplete="one-time-code" value="123456" />
        <button type="submit" form="other">Verify</button>
      </form>
    `;
    document.querySelectorAll<HTMLElement>('input, button').forEach((el) => mockRect(el, 120, 36));
    expect(findSafeSubmitButton(detectOTPTargetForElement(document.getElementById('otp-xform') as HTMLInputElement)!)).toBeNull();

    // 6. POST form with an empty required password field -> MUST NOT auto-submit!
    document.body.innerHTML = `
      <form method="post" action="/register">
        <input id="reg-pw" type="password" name="password" required />
        <input id="otp-post" type="text" autocomplete="one-time-code" value="123456" />
        <button type="submit">完成注册</button>
      </form>
    `;
    document.querySelectorAll<HTMLElement>('input, button').forEach((el) => mockRect(el, 160, 36));
    expect(findSafeSubmitButton(detectOTPTargetForElement(document.getElementById('otp-post') as HTMLInputElement)!)).toBeNull();

    // 7. POST form with explicit empty formmethod="" -> HTML spec treats empty formmethod as GET -> MUST NOT click!
    document.body.innerHTML = `
      <form method="post" action="/verify">
        <input id="otp-empty-fm" type="text" autocomplete="one-time-code" value="123456" />
        <button type="submit" formmethod="">Verify</button>
      </form>
    `;
    document.querySelectorAll<HTMLElement>('input, button').forEach((el) => mockRect(el, 120, 36));
    expect(findSafeSubmitButton(detectOTPTargetForElement(document.getElementById('otp-empty-fm') as HTMLInputElement)!)).toBeNull();

    // 8. Whitespace-padded method=" post " -> HTML spec treats as invalid (defaults to GET) -> MUST NOT click!
    document.body.innerHTML = `
      <form method=" post " action="/verify">
        <input id="otp-ws-method" type="text" autocomplete="one-time-code" value="123456" />
        <button type="submit">Verify</button>
      </form>
    `;
    document.querySelectorAll<HTMLElement>('input, button').forEach((el) => mockRect(el, 120, 36));
    expect(findSafeSubmitButton(detectOTPTargetForElement(document.getElementById('otp-ws-method') as HTMLInputElement)!)).toBeNull();
  });

  it('does not borrow OTP semantics from a trailing sibling heading belonging to a different form', () => {
    document.body.innerHTML = `
      <div class="wrapper">
        <form id="serial-form" method="post">
          <div class="boxes">
            <input type="text" maxlength="1" inputmode="numeric" />
            <input type="text" maxlength="1" inputmode="numeric" />
            <input type="text" maxlength="1" inputmode="numeric" />
            <input type="text" maxlength="1" inputmode="numeric" />
          </div>
        </form>
        <h2>请输入验证码</h2>
        <form id="real-otp-form" method="post">
          <input type="text" autocomplete="one-time-code" />
        </form>
      </div>
    `;
    document.querySelectorAll<HTMLElement>('input').forEach((el) => mockRect(el, 42, 46));
    const serialFirst = document.querySelector('#serial-form input') as HTMLInputElement;
    const serialTarget = detectOTPTargetForElement(serialFirst);
    expect(serialTarget).not.toBeNull();
    expect(serialTarget?.autoFillEligible).toBe(false);
  });

  it('aborts auto-submit when an SPA transiently sets aria-busy/disabled during fill and clears it before delay ends', async () => {
    document.body.innerHTML = `
      <form id="transient-spa" method="post" action="/verify">
        <p>Enter verification code</p>
        <div class="boxes">
          <input type="text" maxlength="1" inputmode="numeric" />
          <input type="text" maxlength="1" inputmode="numeric" />
          <input type="text" maxlength="1" inputmode="numeric" />
          <input type="text" maxlength="1" inputmode="numeric" />
        </div>
        <button id="t-btn" type="submit">Verify</button>
      </form>
    `;
    const form = document.getElementById('transient-spa') as HTMLFormElement;
    const btn = document.getElementById('t-btn') as HTMLButtonElement;
    const boxes = Array.from(document.querySelectorAll<HTMLInputElement>('.boxes input'));
    boxes.forEach((b) => mockRect(b, 42, 46));
    mockRect(btn, 100, 36);

    // Emulate an SPA that does fetch() on 4th digit without native submit event,
    // toggling aria-busy="true" briefly and clearing it before the 30ms auto-submit delay finishes!
    boxes[3].addEventListener('input', () => {
      btn.setAttribute('aria-busy', 'true');
      setTimeout(() => btn.removeAttribute('aria-busy'), 5);
    });

    const target = detectOTPTargetForElement(boxes[0])!;
    const watcher = createFormSubmitWatcher(form);
    try {
      const fillRes = fillOTPTarget(target, '4829');
      expect(fillRes.ok).toBe(true);
      const clickedExtra = await attemptSafeAutoSubmit(target, '4829', watcher, undefined, 30);
      expect(clickedExtra).toBe(false);
    } finally {
      watcher.dispose();
    }
  });

  it('rejects length mismatches across 4/6/8-box segmented & single-box inputs without truncating', () => {
    document.body.innerHTML = `
      <form method="post">
        <p>Enter verification code</p>
        <div class="g4">
          <input type="text" maxlength="1" inputmode="numeric" />
          <input type="text" maxlength="1" inputmode="numeric" />
          <input type="text" maxlength="1" inputmode="numeric" />
          <input type="text" maxlength="1" inputmode="numeric" />
        </div>
      </form>
    `;
    const boxes4 = Array.from(document.querySelectorAll<HTMLInputElement>('.g4 input'));
    boxes4.forEach((b) => mockRect(b, 42, 46));
    const target4 = detectOTPTargetForElement(boxes4[0])!;
    expect(target4.kind).toBe('segmented');
    expect(target4.inputs.length).toBe(4);

    // 6-digit and 8-digit codes MUST be rejected on 4-box input without filling any box!
    expect(canTargetFitCodeLength(target4, 6)).toBe(false);
    expect(canTargetFitCodeLength(target4, 8)).toBe(false);
    const bad6 = fillOTPTarget(target4, '482910');
    expect(bad6.ok).toBe(false);
    expect(bad6.reason).toBe('length_mismatch');
    expect(boxes4.map((b) => b.value).join('')).toBe('');

    // Exact 4-digit code succeeds cleanly.
    const ok4 = fillOTPTarget(target4, '4829');
    expect(ok4.ok).toBe(true);
    expect(ok4.readback).toBe('4829');

    // Single-box with maxlength=4 rejects 6-digit code without truncation.
    document.body.innerHTML = `<input id="s4" type="text" autocomplete="one-time-code" maxlength="4" />`;
    const s4 = document.getElementById('s4') as HTMLInputElement;
    mockRect(s4);
    const tS4 = detectOTPTargetForElement(s4)!;
    expect(canTargetFitCodeLength(tS4, 6)).toBe(false);
    expect(fillOTPTarget(tS4, '482910').ok).toBe(false);
    expect(s4.value).toBe('');
  });

  it('requires explicit OTP semantics and same-form ownership for autoFillEligible segmented groups', () => {
    // 1. Plain 6 narrow numeric inputs with NO OTP context -> autoFillEligible MUST be false!
    document.body.innerHTML = `
      <form method="post">
        <p>Enter serial digits</p>
        <div class="plain-num">
          <input type="text" maxlength="1" inputmode="numeric" />
          <input type="text" maxlength="1" inputmode="numeric" />
          <input type="text" maxlength="1" inputmode="numeric" />
          <input type="text" maxlength="1" inputmode="numeric" />
          <input type="text" maxlength="1" inputmode="numeric" />
          <input type="text" maxlength="1" inputmode="numeric" />
        </div>
      </form>
    `;
    const plain = Array.from(document.querySelectorAll<HTMLInputElement>('input'));
    plain.forEach((b) => mockRect(b, 42, 46));
    const plainTarget = detectOTPTargetForElement(plain[0]);
    expect(plainTarget).not.toBeNull();
    expect(plainTarget?.autoFillEligible).toBe(false);

    // 2. Cross-form 3 + 3 boxes inside a shared wrapper MUST NOT merge into one 6-box group!
    document.body.innerHTML = `
      <div class="shared">
        <form id="f1" method="post">
          <input type="text" maxlength="1" inputmode="numeric" />
          <input type="text" maxlength="1" inputmode="numeric" />
          <input type="text" maxlength="1" inputmode="numeric" />
        </form>
        <form id="f2" method="post">
          <input type="text" maxlength="1" inputmode="numeric" />
          <input type="text" maxlength="1" inputmode="numeric" />
          <input type="text" maxlength="1" inputmode="numeric" />
        </form>
      </div>
    `;
    const xf = Array.from(document.querySelectorAll<HTMLInputElement>('input'));
    xf.forEach((b) => mockRect(b, 42, 46));
    expect(detectOTPTargetForElement(xf[0])).toBeNull();
  });

  it('does not double-submit when an SPA auto-submits immediately on the final OTP digit', async () => {
    document.body.innerHTML = `
      <form id="spa-form" method="post" action="/verify">
        <p>Enter verification code</p>
        <div class="boxes">
          <input type="text" maxlength="1" inputmode="numeric" />
          <input type="text" maxlength="1" inputmode="numeric" />
          <input type="text" maxlength="1" inputmode="numeric" />
          <input type="text" maxlength="1" inputmode="numeric" />
        </div>
        <button type="submit">Verify</button>
      </form>
    `;
    const form = document.getElementById('spa-form') as HTMLFormElement;
    const boxes = Array.from(document.querySelectorAll<HTMLInputElement>('.boxes input'));
    boxes.forEach((b) => mockRect(b, 42, 46));
    document.querySelectorAll<HTMLElement>('button').forEach((b) => mockRect(b, 100, 36));

    let submitCount = 0;
    form.addEventListener('submit', (e) => {
      e.preventDefault();
      submitCount++;
    });

    // Emulate an SPA that auto-submits as soon as the 4th digit enters WITHOUT clearing boxes or disabling button!
    boxes[3].addEventListener('input', () => {
      if (boxes.every((b) => b.value.length === 1)) {
        form.dispatchEvent(new Event('submit', { bubbles: true, cancelable: true }));
      }
    });

    const target = detectOTPTargetForElement(boxes[0])!;
    const watcher = createFormSubmitWatcher(form);
    try {
      const fillRes = fillOTPTarget(target, '4829');
      expect(fillRes.ok).toBe(true);
      const clickedExtra = await attemptSafeAutoSubmit(target, '4829', watcher, undefined, 20);
      expect(clickedExtra).toBe(false);
      expect(submitCount).toBe(1);
    } finally {
      watcher.dispose();
    }
  });

  it('detects and fills Gitee/Shadcn transparent single-input over 6 visual div boxes with below-box text even when heading mentions 账号/手机号', () => {
    document.body.innerHTML = `
      <div class="verify-card">
        <h2>账号登录验证</h2>
        <div id="visual-wrap" style="position:relative">
          <input id="overlay-input" type="text" style="opacity:0; position:absolute; inset:0;" />
          <div class="slot"></div>
          <div class="slot"></div>
          <div class="slot"></div>
          <div class="slot"></div>
          <div class="slot"></div>
          <div class="slot"></div>
        </div>
        <div class="tip">一条包含验证码的信息已发送至你的手机号或邮箱 hbxt***@outlook.com</div>
        <div class="tip">请核对识别码后输入验证码以继续</div>
      </div>
    `;
    const wrap = document.getElementById('visual-wrap') as HTMLElement;
    const inp = document.getElementById('overlay-input') as HTMLInputElement;
    mockRect(wrap, 360, 56, 100, 120);
    mockRect(inp, 360, 56, 100, 120);
    Array.from(document.querySelectorAll<HTMLElement>('.slot')).forEach((slot, i) => {
      mockRect(slot, 52, 52, 100 + i * 60, 120);
    });

    const targets = findOTPTargetsInDocument(document);
    expect(targets.length).toBe(1);
    expect(targets[0].kind).toBe('single');
    expect(targets[0].isOverlayInput).toBe(true);
    expect(targets[0].anchorElement).toBe(wrap);
    expect(getTargetBoundingRect(targets[0]).width).toBe(360);

    const res = fillOTPTarget(targets[0], '654321');
    expect(res.ok).toBe(true);
    expect(inp.value).toBe('654321');
  });

  it('detects plain 6 square <input type="text"> boxes without maxlength/inputmode using below-box context, and rejects non-OTP square boxes', () => {
    // 1. Gitee-style plain 6 square <input type="text"> without maxlength=1 / inputmode=numeric, text below
    document.body.innerHTML = `
      <div class="gitee-card">
        <h2>账号登录验证</h2>
        <div class="six-boxes">
          <input type="text" />
          <input type="text" />
          <input type="text" />
          <input type="text" />
          <input type="text" />
          <input type="text" />
        </div>
        <p>一条包含验证码的信息已发送至你的邮箱</p>
        <p>请核对识别码后输入验证码以继续</p>
      </div>
    `;
    const boxes = Array.from(document.querySelectorAll<HTMLInputElement>('.six-boxes input'));
    boxes.forEach((b, i) => mockRect(b, 56, 56, 100 + i * 68, 120));

    const target = detectOTPTargetForElement(boxes[0]);
    expect(target).not.toBeNull();
    expect(target?.kind).toBe('segmented');
    expect(target?.inputs.length).toBe(6);
    expect(target?.autoFillEligible).toBe(true);

    const res = fillOTPTarget(target!, '319842');
    expect(res.ok).toBe(true);
    expect(boxes.map((b) => b.value).join('')).toBe('319842');

    // 2. Negative guard: 6 plain square text inputs with NO OTP context must NOT be detected!
    document.body.innerHTML = `
      <div class="matrix-card">
        <h2>矩阵参数配置</h2>
        <div class="six-boxes">
          <input type="text" />
          <input type="text" />
          <input type="text" />
          <input type="text" />
          <input type="text" />
          <input type="text" />
        </div>
        <p>请输入坐标权重</p>
      </div>
    `;
    const matrix = Array.from(document.querySelectorAll<HTMLInputElement>('.six-boxes input'));
    matrix.forEach((b, i) => mockRect(b, 56, 56, 100 + i * 68, 120));
    expect(detectOTPTargetForElement(matrix[0])).toBeNull();
  });

  it('detects and fills sequential-unlock segmented boxes where boxes 2..6 unlock asynchronously', async () => {
    document.body.innerHTML = `
      <div class="card">
        <div class="boxes">
          <input type="text" />
          <input type="text" disabled />
          <input type="text" disabled />
          <input type="text" disabled />
        </div>
        <p>请输入收到的 4 位邮箱验证码</p>
      </div>
    `;
    const boxes = Array.from(document.querySelectorAll<HTMLInputElement>('.boxes input'));
    boxes.forEach((b, i) => {
      mockRect(b, 50, 50, 80 + i * 60, 100);
      b.addEventListener('input', () => {
        if (b.value && i + 1 < boxes.length) {
          queueMicrotask(() => {
            boxes[i + 1].disabled = false;
          });
        }
      });
    });

    const target = detectOTPTargetForElement(boxes[0]);
    expect(target).not.toBeNull();
    expect(target?.sequentialUnlock).toBe(true);
    expect(target?.inputs.length).toBe(4);

    const res = await fillOTPTargetAsync(target!, '8426');
    expect(res.ok).toBe(true);
    expect(boxes.map((b) => b.value).join('')).toBe('8426');
  });

  it('supports paste-first 6-box framework components and universal deep-focus fallback', () => {
    // 1. Paste-first handler on box 0 distributes all 6 chars cleanly
    document.body.innerHTML = `
      <form method="post">
        <p>Verification code</p>
        <div class="paste-boxes">
          <input type="text" maxlength="1" />
          <input type="text" maxlength="1" />
          <input type="text" maxlength="1" />
          <input type="text" maxlength="1" />
        </div>
      </form>
    `;
    const pBoxes = Array.from(document.querySelectorAll<HTMLInputElement>('.paste-boxes input'));
    pBoxes.forEach((b, i) => mockRect(b, 46, 46, 40 + i * 56, 80));
    let pasteHandled = false;
    pBoxes[0].addEventListener('paste', (e) => {
      const txt = e.clipboardData?.getData('text/plain') || '';
      if (txt.length === 4) {
        pasteHandled = true;
        Array.from(txt).forEach((ch, idx) => {
          pBoxes[idx].value = ch;
        });
      }
    });
    const pTarget = detectOTPTargetForElement(pBoxes[0])!;
    const pRes = fillOTPTarget(pTarget, '7731');
    expect(pRes.ok).toBe(true);
    expect(pBoxes.map((b) => b.value).join('')).toBe('7731');
    // Note: in environments with DataTransfer, pasteHandled is true; otherwise per-box fallback succeeds.
    if (typeof DataTransfer !== 'undefined') {
      expect(pasteHandled).toBe(true);
    }

    // 2. Universal active-focus fallback piercing open Shadow DOM
    document.body.innerHTML = `<div id="shadow-host"></div>`;
    const host = document.getElementById('shadow-host') as HTMLDivElement;
    const sr = host.attachShadow({ mode: 'open' });
    const customInp = document.createElement('input');
    customInp.type = 'text';
    customInp.id = 'unrecognized-field';
    sr.appendChild(customInp);
    customInp.focus();

    const deep = findDeepActiveEditable(document);
    expect(deep).toBe(customInp);
    const fallbackRes = fillActiveEditableFallback(deep!, '918273');
    expect(fallbackRes.ok).toBe(true);
    expect(customInp.value).toBe('918273');
  });

  it('detects 1Password right-edge button overlap inside single OTP inputs', () => {
    document.body.innerHTML = `
      <div class="input-wrap" style="position:relative">
        <input id="otp-1p" type="text" autocomplete="one-time-code" style="padding-right: 44px;" />
        <com-1password-button id="op-btn"></com-1password-button>
      </div>
    `;
    const inp = document.getElementById('otp-1p') as HTMLInputElement;
    const opBtn = document.getElementById('op-btn') as HTMLElement;
    mockRect(inp, 320, 42, 40, 100);
    mockRect(opBtn, 36, 26, 316, 108);

    const target = detectOTPTargetForElement(inp)!;
    const obstacleLeft = detectRightEdgeObstacleLeft(target, inp.getBoundingClientRect());
    expect(obstacleLeft).not.toBeNull();
    expect(obstacleLeft).toBeLessThanOrEqual(316);
  });

  it('reports ok=true when fallback fill pastes into Box 1 of a 6-box maxlength=1 widget and distributes across siblings', async () => {
    document.body.innerHTML = `
      <div class="custom-6">
        <input id="c0" type="text" maxlength="1" />
        <input id="c1" type="text" maxlength="1" />
        <input id="c2" type="text" maxlength="1" />
        <input id="c3" type="text" maxlength="1" />
        <input id="c4" type="text" maxlength="1" />
        <input id="c5" type="text" maxlength="1" />
      </div>
    `;
    const boxes = Array.from(document.querySelectorAll<HTMLInputElement>('.custom-6 input'));
    boxes.forEach((b, i) => mockRect(b, 52, 52, 60 + i * 64, 120));
    boxes[0].addEventListener('paste', (e) => {
      const txt = e.clipboardData?.getData('text/plain') || '';
      if (txt.length === 6) {
        e.preventDefault();
        Array.from(txt).forEach((ch, idx) => {
          boxes[idx].value = ch;
        });
      }
    });

    const res = await fillActiveEditableFallbackAsync(boxes[0], '614829');
    expect(res.ok).toBe(true);
    expect(boxes.map((b) => b.value).join('')).toBe('614829');
  });

  it('reports ok=true when SPA auto-submits and clears inputs immediately on the final digit', async () => {
    document.body.innerHTML = `
      <form id="auto-clear-form" method="post" action="/verify">
        <p>请输入验证码</p>
        <div class="boxes">
          <input type="text" maxlength="1" inputmode="numeric" />
          <input type="text" maxlength="1" inputmode="numeric" />
          <input type="text" maxlength="1" inputmode="numeric" />
          <input type="text" maxlength="1" inputmode="numeric" />
        </div>
      </form>
    `;
    const form = document.getElementById('auto-clear-form') as HTMLFormElement;
    const boxes = Array.from(document.querySelectorAll<HTMLInputElement>('.boxes input'));
    boxes.forEach((b, i) => mockRect(b, 44, 48, 40 + i * 54, 100));
    boxes[3].addEventListener('input', () => {
      if (boxes.every((b) => b.value.length === 1)) {
        form.dispatchEvent(new Event('submit', { bubbles: true, cancelable: true }));
        boxes.forEach((b) => {
          b.value = '';
        });
      }
    });
    form.addEventListener('submit', (e) => e.preventDefault());

    const target = detectOTPTargetForElement(boxes[0])!;
    const watcher = createFormSubmitWatcher(form);
    try {
      const res = await fillOTPTargetAsync(target, '5284', watcher);
      expect(res.ok).toBe(true);
    } finally {
      watcher.dispose();
    }
  });

  it('detects Gitee-like nested cell boxes with navbar noise, post-form hints, nested caret visual slots, and open Shadow DOM boxes', () => {
    // 1. Real Gitee layout: 15 navbar links at top + <form> wrapping ONLY 6 nested cell inputs + hint AFTER </form>
    document.body.innerHTML = `
      <main>
        <nav>
          <span>开源</span><span>企业版</span><span>高校版</span><span>私有云</span>
          <span>模力方舟</span><span>AI 队友</span><span>帮助</span><span>文档</span>
          <span>社区</span><span>发现</span><span>登录</span><span>注册</span>
          <span>返回</span><span>安全中心</span>
        </nav>
        <div class="verify-wrap">
          <h2>账号登录验证</h2>
          <form id="gitee-like-form" method="post">
            <div class="row">
              <div class="cell"><input type="text" /></div>
              <div class="cell"><input type="text" /></div>
              <div class="cell"><input type="text" /></div>
              <div class="cell"><input type="text" /></div>
              <div class="cell"><input type="text" /></div>
              <div class="cell"><input type="text" /></div>
            </div>
          </form>
          <div class="post-tip">一条包含验证码的信息已发送至你的邮箱 hbxt***@outlook.com</div>
          <div class="post-tip">识别码 BLK · 请核对识别码后输入验证码以继续</div>
        </div>
      </main>
    `;
    const gBoxes = Array.from(document.querySelectorAll<HTMLInputElement>('#gitee-like-form input'));
    gBoxes.forEach((b, i) => mockRect(b, 54, 54, 120 + i * 68, 220));
    const gTarget = detectOTPTargetForElement(gBoxes[0]);
    expect(gTarget).not.toBeNull();
    expect(gTarget?.kind).toBe('segmented');
    expect(gTarget?.inputs.length).toBe(6);
    expect(gTarget?.autoFillEligible).toBe(true);

    // 2. Visual 6-box slots with nested caret <div> and offscreen sibling <input>
    document.body.innerHTML = `
      <div class="verify-card">
        <h2>账号登录验证</h2>
        <div id="outer-widget">
          <input id="offscreen-inp" type="text" style="position:absolute; left:-9999px; width:1px; height:1px; opacity:0" />
          <div id="slots-row">
            <div class="vbox"><div class="caret"></div></div>
            <div class="vbox"><div class="caret"></div></div>
            <div class="vbox"><div class="caret"></div></div>
            <div class="vbox"><div class="caret"></div></div>
            <div class="vbox"><div class="caret"></div></div>
            <div class="vbox"><div class="caret"></div></div>
          </div>
        </div>
      </div>
    `;
    const outer = document.getElementById('outer-widget') as HTMLElement;
    const row = document.getElementById('slots-row') as HTMLElement;
    const offInp = document.getElementById('offscreen-inp') as HTMLInputElement;
    mockRect(outer, 380, 58, 100, 140);
    mockRect(row, 380, 58, 100, 140);
    mockRect(offInp, 1, 1, -9999, 140);
    Array.from(document.querySelectorAll<HTMLElement>('.vbox')).forEach((vb, i) => {
      mockRect(vb, 54, 54, 100 + i * 64, 140);
      const caret = vb.querySelector('.caret') as HTMLElement;
      mockRect(caret, 2, 24, 126 + i * 64, 155);
    });
    const ovTargets = findOTPTargetsInDocument(document);
    expect(ovTargets.length).toBe(1);
    expect(ovTargets[0].isOverlayInput).toBe(true);
    expect(ovTargets[0].anchorElement).toBe(row);

    // 3. Open Shadow DOM OTP input discovered automatically
    document.body.innerHTML = `<div id="wc-host"></div>`;
    const wcHost = document.getElementById('wc-host') as HTMLElement;
    const sr = wcHost.attachShadow({ mode: 'open' });
    sr.innerHTML = `<input id="shadow-otp" type="text" autocomplete="one-time-code" />`;
    const shadowInp = sr.getElementById('shadow-otp') as HTMLInputElement;
    mockRect(shadowInp, 220, 40, 40, 80);
    const deepTargets = findOTPTargetsInDocument(document);
    expect(deepTargets.length).toBe(1);
    expect(deepTargets[0].primary).toBe(shadowInp);
  });

  it('rejects OTP TTL/timeout/duration settings inputs and self-console pages while preserving real OTP inputs with validity hints', () => {
    document.documentElement.removeAttribute('data-fy1otp-console');
    document.body.innerHTML = `
      <form method="post">
        <div class="field">
          <label for="set-ttl">验证码内存有效期 (60~900 秒)</label>
          <input id="set-ttl" type="number" min="60" max="900" value="300" />
        </div>
        <div class="field">
          <label for="otp-timeout">OTP Timeout (seconds)</label>
          <input id="otp-timeout" type="text" value="180" />
        </div>
        <div class="field">
          <label for="sms-cooldown">验证码重发间隔时间</label>
          <input id="sms-cooldown" type="text" value="60" />
        </div>
        <div class="field">
          <label for="otp-retry-limit">验证码最大尝试次数</label>
          <input id="otp-retry-limit" type="number" min="1" max="10" value="5" />
        </div>
        <div class="field">
          <label for="real-sms-otp">短信验证码 (5分钟内有效)</label>
          <input id="real-sms-otp" type="text" placeholder="请输入6位验证码" />
        </div>
      </form>
    `;
    document.querySelectorAll<HTMLElement>('input').forEach((el) => mockRect(el, 240, 38));

    expect(detectOTPTargetForElement(document.getElementById('set-ttl') as HTMLInputElement)).toBeNull();
    expect(detectOTPTargetForElement(document.getElementById('otp-timeout') as HTMLInputElement)).toBeNull();
    expect(detectOTPTargetForElement(document.getElementById('sms-cooldown') as HTMLInputElement)).toBeNull();
    expect(detectOTPTargetForElement(document.getElementById('otp-retry-limit') as HTMLInputElement)).toBeNull();

    const realTarget = detectOTPTargetForElement(document.getElementById('real-sms-otp') as HTMLInputElement);
    expect(realTarget).not.toBeNull();
    expect(realTarget?.kind).toBe('single');
    expect(realTarget?.autoFillEligible).toBe(true);

    const allTargets = findOTPTargetsInDocument(document);
    expect(allTargets.map((t) => t.primary.id)).toEqual(['real-sms-otp']);

    // Segmented 6x <input type="number" min="0" max="9"> boxes must STILL be detected!
    document.body.innerHTML = `
      <form method="post">
        <p>请输入 6 位数字验证码</p>
        <div class="num-boxes">
          <input type="number" min="0" max="9" />
          <input type="number" min="0" max="9" />
          <input type="number" min="0" max="9" />
          <input type="number" min="0" max="9" />
          <input type="number" min="0" max="9" />
          <input type="number" min="0" max="9" />
        </div>
      </form>
    `;
    const numBoxes = Array.from(document.querySelectorAll<HTMLInputElement>('.num-boxes input'));
    numBoxes.forEach((b, i) => mockRect(b, 46, 48, 40 + i * 56, 80));
    const segNumTarget = detectOTPTargetForElement(numBoxes[0]);
    expect(segNumTarget).not.toBeNull();
    expect(segNumTarget?.kind).toBe('segmented');
    expect(segNumTarget?.inputs.length).toBe(6);

    // Fy1OTP's own Web management console (`data-fy1otp-console="true"`) must never mount autofill targets
    document.documentElement.setAttribute('data-fy1otp-console', 'true');
    try {
      expect(findOTPTargetsInDocument(document)).toEqual([]);
      expect(detectOTPTargetForElement(numBoxes[0])).toBeNull();
    } finally {
      document.documentElement.removeAttribute('data-fy1otp-console');
    }
  });

  it('rejects secret/API-key/env-var inputs abusing autocomplete="one-time-code" while preserving real OTP inputs', () => {
    // 1. Exact reproduction of Grok Build "添加密钥" dialog (key=TS_AUTHKEY, value placeholder="密钥值")
    document.body.innerHTML = `
      <div role="dialog">
        <h2>添加密钥</h2>
        <div>
          <label>键</label>
          <input id="sec-key" type="text" value="TS_AUTHKEY" />
          <label>值</label>
          <input id="sec-val" type="password" placeholder="密钥值" autocomplete="one-time-code" />
          <span>运行时密钥</span>
        </div>
        <p>或将 .env 或 JSON 粘贴到此处</p>
      </div>
    `;
    document.querySelectorAll<HTMLElement>('input').forEach((el) => mockRect(el, 240, 38));
    expect(detectOTPTargetForElement(document.getElementById('sec-val') as HTMLInputElement)).toBeNull();
    expect(findOTPTargetsInDocument(document)).toEqual([]);

    // 2. English "Add Secret" / API key dialog with generic "Value" placeholder + anti-autofill one-time-code hack
    document.body.innerHTML = `
      <form>
        <h3>Add Secret</h3>
        <label for="env-name">Key</label>
        <input id="env-name" type="text" value="OPENAI_API_KEY" />
        <label for="env-val">Value</label>
        <input id="env-val" type="password" placeholder="Value" autocomplete="one-time-code" />
        <p>Environment variable available at runtime</p>
      </form>
    `;
    document.querySelectorAll<HTMLElement>('input').forEach((el) => mockRect(el, 240, 38));
    expect(detectOTPTargetForElement(document.getElementById('env-val') as HTMLInputElement)).toBeNull();

    // 3. Direct API key / secret field using one-time-code without surrounding modal heading
    document.body.innerHTML = `
      <div>
        <input id="api-key-val" type="password" name="api_key" placeholder="Secret value" autocomplete="one-time-code" />
        <input id="client-secret" type="text" aria-label="Client Secret" autocomplete="one-time-code" />
      </div>
    `;
    document.querySelectorAll<HTMLElement>('input').forEach((el) => mockRect(el, 260, 38));
    expect(detectOTPTargetForElement(document.getElementById('api-key-val') as HTMLInputElement)).toBeNull();
    expect(detectOTPTargetForElement(document.getElementById('client-secret') as HTMLInputElement)).toBeNull();

    // 4. Positive controls: real SMS/email OTP inputs with autocomplete="one-time-code" MUST still be detected
    document.body.innerHTML = `
      <form>
        <h3>登录验证</h3>
        <input id="real-ac-otp" type="text" autocomplete="one-time-code" />
        <input id="real-labeled-otp" type="password" placeholder="请输入 6 位验证码" autocomplete="one-time-code" />
      </form>
    `;
    document.querySelectorAll<HTMLElement>('input').forEach((el) => mockRect(el, 240, 38));
    const realAc = detectOTPTargetForElement(document.getElementById('real-ac-otp') as HTMLInputElement);
    const realLabeled = detectOTPTargetForElement(document.getElementById('real-labeled-otp') as HTMLInputElement);
    expect(realAc).not.toBeNull();
    expect(realAc?.autoFillEligible).toBe(true);
    expect(realLabeled).not.toBeNull();
    expect(realLabeled?.autoFillEligible).toBe(true);
  });
});
