import type { ConnectionState, DesensitizedCandidate, TriggerPosition } from '../shared/types';
import { getTargetBoundingRect, type OTPTarget } from './detector';

export interface OverlayCallbacks {
  onSelectCandidate: (otpId: string) => void;
  onConfirmCandidate: (otpId: string) => void;
  onDismissConfirm: (otpId: string) => void;
  onOpenOptions: () => void;
  onDismiss: () => void;
}

export interface OverlayRenderState {
  connectionState: ConnectionState;
  lastError: string;
  candidates: DesensitizedCandidate[];
  target: OTPTarget | null;
  dropdownOpen: boolean;
  triggerPosition: TriggerPosition;
  confirmCandidate: DesensitizedCandidate | null;
}

const HOST_ATTR = 'data-fy1otp-host';

const SHADOW_CSS = `
:host {
  all: initial;
  position: fixed;
  inset: 0;
  pointer-events: none;
  z-index: 2147483647;
  font-family: 'Segoe UI', -apple-system, BlinkMacSystemFont, 'PingFang SC', 'Microsoft YaHei', sans-serif;
  font-size: 13px;
  line-height: 1.4;
  color: #0f172a;
  -webkit-font-smoothing: antialiased;
}
*, *::before, *::after { box-sizing: border-box; }

.trigger-btn {
  position: fixed;
  pointer-events: auto;
  display: inline-flex;
  align-items: center;
  justify-content: center;
  gap: 3px;
  height: 24px;
  min-width: 28px;
  padding: 0 6px;
  border-radius: 999px;
  border: 1px solid #cbd5e1;
  background: #ffffff;
  color: #2563eb;
  box-shadow: 0 1px 3px rgba(15, 23, 42, 0.12);
  cursor: pointer;
  transition: border-color 120ms, background-color 120ms, transform 120ms;
  user-select: none;
}
.trigger-btn:hover {
  border-color: #2563eb;
  background: #eff6ff;
}
.trigger-btn:focus-visible {
  outline: 2px solid #2563eb;
  outline-offset: 2px;
}
.trigger-dot {
  width: 6px;
  height: 6px;
  border-radius: 999px;
  background: #16a34a;
  flex-shrink: 0;
}
.trigger-dot.warn { background: #d97706; }
.trigger-dot.idle { background: #94a3b8; }

.dropdown {
  position: fixed;
  pointer-events: auto;
  width: 326px;
  max-width: calc(100vw - 16px);
  background: #ffffff;
  border: 1px solid #dfe5ee;
  border-radius: 12px;
  box-shadow: 0 14px 36px rgba(15, 23, 42, 0.16), 0 2px 6px rgba(15, 23, 42, 0.06);
  overflow: hidden;
  display: flex;
  flex-direction: column;
}
.dropdown-list {
  display: flex;
  flex-direction: column;
  max-height: 264px;
  overflow-y: auto;
  overscroll-behavior: contain;
  padding: 6px;
  gap: 2px;
}
.cand-btn {
  width: 100%;
  display: flex;
  align-items: center;
  gap: 10px;
  padding: 9px 10px;
  border: 1px solid transparent;
  border-radius: 8px;
  background: transparent;
  color: #0f172a;
  text-align: left;
  cursor: pointer;
  transition: background-color 100ms, border-color 100ms;
}
.cand-btn:hover, .cand-btn.active {
  background: #f1f5f9;
}
.cand-btn.active {
  border-color: #cbd5e1;
}
.cand-btn:focus-visible {
  outline: 2px solid #2563eb;
  outline-offset: -2px;
}
.cand-icon {
  width: 32px;
  height: 32px;
  border-radius: 8px;
  display: inline-flex;
  align-items: center;
  justify-content: center;
  flex-shrink: 0;
  background: #eff6ff;
  color: #2563eb;
}
.cand-icon.sms {
  background: #ecfdf5;
  color: #15803d;
}
.cand-icon.spam {
  background: #fef3c7;
  color: #b45309;
}
.cand-body {
  min-width: 0;
  flex: 1;
  display: flex;
  flex-direction: column;
  gap: 2px;
}
.cand-top {
  display: flex;
  align-items: center;
  gap: 6px;
  min-width: 0;
}
.cand-issuer {
  font-weight: 600;
  font-size: 13px;
  color: #0f172a;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.cand-badge {
  font-size: 11px;
  font-weight: 600;
  padding: 1px 6px;
  border-radius: 999px;
  white-space: nowrap;
  flex-shrink: 0;
}
.cand-badge.match {
  background: #dbeafe;
  color: #1d4ed8;
}
.cand-badge.brand {
  background: #f1f5f9;
  color: #475569;
}
.cand-badge.sim {
  background: #fef3c7;
  color: #b45309;
}
.cand-badge.spam {
  background: #fef3c7;
  color: #b45309;
  border: 1px solid #fde68a;
}
.cand-sub {
  display: flex;
  align-items: center;
  gap: 6px;
  font-size: 12px;
  color: #64748b;
  min-width: 0;
}
.cand-mask {
  font-family: 'Cascadia Mono', 'JetBrains Mono', ui-monospace, Consolas, monospace;
  font-variant-numeric: tabular-nums;
  font-weight: 600;
  color: #334155;
  flex-shrink: 0;
}
.cand-source {
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  min-width: 0;
  flex: 1;
}
.cand-ttl {
  font-variant-numeric: tabular-nums;
  font-size: 11px;
  color: #64748b;
  flex-shrink: 0;
}

.confirm-bar {
  position: fixed;
  pointer-events: auto;
  width: 344px;
  max-width: calc(100vw - 16px);
  background: #ffffff;
  border: 1px solid #cbd5e1;
  border-radius: 12px;
  box-shadow: 0 14px 36px rgba(15, 23, 42, 0.18), 0 2px 6px rgba(15, 23, 42, 0.06);
  padding: 10px 12px;
  display: flex;
  flex-direction: column;
  gap: 8px;
}
.confirm-bar.is-spam {
  border-color: #f59e0b;
  background: #fffbeb;
}
.confirm-head {
  display: flex;
  align-items: center;
  gap: 8px;
  min-width: 0;
}
.confirm-info {
  flex: 1;
  min-width: 0;
  display: flex;
  flex-direction: column;
  gap: 2px;
}
.confirm-title-row {
  display: flex;
  align-items: center;
  gap: 6px;
  min-width: 0;
}
.confirm-desc {
  font-size: 12px;
  color: #475569;
  display: flex;
  align-items: center;
  gap: 6px;
  min-width: 0;
}
.confirm-actions {
  display: flex;
  align-items: center;
  justify-content: flex-end;
  gap: 6px;
}
.confirm-btn {
  border-radius: 7px;
  padding: 5px 11px;
  font-size: 12px;
  font-weight: 600;
  cursor: pointer;
  white-space: nowrap;
  transition: background-color 120ms, border-color 120ms;
}
.confirm-btn.primary {
  border: 1px solid #2563eb;
  background: #2563eb;
  color: #ffffff;
}
.confirm-btn.primary:hover {
  background: #1d4ed8;
  border-color: #1d4ed8;
}
.confirm-btn.secondary {
  border: 1px solid #cbd5e1;
  background: #ffffff;
  color: #334155;
}
.confirm-btn.secondary:hover {
  background: #f1f5f9;
}
.confirm-btn:focus-visible {
  outline: 2px solid #2563eb;
  outline-offset: 2px;
}

.empty-box {
  padding: 16px 14px;
  color: #475569;
  font-size: 12.5px;
  display: flex;
  flex-direction: column;
  gap: 4px;
}
.empty-title {
  font-weight: 600;
  color: #0f172a;
}
.empty-sub {
  color: #64748b;
  font-size: 12px;
}

.dropdown-footer {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  padding: 7px 10px;
  border-top: 1px solid #eef2f7;
  background: #f8fafc;
}
.footer-status {
  display: flex;
  align-items: center;
  gap: 6px;
  font-size: 11.5px;
  color: #64748b;
  min-width: 0;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.status-dot {
  width: 7px;
  height: 7px;
  border-radius: 999px;
  background: #16a34a;
  flex-shrink: 0;
}
.status-dot.warn { background: #d97706; }
.status-dot.err { background: #dc2626; }

.gear-btn {
  width: 28px;
  height: 28px;
  border-radius: 7px;
  border: 1px solid #dfe5ee;
  background: #ffffff;
  color: #475569;
  display: inline-flex;
  align-items: center;
  justify-content: center;
  cursor: pointer;
  flex-shrink: 0;
  transition: background-color 120ms, color 120ms, border-color 120ms;
}
.gear-btn:hover {
  background: #f1f5f9;
  color: #0f172a;
  border-color: #cbd5e1;
}
.gear-btn:focus-visible {
  outline: 2px solid #2563eb;
  outline-offset: 2px;
}

.toast {
  position: fixed;
  right: 16px;
  bottom: 16px;
  pointer-events: auto;
  max-width: 340px;
  background: #0f172a;
  color: #ffffff;
  border-radius: 10px;
  padding: 10px 12px;
  box-shadow: 0 12px 30px rgba(15, 23, 42, 0.25);
  display: flex;
  align-items: center;
  gap: 10px;
  font-size: 12.5px;
}
.toast-msg {
  flex: 1;
  min-width: 0;
}
.toast-action {
  border: 1px solid rgba(255, 255, 255, 0.25);
  background: #2563eb;
  color: #ffffff;
  border-radius: 6px;
  padding: 4px 9px;
  font-size: 12px;
  font-weight: 600;
  cursor: pointer;
  white-space: nowrap;
}
.toast-action:hover { background: #1d4ed8; }
.toast-close {
  border: none;
  background: transparent;
  color: #cbd5e1;
  font-size: 15px;
  line-height: 1;
  cursor: pointer;
  padding: 2px 4px;
}
.toast-close:hover { color: #ffffff; }
`;

