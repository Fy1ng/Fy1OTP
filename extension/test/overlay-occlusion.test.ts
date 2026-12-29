import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { detectOTPTargetForElement } from '../src/content/detector';
import { OTPOverlay } from '../src/content/overlay';

function mockRect(el: Element, left: number, top: number, width: number, height: number): void {
  Object.defineProperty(el, 'getBoundingClientRect', {
    configurable: true,
    value: () => new DOMRect(left, top, width, height),
  });
}

function pointInElement(el: Element, x: number, y: number): boolean {
  const r = el.getBoundingClientRect();
  return r.width > 0 && r.height > 0 && x >= r.left && x <= r.right && y >= r.top && y <= r.bottom;
}

describe('OTPOverlay floating-menu occlusion & dynamic host z-index', () => {
  let capturedShadow: ShadowRoot | null = null;
  let overlay: OTPOverlay | null = null;

  beforeEach(() => {
    document.body.innerHTML = '';
    document.querySelectorAll('[data-fy1otp-host]').forEach((n) => n.remove());
    capturedShadow = null;

    Object.defineProperty(window, 'innerWidth', { configurable: true, value: 1024 });
    Object.defineProperty(window, 'innerHeight', { configurable: true, value: 768 });

    const origAttachShadow = HTMLElement.prototype.attachShadow;
    vi.spyOn(HTMLElement.prototype, 'attachShadow').mockImplementation(function (
      this: HTMLElement,
      init: ShadowRootInit
    ) {
      const sr = origAttachShadow.call(this, init);
      if (this.hasAttribute('data-fy1otp-host')) {
        capturedShadow = sr;
      }
      return sr;
    });

    vi.spyOn(window, 'requestAnimationFrame').mockImplementation((cb: FrameRequestCallback) => {
      cb(0);
      return 1;
    });
  });

  afterEach(() => {
    overlay?.destroy();
    overlay = null;
    vi.restoreAllMocks();
  });

  function createOverlay(): OTPOverlay {
    overlay = new OTPOverlay({
      onSelectCandidate: () => {},
      onOpenOptions: () => {},
      onDismiss: () => overlay?.update({ dropdownOpen: false }),
    });
    return overlay;
  }

  function installHitTestOrder(getPaintOrderFrontToBack: () => Element[]): void {
    Object.defineProperty(document, 'elementsFromPoint', {
      configurable: true,
      writable: true,
      value: (x: number, y: number): Element[] => {
        const host = document.querySelector('[data-fy1otp-host="true"]');
        const hits: Element[] = [];
        if (host) hits.push(host);
        for (const el of getPaintOrderFrontToBack()) {
          if (!el.isConnected) continue;
          if (el === document.body || el === document.documentElement) {
            hits.push(el);
          } else if (pointInElement(el, x, y)) {
            hits.push(el);
          }
        }
        return hits;
      },
    });
  }

  it('Case 1–3: shows passive pill at z-index 2147483640, hides when 1Password or site dropdown covers row 2, and restores on close', () => {
    document.body.innerHTML = `
      <form id="login-card">
        <div id="row-phone" style="position: relative;">
          <input id="phone-input" type="tel" autocomplete="tel" placeholder="请输入手机号" />
          <div id="site-dropdown" role="listbox" style="position: absolute;"></div>
        </div>
        <div id="row-otp">
          <input id="otp-input" type="text" autocomplete="one-time-code" placeholder="请输入验证码" />
          <button id="send-btn" type="button">获取验证码</button>
        </div>
      </form>
    `;
    const form = document.getElementById('login-card') as HTMLElement;
    const phoneInput = document.getElementById('phone-input') as HTMLInputElement;
    const siteDropdown = document.getElementById('site-dropdown') as HTMLElement;
    const otpInput = document.getElementById('otp-input') as HTMLInputElement;
    const sendBtn = document.getElementById('send-btn') as HTMLButtonElement;

    mockRect(form, 160, 120, 680, 360);
    mockRect(phoneInput, 180, 150, 640, 48);
    mockRect(otpInput, 180, 224, 500, 48); // right = 680, pill sits around x = 638..672, y = 236..260
    mockRect(sendBtn, 696, 224, 124, 48);
    mockRect(siteDropdown, 0, 0, 0, 0); // closed initially

    let opMenu: HTMLElement | null = null;
    installHitTestOrder(() => [
      ...(opMenu ? [opMenu] : []),
      siteDropdown,
      phoneInput,
      otpInput,
      sendBtn,
      form,
      document.body,
      document.documentElement,
    ]);

    const target = detectOTPTargetForElement(otpInput)!;
    expect(target).not.toBeNull();

    const ov = createOverlay();
    ov.update({
      connectionState: 'connected',
      target,
      dropdownOpen: false,
      candidates: [],
    });

    const host = document.querySelector<HTMLElement>('[data-fy1otp-host="true"]')!;
    const pill = capturedShadow!.querySelector<HTMLButtonElement>('.trigger-btn')!;
    expect(host).not.toBeNull();
    expect(pill).not.toBeNull();

    // Case 1: Unoccluded passive pill -> visible & lowered passive host z-index 2147483640
    expect(pill.style.display).toBe('inline-flex');
    expect(host.style.zIndex).toBe('2147483640');

    // Case 2a: User focuses row 1 phone input and 1Password mounts <com-1password-menu> over row 2
    opMenu = document.createElement('com-1password-menu');
    document.body.appendChild(opMenu);
    mockRect(opMenu, 240, 200, 470, 220); // x = 240..710, y = 200..420 covers row 2 pill (638..672, 236..260)

    ov.scheduleReposition();
    expect(pill.style.display).toBe('none');

    // Case 3a: 1Password menu closes -> pill restores immediately
    opMenu.remove();
    opMenu = null;
    ov.scheduleReposition();
    expect(pill.style.display).toBe('inline-flex');

    // Case 2b: Generic site autocomplete dropdown (role="listbox" / position: absolute) from row 1 covers row 2
    mockRect(siteDropdown, 180, 200, 500, 180);
    ov.scheduleReposition();
    expect(pill.style.display).toBe('none');

    // Case 3b: Site dropdown closes -> pill restores immediately
    mockRect(siteDropdown, 0, 0, 0, 0);
    ov.scheduleReposition();
    expect(pill.style.display).toBe('inline-flex');
  });

  it('Case 4: hides pill cleanly on partial horizontal edge overlap (left-edge-only or right-edge-only)', () => {
    document.body.innerHTML = `
      <form id="card">
        <input id="otp-input" type="text" autocomplete="one-time-code" />
      </form>
    `;
    const form = document.getElementById('card') as HTMLElement;
    const otpInput = document.getElementById('otp-input') as HTMLInputElement;
    const floatingMenu = document.createElement('div');
    floatingMenu.style.position = 'absolute';
    document.body.appendChild(floatingMenu);

    // otpInput: left=100, right=400, width=300 (center=250).
    // With default btnW=34, pillLeft = 400 - 34 - 8 = 358, pillRight = 392, pillCx = 375, inner edges = 362 & 388.
    mockRect(form, 80, 80, 420, 240);
    mockRect(otpInput, 100, 140, 300, 44);
    mockRect(floatingMenu, 0, 0, 0, 0);

    installHitTestOrder(() => [floatingMenu, otpInput, form, document.body, document.documentElement]);

    const target = detectOTPTargetForElement(otpInput)!;
    const ov = createOverlay();
    ov.update({ connectionState: 'connected', target, dropdownOpen: false, candidates: [] });

    const pill = capturedShadow!.querySelector<HTMLButtonElement>('.trigger-btn')!;
    expect(pill.style.display).toBe('inline-flex');

    // Right-edge-only overlap: menu covers x = 386..460 (hits pill right inner edge 388, misses pillCx 375 & input center 250)
    mockRect(floatingMenu, 386, 120, 74, 120);
    ov.scheduleReposition();
    expect(pill.style.display).toBe('none');

    // Left-edge-only overlap: menu covers x = 340..364 (hits pill left inner edge 362, misses pillCx 375 & input center 250)
    mockRect(floatingMenu, 340, 120, 24, 120);
    ov.scheduleReposition();
    expect(pill.style.display).toBe('none');

    // Menu moves completely clear of pill & input center (x = 410..480) -> pill restores
    mockRect(floatingMenu, 410, 120, 70, 120);
    ov.scheduleReposition();
    expect(pill.style.display).toBe('inline-flex');
  });

  it('Case 5: elevates host z-index to 2147483647 when Fy1OTP dropdown or toast is active, and restores 2147483640 on close', () => {
    document.body.innerHTML = `<input id="otp-input" type="text" autocomplete="one-time-code" />`;
    const otpInput = document.getElementById('otp-input') as HTMLInputElement;
    mockRect(otpInput, 100, 120, 280, 42);
    installHitTestOrder(() => [otpInput, document.body, document.documentElement]);

    const target = detectOTPTargetForElement(otpInput)!;
    const ov = createOverlay();
    ov.update({ connectionState: 'connected', target, dropdownOpen: false, candidates: [] });

    const host = document.querySelector<HTMLElement>('[data-fy1otp-host="true"]')!;
    const pill = capturedShadow!.querySelector<HTMLButtonElement>('.trigger-btn')!;
    expect(host.style.zIndex).toBe('2147483640');

    // Open Fy1OTP dropdown via update -> promoted to 2147483647
    ov.update({ dropdownOpen: true });
    expect(host.style.zIndex).toBe('2147483647');

    // Close Fy1OTP dropdown -> restored to 2147483640
    ov.update({ dropdownOpen: false });
    expect(host.style.zIndex).toBe('2147483640');

    // Clicking the trigger pill directly also toggles z-index cleanly
    pill.click();
    expect(ov.isDropdownOpen).toBe(true);
    expect(host.style.zIndex).toBe('2147483647');

    pill.click();
    expect(ov.isDropdownOpen).toBe(false);
    expect(host.style.zIndex).toBe('2147483640');

    // Showing a toast while dropdown is closed also promotes host z-index to 2147483647 until cleared
    ov.showToast('已填入验证码', { persistMs: 0 });
    expect(host.style.zIndex).toBe('2147483647');
    ov.clearToast();
    expect(host.style.zIndex).toBe('2147483640');
  });

  it('Case 6: keeps outside_right pill visible on segmented 6-box input (including inside a modal dialog) and hides when a floating menu overlaps outside_right', () => {
    document.body.innerHTML = `
      <div id="login-modal" role="dialog" style="position: fixed;">
        <form id="seg-form" method="post">
          <p>请输入 6 位数字验证码</p>
          <div id="boxes">
            <input type="text" maxlength="1" inputmode="numeric" />
            <input type="text" maxlength="1" inputmode="numeric" />
            <input type="text" maxlength="1" inputmode="numeric" />
            <input type="text" maxlength="1" inputmode="numeric" />
            <input type="text" maxlength="1" inputmode="numeric" />
            <input type="text" maxlength="1" inputmode="numeric" />
          </div>
        </form>
      </div>
    `;
    const modal = document.getElementById('login-modal') as HTMLElement;
    const form = document.getElementById('seg-form') as HTMLElement;
    const boxesWrap = document.getElementById('boxes') as HTMLElement;
    const inputs = Array.from(document.querySelectorAll<HTMLInputElement>('#boxes input'));
    const floatingPopup = document.createElement('div');
    floatingPopup.setAttribute('role', 'menu');
    floatingPopup.style.position = 'fixed';
    document.body.appendChild(floatingPopup);

    mockRect(modal, 120, 80, 620, 360);
    mockRect(form, 150, 110, 560, 280);
    // 6 boxes: x = 180 + i*54, width = 46 -> box 5 ends at 180 + 5*54 + 46 = 496.
    // outside_right pill sits at x = 502..536, y = 191..215 (on form/modal background).
    inputs.forEach((inp, i) => mockRect(inp, 180 + i * 54, 180, 46, 46));
    mockRect(boxesWrap, 180, 180, 316, 46);
    mockRect(floatingPopup, 0, 0, 0, 0);

    installHitTestOrder(() => [
      floatingPopup,
      ...inputs,
      boxesWrap,
      form,
      modal,
      document.body,
      document.documentElement,
    ]);

    const target = detectOTPTargetForElement(inputs[0])!;
    expect(target.kind).toBe('segmented');

    const ov = createOverlay();
    ov.update({ connectionState: 'connected', target, dropdownOpen: false, candidates: [] });

    const pill = capturedShadow!.querySelector<HTMLButtonElement>('.trigger-btn')!;
    // Must stay visible even though ancestor #login-modal has role="dialog" and position: fixed!
    expect(pill.style.display).toBe('inline-flex');
    expect(Number.parseInt(pill.style.left, 10)).toBe(502);

    // Floating menu covers only the outside_right pill area (x = 498..620)
    mockRect(floatingPopup, 498, 150, 122, 140);
    ov.scheduleReposition();
    expect(pill.style.display).toBe('none');

    // Floating menu closes -> outside_right pill restores
    mockRect(floatingPopup, 0, 0, 0, 0);
    ov.scheduleReposition();
    expect(pill.style.display).toBe('inline-flex');
  });

  it('preserves visibility on Gitee 6-slot overlay input and open Shadow DOM OTP input until occluded', () => {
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
        <div class="tip">一条包含验证码的信息已发送至你的邮箱</div>
      </div>
    `;
    const card = document.querySelector('.verify-card') as HTMLElement;
    const wrap = document.getElementById('visual-wrap') as HTMLElement;
    const inp = document.getElementById('overlay-input') as HTMLInputElement;
    const slots = Array.from(document.querySelectorAll<HTMLElement>('.slot'));
    const stickyHeader = document.createElement('header');
    stickyHeader.style.position = 'sticky';
    document.body.appendChild(stickyHeader);

    mockRect(card, 60, 80, 560, 220);
    mockRect(wrap, 100, 120, 360, 56);
    mockRect(inp, 100, 120, 360, 56);
    slots.forEach((s, i) => mockRect(s, 100 + i * 60, 120, 52, 52));
    mockRect(stickyHeader, 0, 0, 0, 0);

    // Paint slots in front of visual-wrap to verify visual slot children inside anchorElement never false-positive
    installHitTestOrder(() => [stickyHeader, ...slots, wrap, inp, card, document.body, document.documentElement]);

    const target = detectOTPTargetForElement(inp)!;
    expect(target.isOverlayInput).toBe(true);

    const ov = createOverlay();
    ov.update({ connectionState: 'connected', target, dropdownOpen: false, candidates: [] });

    const pill = capturedShadow!.querySelector<HTMLButtonElement>('.trigger-btn')!;
    expect(pill.style.display).toBe('inline-flex');

    // Sticky header scrolls over the visual slots -> pill hides
    mockRect(stickyHeader, 0, 0, 1024, 170);
    ov.scheduleReposition();
    expect(pill.style.display).toBe('none');

    // Scrolls back clear -> pill restores
    mockRect(stickyHeader, 0, 0, 1024, 60);
    ov.scheduleReposition();
    expect(pill.style.display).toBe('inline-flex');
  });

  it('handles open Shadow DOM OTP input unoccluded and occluded states cleanly', () => {
    document.body.innerHTML = `<div id="wc-host"></div>`;
    const wcHost = document.getElementById('wc-host') as HTMLElement;
    const sr = wcHost.attachShadow({ mode: 'open' });
    sr.innerHTML = `<input id="shadow-otp" type="text" autocomplete="one-time-code" />`;
    const shadowInp = sr.getElementById('shadow-otp') as HTMLInputElement;
    const opMenu = document.createElement('com-1password-menu');
    document.body.appendChild(opMenu);

    mockRect(wcHost, 120, 140, 260, 44);
    mockRect(shadowInp, 120, 140, 260, 44);
    mockRect(opMenu, 0, 0, 0, 0);

    installHitTestOrder(() => [opMenu, wcHost, document.body, document.documentElement]);

    const target = detectOTPTargetForElement(shadowInp)!;
    expect(target).not.toBeNull();

    const ov = createOverlay();
    ov.update({ connectionState: 'connected', target, dropdownOpen: false, candidates: [] });

    const pill = capturedShadow!.querySelector<HTMLButtonElement>('.trigger-btn')!;
    expect(pill.style.display).toBe('inline-flex');

    mockRect(opMenu, 100, 120, 320, 140);
    ov.scheduleReposition();
    expect(pill.style.display).toBe('none');

    mockRect(opMenu, 0, 0, 0, 0);
    ov.scheduleReposition();
    expect(pill.style.display).toBe('inline-flex');
  });
});