function svgShieldCheck(size: number): SVGSVGElement {
  const ns = 'http://www.w3.org/2000/svg';
  const svg = document.createElementNS(ns, 'svg');
  svg.setAttribute('width', String(size));
  svg.setAttribute('height', String(size));
  svg.setAttribute('viewBox', '0 0 24 24');
  svg.setAttribute('fill', 'none');
  svg.setAttribute('stroke', 'currentColor');
  svg.setAttribute('stroke-width', '2.2');
  svg.setAttribute('stroke-linecap', 'round');
  svg.setAttribute('stroke-linejoin', 'round');
  svg.setAttribute('aria-hidden', 'true');
  const p1 = document.createElementNS(ns, 'path');
  p1.setAttribute('d', 'M12 22s8-4 8-10V5l-8-3-8 3v7c0 6 8 10 8 10z');
  const p2 = document.createElementNS(ns, 'path');
  p2.setAttribute('d', 'm9 12 2 2 4-4');
  svg.append(p1, p2);
  return svg;
}

function svgChannelIcon(channel: string): SVGSVGElement {
  const ns = 'http://www.w3.org/2000/svg';
  const svg = document.createElementNS(ns, 'svg');
  svg.setAttribute('width', '16');
  svg.setAttribute('height', '16');
  svg.setAttribute('viewBox', '0 0 24 24');
  svg.setAttribute('fill', 'none');
  svg.setAttribute('stroke', 'currentColor');
  svg.setAttribute('stroke-width', '2');
  svg.setAttribute('stroke-linecap', 'round');
  svg.setAttribute('stroke-linejoin', 'round');
  svg.setAttribute('aria-hidden', 'true');
  if (channel === 'sms') {
    const r = document.createElementNS(ns, 'rect');
    r.setAttribute('x', '5');
    r.setAttribute('y', '2');
    r.setAttribute('width', '14');
    r.setAttribute('height', '20');
    r.setAttribute('rx', '2');
    const l = document.createElementNS(ns, 'path');
    l.setAttribute('d', 'M12 18h.01');
    svg.append(r, l);
  } else {
    const r = document.createElementNS(ns, 'rect');
    r.setAttribute('x', '2');
    r.setAttribute('y', '4');
    r.setAttribute('width', '20');
    r.setAttribute('height', '16');
    r.setAttribute('rx', '2');
    const p = document.createElementNS(ns, 'path');
    p.setAttribute('d', 'm22 7-8.97 5.7a1.94 1.94 0 0 1-2.06 0L2 7');
    svg.append(r, p);
  }
  return svg;
}

function svgSliders(): SVGSVGElement {
  const ns = 'http://www.w3.org/2000/svg';
  const svg = document.createElementNS(ns, 'svg');
  svg.setAttribute('width', '14');
  svg.setAttribute('height', '14');
  svg.setAttribute('viewBox', '0 0 24 24');
  svg.setAttribute('fill', 'none');
  svg.setAttribute('stroke', 'currentColor');
  svg.setAttribute('stroke-width', '2');
  svg.setAttribute('stroke-linecap', 'round');
  svg.setAttribute('stroke-linejoin', 'round');
  svg.setAttribute('aria-hidden', 'true');
  for (const d of [
    'M21 4h-7',
    'M10 4H3',
    'M21 12h-9',
    'M8 12H3',
    'M21 20h-5',
    'M12 20H3',
    'M14 2v4',
    'M8 10v4',
    'M16 18v4',
  ]) {
    const p = document.createElementNS(ns, 'path');
    p.setAttribute('d', d);
    svg.appendChild(p);
  }
  return svg;
}

function formatRemaining(expiresAt: string): string {
  const sec = Math.max(0, Math.floor((Date.parse(expiresAt) - Date.now()) / 1000));
  const m = Math.floor(sec / 60);
  const s = sec % 60;
  return `${m}:${String(s).padStart(2, '0')}`;
}

/**
 * Detects password-manager trigger icons (1Password, Bitwarden, LastPass, Dashlane)
 * or site inline right-side buttons/icons overlapping the right half of `targetRect`.
 * Returns the leftmost obstacle X coordinate, or `null` if no obstacle is detected.
 */
export function detectRightEdgeObstacleLeft(target: OTPTarget, targetRect: DOMRect): number | null {
  let leftmost: number | null = null;
  const record = (x: number) => {
    if (leftmost === null || x < leftmost) leftmost = x;
  };

  // 1. Known password manager shadow hosts / buttons in document.
  const pmSelectors = [
    'com-1password-button',
    '[data-lastpass-icon-root]',
    'div[data-bw-inline-menu]',
    'bw-inline-menu',
    'dashlane-icon',
    '[class*="onepassword" i]',
    '[id*="1password" i]',
  ].join(',');

  try {
    document.querySelectorAll<HTMLElement>(pmSelectors).forEach((el) => {
      if (el.hasAttribute(HOST_ATTR)) return;
      const r = el.getBoundingClientRect();
      if (r.width <= 0 || r.height <= 0) return;
      if (r.bottom <= targetRect.top - 4 || r.top >= targetRect.bottom + 4) return;
      if (r.left >= targetRect.left + targetRect.width * 0.4 && r.left <= targetRect.right + 12) {
        record(r.left);
      }
    });
  } catch {
    // ignore selector edge cases
  }

  // 2. Sibling/wrapper inline controls positioned inside the input's right edge (eye icon, clear button, etc.).
  const scopes: HTMLElement[] = [];
  if (target.primary.parentElement) scopes.push(target.primary.parentElement);
  if (target.primary.parentElement?.parentElement) {
    const gp = target.primary.parentElement.parentElement;
    if (gp !== document.body && gp !== document.documentElement) {
      scopes.push(gp);
    }
  }
  const inputSet = new Set<Element>(target.inputs);
  for (const scope of scopes) {
    scope.querySelectorAll<HTMLElement>('button, a, svg, [role="button"], span, div').forEach((el) => {
      if (inputSet.has(el) || el.contains(target.primary) || el.hasAttribute(HOST_ATTR)) return;
      const r = el.getBoundingClientRect();
      if (r.width < 10 || r.width > 120 || r.height < 10 || r.height > targetRect.height + 10) return;
      if (r.bottom <= targetRect.top - 2 || r.top >= targetRect.bottom + 2) return;
      if (r.left >= targetRect.left + targetRect.width * 0.45 && r.right <= targetRect.right + 6) {
        record(r.left);
      }
    });
  }

  // 3. Input paddingRight heuristic (1Password / sites often expand padding-right >= 40px for inline icons).
  if (target.kind === 'single' && !target.isOverlayInput) {
    const pr = Number.parseFloat(window.getComputedStyle(target.primary).paddingRight || '0');
    if (Number.isFinite(pr) && pr >= 40) {
      const reserved = targetRect.right - Math.min(pr, targetRect.width * 0.4);
      record(reserved);
    }
  }

  return leftmost;
}

/**
 * Checks whether a 1Password / Bitwarden inline dropdown menu is currently visible below `targetRect`.
 */
function hasPasswordManagerMenuBelow(targetRect: DOMRect): boolean {
  const selectors = 'com-1password-menu, [data-1p-menu], div[data-bw-inline-menu-list]';
  try {
    const menus = document.querySelectorAll<HTMLElement>(selectors);
    for (const m of Array.from(menus)) {
      const r = m.getBoundingClientRect();
      if (r.width <= 0 || r.height <= 0) continue;
      if (r.top >= targetRect.top && r.top <= targetRect.bottom + 40 && r.right > targetRect.left && r.left < targetRect.right + 80) {
        return true;
      }
    }
  } catch {
    // ignore
  }
  return false;
}

/**
 * Isolated Shadow DOM overlay (attached to a dedicated <div> host on documentElement,
 * NEVER calling attachShadow directly on <html>). Uses `mode: 'closed'` so page scripts
 * cannot query or scrape the overlay DOM.
 */
export class OTPOverlay {
  private callbacks: OverlayCallbacks;
  private host: HTMLDivElement | null = null;
  private shadow: ShadowRoot | null = null;
  private triggerBtn: HTMLButtonElement | null = null;
  private dropdownEl: HTMLDivElement | null = null;
  private confirmBarEl: HTMLDivElement | null = null;
  private toastEl: HTMLDivElement | null = null;
  private toastTimer: ReturnType<typeof setTimeout> | null = null;
  private ttlTimer: ReturnType<typeof setInterval> | null = null;
  private rafId: number | null = null;
  private activeIdx = 0;

  private state: OverlayRenderState = {
    connectionState: 'disconnected',
    lastError: '',
    candidates: [],
    target: null,
    dropdownOpen: false,
    triggerPosition: 'auto',
    confirmCandidate: null,
  };

  constructor(callbacks: OverlayCallbacks) {
    this.callbacks = callbacks;
  }

  private ensureMounted(): ShadowRoot {
    if (this.shadow && this.host?.isConnected) {
      return this.shadow;
    }
    // Remove any stale host left over by extension reload.
    document.querySelectorAll(`[${HOST_ATTR}="true"]`).forEach((n) => n.remove());

    const host = document.createElement('div');
    host.setAttribute(HOST_ATTR, 'true');
    host.style.cssText =
      'all: initial; position: fixed; inset: 0; pointer-events: none; z-index: 2147483647;';
    (document.documentElement || document.body).appendChild(host);

    const shadow = host.attachShadow({ mode: 'closed' });
    const style = document.createElement('style');
    style.textContent = SHADOW_CSS;
    shadow.appendChild(style);

    this.host = host;
    this.shadow = shadow;
    return shadow;
  }

  isEventInsideOverlay(ev: Event): boolean {
    if (!this.host) return false;
    const path = typeof ev.composedPath === 'function' ? ev.composedPath() : [];
    return path.includes(this.host);
  }

  get isDropdownOpen(): boolean {
    return this.state.dropdownOpen;
  }

  get isConfirmBarOpen(): boolean {
    return Boolean(this.state.confirmCandidate && this.confirmBarEl);
  }

  update(next: Partial<OverlayRenderState>): void {
    this.state = { ...this.state, ...next };
    if (this.activeIdx >= this.state.candidates.length) {
      this.activeIdx = 0;
    }
    this.render();
  }

  moveSelection(delta: number): void {
    const n = this.state.candidates.length;
    if (n === 0 || !this.state.dropdownOpen) return;
    this.activeIdx = (this.activeIdx + delta + n) % n;
    this.renderDropdown();
  }

  confirmSelection(): boolean {
    if (!this.state.dropdownOpen) return false;
    const chosen = this.state.candidates[this.activeIdx];
    if (!chosen) return false;
    this.callbacks.onSelectCandidate(chosen.id);
    return true;
  }

  dismissConfirmBar(): void {
    if (!this.state.confirmCandidate) return;
    const id = this.state.confirmCandidate.id;
    this.state = { ...this.state, confirmCandidate: null };
    this.confirmBarEl?.remove();
    this.confirmBarEl = null;
    this.callbacks.onDismissConfirm(id);
  }

  scheduleReposition(): void {
    if (this.rafId !== null) return;
    this.rafId = requestAnimationFrame(() => {
      this.rafId = null;
      this.positionElements();
    });
  }

  showToast(message: string, opts?: { actionLabel?: string; onAction?: () => void; persistMs?: number }): void {
    const shadow = this.ensureMounted();
    this.clearToast();

    const toast = document.createElement('div');
    toast.className = 'toast';
    toast.setAttribute('role', 'status');
    toast.setAttribute('aria-live', 'polite');

    const msgSpan = document.createElement('span');
    msgSpan.className = 'toast-msg';
    msgSpan.textContent = message;
    toast.appendChild(msgSpan);

    if (opts?.actionLabel && opts.onAction) {
      const actBtn = document.createElement('button');
      actBtn.type = 'button';
      actBtn.className = 'toast-action';
      actBtn.textContent = opts.actionLabel;
      actBtn.addEventListener('click', (e) => {
        e.preventDefault();
        e.stopPropagation();
        opts.onAction?.();
        this.clearToast();
      });
      toast.appendChild(actBtn);
    }

    const closeBtn = document.createElement('button');
    closeBtn.type = 'button';
    closeBtn.className = 'toast-close';
    closeBtn.setAttribute('aria-label', '关闭提示');
    closeBtn.textContent = '×';
    closeBtn.addEventListener('click', () => this.clearToast());
    toast.appendChild(closeBtn);

    shadow.appendChild(toast);
    this.toastEl = toast;

    const persistMs = opts?.persistMs ?? 4500;
    if (persistMs > 0) {
      this.toastTimer = setTimeout(() => this.clearToast(), persistMs);
    }
  }

  clearToast(): void {
    if (this.toastTimer !== null) {
      clearTimeout(this.toastTimer);
      this.toastTimer = null;
    }
    this.toastEl?.remove();
    this.toastEl = null;
  }

  hideAll(): void {
    this.state = { ...this.state, target: null, dropdownOpen: false, confirmCandidate: null };
    this.triggerBtn?.remove();
    this.triggerBtn = null;
    this.dropdownEl?.remove();
    this.dropdownEl = null;
    this.confirmBarEl?.remove();
    this.confirmBarEl = null;
    this.stopTtlTimer();
  }

  destroy(): void {
    this.hideAll();
    this.clearToast();
    if (this.rafId !== null) {
      cancelAnimationFrame(this.rafId);
      this.rafId = null;
    }
    this.host?.remove();
    this.host = null;
    this.shadow = null;
  }

  private render(): void {
    if (!this.state.target || !this.state.target.primary.isConnected) {
      this.triggerBtn?.remove();
      this.triggerBtn = null;
      this.dropdownEl?.remove();
      this.dropdownEl = null;
      this.confirmBarEl?.remove();
      this.confirmBarEl = null;
      this.stopTtlTimer();
      return;
    }

    const shadow = this.ensureMounted();

    // 1. Trigger Pill
    if (!this.triggerBtn) {
      const btn = document.createElement('button');
      btn.type = 'button';
      btn.className = 'trigger-btn';
      btn.setAttribute('aria-label', '打开 Fy1OTP 验证码下拉框');
      btn.title = 'Fy1OTP 验证码';
      btn.addEventListener('mousedown', (e) => {
        // Prevent blurring the OTP input when clicking the trigger pill.
        e.preventDefault();
      });
      btn.addEventListener('click', (e) => {
        e.preventDefault();
        e.stopPropagation();
        this.state.dropdownOpen = !this.state.dropdownOpen;
        this.renderDropdown();
        this.renderConfirmBar();
        this.positionElements();
      });
      shadow.appendChild(btn);
      this.triggerBtn = btn;
    }

    this.triggerBtn.replaceChildren(svgShieldCheck(13));
    const dot = document.createElement('span');
    dot.className =
      this.state.candidates.length > 0
        ? 'trigger-dot'
        : this.state.connectionState === 'connected'
          ? 'trigger-dot idle'
          : 'trigger-dot warn';
    this.triggerBtn.appendChild(dot);

    // 2. Dropdown Card & Floating Double-Confirm Bar
    this.renderDropdown();
    this.renderConfirmBar();
    this.positionElements();

    if (
      (this.state.dropdownOpen && this.state.candidates.length > 0) ||
      Boolean(this.state.confirmCandidate)
    ) {
      this.startTtlTimer();
    } else {
      this.stopTtlTimer();
    }
  }

  private renderConfirmBar(): void {
    const cand = this.state.confirmCandidate;
    if (!cand || this.state.dropdownOpen || !this.state.target) {
      this.confirmBarEl?.remove();
      this.confirmBarEl = null;
      return;
    }

    const shadow = this.ensureMounted();
    if (!this.confirmBarEl) {
      const bar = document.createElement('div');
      bar.setAttribute('role', 'dialog');
      bar.setAttribute('aria-label', '确认填入验证码');
      bar.addEventListener('mousedown', (e) => {
        e.preventDefault();
      });
      shadow.appendChild(bar);
      this.confirmBarEl = bar;
    }

    this.confirmBarEl.className = cand.fromSpam ? 'confirm-bar is-spam' : 'confirm-bar';
    this.confirmBarEl.replaceChildren();

    const head = document.createElement('div');
    head.className = 'confirm-head';

    const iconWrap = document.createElement('span');
    iconWrap.className = cand.fromSpam
      ? 'cand-icon spam'
      : cand.channel === 'sms'
        ? 'cand-icon sms'
        : 'cand-icon';
    iconWrap.appendChild(svgChannelIcon(cand.channel));

    const info = document.createElement('div');
    info.className = 'confirm-info';

    const titleRow = document.createElement('div');
    titleRow.className = 'confirm-title-row';

    const issuer = document.createElement('span');
    issuer.className = 'cand-issuer';
    issuer.textContent = cand.issuer;
    titleRow.appendChild(issuer);

    if (cand.fromSpam) {
      const spamBadge = document.createElement('span');
      spamBadge.className = 'cand-badge spam';
      spamBadge.textContent = '垃圾箱';
      titleRow.appendChild(spamBadge);
    } else if (cand.matchLevel === 'exact_domain' || cand.matchLevel === 'root_domain') {
      const mBadge = document.createElement('span');
      mBadge.className = 'cand-badge match';
      mBadge.textContent = '当前网站';
      titleRow.appendChild(mBadge);
    }

    const ttl = document.createElement('span');
    ttl.className = 'cand-ttl';
    ttl.style.marginLeft = 'auto';
    ttl.setAttribute('data-expires-at', cand.expiresAt);
    ttl.textContent = formatRemaining(cand.expiresAt);
    titleRow.appendChild(ttl);

    const desc = document.createElement('div');
    desc.className = 'confirm-desc';

    const mask = document.createElement('span');
    mask.className = 'cand-mask';
    mask.setAttribute('translate', 'no');
    mask.textContent = cand.maskedCode;

    const note = document.createElement('span');
    note.className = 'cand-source';
    note.textContent = cand.fromSpam
      ? '来自垃圾邮件箱, 请确认后填入'
      : `收到新验证码 · ${cand.sourceLabel || (cand.channel === 'sms' ? '手机短信' : '邮箱')}`;

    desc.append(mask, note);
    info.append(titleRow, desc);
    head.append(iconWrap, info);

    const actions = document.createElement('div');
    actions.className = 'confirm-actions';

    const btnIgnore = document.createElement('button');
    btnIgnore.type = 'button';
    btnIgnore.className = 'confirm-btn secondary';
    btnIgnore.textContent = '忽略';
    btnIgnore.addEventListener('click', (e) => {
      e.preventDefault();
      e.stopPropagation();
      this.dismissConfirmBar();
    });

    const btnConfirm = document.createElement('button');
    btnConfirm.type = 'button';
    btnConfirm.className = 'confirm-btn primary';
    btnConfirm.textContent = '确认填入';
    btnConfirm.addEventListener('click', (e) => {
      e.preventDefault();
      e.stopPropagation();
      const id = cand.id;
      this.state = { ...this.state, confirmCandidate: null };
      this.confirmBarEl?.remove();
      this.confirmBarEl = null;
      this.callbacks.onConfirmCandidate(id);
    });

    actions.append(btnIgnore, btnConfirm);
    this.confirmBarEl.append(head, actions);
  }

  private renderDropdown(): void {
    if (!this.state.dropdownOpen || !this.state.target) {
      this.dropdownEl?.remove();
      this.dropdownEl = null;
      return;
    }
    const shadow = this.ensureMounted();
    if (!this.dropdownEl) {
      const dd = document.createElement('div');
      dd.className = 'dropdown';
      dd.setAttribute('role', 'listbox');
      dd.setAttribute('aria-label', 'Fy1OTP 验证码候选列表');
      dd.addEventListener('mousedown', (e) => {
        // Keep focus on target input while interacting with dropdown.
        e.preventDefault();
      });
      shadow.appendChild(dd);
      this.dropdownEl = dd;
    }

    this.dropdownEl.replaceChildren();

    if (this.state.candidates.length > 0) {
      const list = document.createElement('div');
      list.className = 'dropdown-list';

      this.state.candidates.forEach((cand, idx) => {
        const row = document.createElement('button');
        row.type = 'button';
        row.className = idx === this.activeIdx ? 'cand-btn active' : 'cand-btn';
        row.setAttribute('role', 'option');
        row.setAttribute('aria-selected', String(idx === this.activeIdx));

        const iconWrap = document.createElement('span');
        iconWrap.className = cand.fromSpam
          ? 'cand-icon spam'
          : cand.channel === 'sms'
            ? 'cand-icon sms'
            : 'cand-icon';
        iconWrap.appendChild(svgChannelIcon(cand.channel));

        const body = document.createElement('span');
        body.className = 'cand-body';

        const top = document.createElement('span');
        top.className = 'cand-top';

        const issuer = document.createElement('span');
        issuer.className = 'cand-issuer';
        issuer.textContent = cand.issuer;
        top.appendChild(issuer);

        if (cand.fromSpam) {
          const spamBadge = document.createElement('span');
          spamBadge.className = 'cand-badge spam';
          spamBadge.textContent = '垃圾箱';
          top.appendChild(spamBadge);
        }

        if (cand.simulated) {
          const badge = document.createElement('span');
          badge.className = 'cand-badge sim';
          badge.textContent = '模拟';
          top.appendChild(badge);
        } else if (cand.matchLevel === 'exact_domain' || cand.matchLevel === 'root_domain') {
          const badge = document.createElement('span');
          badge.className = 'cand-badge match';
          badge.textContent = '当前网站';
          top.appendChild(badge);
        } else if (cand.matchLevel === 'brand_only') {
          const badge = document.createElement('span');
          badge.className = 'cand-badge brand';
          badge.textContent = '品牌相近';
          top.appendChild(badge);
        }

        const sub = document.createElement('span');
        sub.className = 'cand-sub';

        const mask = document.createElement('span');
        mask.className = 'cand-mask';
        mask.setAttribute('translate', 'no');
        mask.textContent = `${cand.maskedCode} (${cand.codeLength}位)`;

        const src = document.createElement('span');
        src.className = 'cand-source';
        src.textContent = cand.sourceLabel || (cand.channel === 'sms' ? '手机短信' : '邮箱');

        const ttl = document.createElement('span');
        ttl.className = 'cand-ttl';
        ttl.setAttribute('data-expires-at', cand.expiresAt);
        ttl.textContent = formatRemaining(cand.expiresAt);

        sub.append(mask, src, ttl);
        body.append(top, sub);
        row.append(iconWrap, body);

        row.addEventListener('mouseenter', () => {
          this.activeIdx = idx;
          Array.from(list.children).forEach((child, ci) => {
            child.classList.toggle('active', ci === idx);
            child.setAttribute('aria-selected', String(ci === idx));
          });
        });
        row.addEventListener('click', (e) => {
          e.preventDefault();
          e.stopPropagation();
          this.callbacks.onSelectCandidate(cand.id);
        });
        list.appendChild(row);
      });

      this.dropdownEl.appendChild(list);
    } else {
      const empty = document.createElement('div');
      empty.className = 'empty-box';
      const title = document.createElement('div');
      title.className = 'empty-title';
      const sub = document.createElement('div');
      sub.className = 'empty-sub';

      if (this.state.connectionState === 'auth_required') {
        title.textContent = '需要输入会话访问密钥';
        sub.textContent = '服务端已开启密钥保护, 请点击右下角设置图标或在扩展弹窗中输入密钥.';
      } else if (this.state.connectionState === 'permission_required') {
        title.textContent = '尚未授权远程服务地址';
        sub.textContent = '请点击右下角设置图标授予网络访问权限.';
      } else if (this.state.connectionState !== 'connected') {
        title.textContent = '未连接到 Fy1OTP 服务';
        sub.textContent = '请确认桌面端或后台服务已启动 (默认 127.0.0.1:18492).';
      } else {
        title.textContent = '暂无新验证码';
        sub.textContent = '收到短信或邮箱验证码后会实时出现在此处, 点击即可填入.';
      }
      empty.append(title, sub);
      this.dropdownEl.appendChild(empty);
    }

    // Bottom footer bar (matching 1Password's clean gear control)
    const footer = document.createElement('div');
    footer.className = 'dropdown-footer';

    const status = document.createElement('div');
    status.className = 'footer-status';
    const sDot = document.createElement('span');
    sDot.className =
      this.state.connectionState === 'connected'
        ? 'status-dot'
        : this.state.connectionState === 'connecting'
          ? 'status-dot warn'
          : 'status-dot err';
    const sText = document.createElement('span');
    sText.textContent =
      this.state.connectionState === 'connected'
        ? 'Fy1OTP · 实时连接正常'
        : this.state.connectionState === 'connecting'
          ? 'Fy1OTP · 正在连接…'
          : this.state.connectionState === 'auth_required'
            ? 'Fy1OTP · 需要访问密钥'
            : 'Fy1OTP · 未连接';
    status.append(sDot, sText);

    const gearBtn = document.createElement('button');
    gearBtn.type = 'button';
    gearBtn.className = 'gear-btn';
    gearBtn.setAttribute('aria-label', '打开 Fy1OTP 扩展设置');
    gearBtn.title = '打开设置';
    gearBtn.appendChild(svgSliders());
    gearBtn.addEventListener('click', (e) => {
      e.preventDefault();
      e.stopPropagation();
      this.callbacks.onOpenOptions();
      this.callbacks.onDismiss();
    });

    footer.append(status, gearBtn);
    this.dropdownEl.appendChild(footer);
  }

  private computeTriggerLeft(target: OTPTarget, rect: DOMRect, btnW: number, vw: number): number {
    const mode = this.state.triggerPosition;
    let left: number;

    if (mode === 'outside_left') {
      const candidate = rect.left - btnW - 6;
      left = candidate >= 6 ? candidate : rect.right + 6;
    } else if (mode === 'outside_right') {
      const candidate = rect.right + 6;
      left = candidate + btnW <= vw - 6 ? candidate : rect.left - btnW - 6;
    } else {
      // 'auto': smart collision avoidance for 1Password / Bitwarden / site inline controls
      if (target.kind === 'segmented' || target.isOverlayInput || rect.width < 130) {
        left = rect.right + 6;
      } else {
        const obstacleLeft = detectRightEdgeObstacleLeft(target, rect);
        if (obstacleLeft !== null) {
          const shifted = obstacleLeft - btnW - 6;
          // Keep at least 80px editable space on the left; otherwise dock neatly outside right.
          left = shifted - rect.left >= 80 ? shifted : rect.right + 6;
        } else {
          left = rect.right - btnW - 8;
        }
      }
    }

    return Math.max(6, Math.min(left, vw - btnW - 6));
  }

  private positionElements(): void {
    if (!this.state.target || !this.state.target.primary.isConnected) return;
    const rect = getTargetBoundingRect(this.state.target);
    const vw = window.innerWidth;
    const vh = window.innerHeight;

    // Hide gracefully if target scrolled completely out of viewport.
    if (rect.bottom < 0 || rect.top > vh || rect.right < 0 || rect.left > vw) {
      if (this.triggerBtn) this.triggerBtn.style.display = 'none';
      if (this.dropdownEl) this.dropdownEl.style.display = 'none';
      if (this.confirmBarEl) this.confirmBarEl.style.display = 'none';
      return;
    }

    if (this.triggerBtn) {
      this.triggerBtn.style.display = 'inline-flex';
      const btnW = this.triggerBtn.offsetWidth || 34;
      const btnH = this.triggerBtn.offsetHeight || 24;
      const left = this.computeTriggerLeft(this.state.target, rect, btnW, vw);
      const top = Math.max(6, Math.min(rect.top + (rect.height - btnH) / 2, vh - btnH - 6));
      this.triggerBtn.style.left = `${Math.round(left)}px`;
      this.triggerBtn.style.top = `${Math.round(top)}px`;
    }

    const pmMenuBelow = hasPasswordManagerMenuBelow(rect);

    if (this.dropdownEl) {
      this.dropdownEl.style.display = 'flex';
      const ddW = Math.min(326, vw - 16);
      const ddH = this.dropdownEl.offsetHeight || 160;
      let left = rect.left;
      if (left + ddW > vw - 8) {
        left = vw - ddW - 8;
      }
      left = Math.max(8, left);

      const spaceBelow = vh - rect.bottom - 8;
      let top = rect.bottom + 6;
      if ((pmMenuBelow && rect.top - 8 >= ddH) || (spaceBelow < ddH && rect.top - 8 > spaceBelow)) {
        top = Math.max(8, rect.top - ddH - 6);
      }
      this.dropdownEl.style.left = `${Math.round(left)}px`;
      this.dropdownEl.style.top = `${Math.round(top)}px`;
    }

    if (this.confirmBarEl) {
      this.confirmBarEl.style.display = 'flex';
      const barW = Math.min(344, vw - 16);
      const barH = this.confirmBarEl.offsetHeight || 96;
      let left = rect.left;
      if (left + barW > vw - 8) {
        left = vw - barW - 8;
      }
      left = Math.max(8, left);

      const spaceBelow = vh - rect.bottom - 8;
      let top = rect.bottom + 8;
      if ((pmMenuBelow && rect.top - 8 >= barH) || (spaceBelow < barH && rect.top - 8 > spaceBelow)) {
        top = Math.max(8, rect.top - barH - 8);
      }
      this.confirmBarEl.style.left = `${Math.round(left)}px`;
      this.confirmBarEl.style.top = `${Math.round(top)}px`;
    }
  }

  private startTtlTimer(): void {
    if (this.ttlTimer !== null) return;
    this.ttlTimer = setInterval(() => {
      const updateIn = (el: HTMLElement | null) => {
        el?.querySelectorAll<HTMLElement>('[data-expires-at]').forEach((node) => {
          const exp = node.getAttribute('data-expires-at');
          if (exp) node.textContent = formatRemaining(exp);
        });
      };
      updateIn(this.dropdownEl);
      updateIn(this.confirmBarEl);
    }, 1000);
  }

  private stopTtlTimer(): void {
    if (this.ttlTimer !== null) {
      clearInterval(this.ttlTimer);
      this.ttlTimer = null;
    }
  }
}
