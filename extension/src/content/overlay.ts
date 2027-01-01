import { t } from '../shared/i18n';
import {
  resolveExtensionIndicatorStatus,
  type ExtensionIndicatorStatus,
} from '../shared/status-indicator';
import type { ConnectionState, DesensitizedCandidate, TriggerPosition } from '../shared/types';
import { getTargetBoundingRect, type OTPTarget } from './detector';

export interface OverlayCallbacks {
  onSelectCandidate: (otpId: string) => void;
  onMarkCandidateRead?: (otpId: string) => void;
  onMarkAllRead?: (otpIds: string[]) => void;
  onOpenOptions: () => void;
  onOpenWelcome?: () => void;
  onDismiss: () => void;
}

export interface OverlayRenderState {
  connectionState: ConnectionState;
  lastError: string;
  showInstallPrompt?: boolean;
  candidates: DesensitizedCandidate[];
  target: OTPTarget | null;
  dropdownOpen: boolean;
  triggerPosition: TriggerPosition;
  markingRead?: boolean;
}

const HOST_ATTR = 'data-fy1otp-host';
const PASSIVE_HOST_Z_INDEX = '2147483640';
const ACTIVE_HOST_Z_INDEX = '2147483647';
const POPUP_ROLES = new Set(['menu', 'menubar', 'listbox', 'dialog', 'alertdialog', 'tooltip']);

const SHADOW_CSS = `
:host {
  all: initial;
  position: fixed;
  inset: 0;
  pointer-events: none;
  z-index: ${PASSIVE_HOST_Z_INDEX};
  font-family: 'Segoe UI', -apple-system, BlinkMacSystemFont, 'PingFang SC', 'Microsoft YaHei', sans-serif;
  font-size: 13px;
  line-height: 1.45;
  color: var(--ink);
  -webkit-font-smoothing: antialiased;
  --surface: #ffffff;
  --surface-subtle: #f8fafc;
  --surface-hover: #eef2f6;
  --border: #e2e8f0;
  --border-strong: #cbd5e1;
  --ink: #0d1017;
  --ink-muted: #475569;
  --ink-faint: #64748b;
  --accent: #0369a1;
  --accent-strong: #0284c7;
  --accent-soft: #e0f2fe;
  --accent-border: #7dd3fc;
  --brand-dot: #0284c7;
  --sms-bg: #dcfce7;
  --sms-fg: #15803d;
  --read-hover-bg: #ecfdf5;
  --read-hover-border: #86efac;
  --read-hover-fg: #15803d;
  --read-active-bg: #dcfce7;
  --read-active-border: #4ade80;
  --read-active-fg: #166534;
  --warn-bg: #fef3c7;
  --warn-fg: #b45309;
  --warn-border: #fcd34d;
  --toast-bg: #121620;
  --toast-fg: #f8fafc;
  --toast-btn-bg: #38bdf8;
  --toast-btn-fg: #090d14;
  --pill-shadow: 0 1px 3px rgba(13, 16, 23, 0.12);
  --float-shadow: 0 16px 38px rgba(13, 16, 23, 0.16), 0 2px 6px rgba(13, 16, 23, 0.06);
}
:host([data-elevated="true"]) {
  z-index: ${ACTIVE_HOST_Z_INDEX};
}
*, *::before, *::after { box-sizing: border-box; }

.trigger-btn {
  position: fixed;
  pointer-events: auto;
  display: inline-flex;
  align-items: center;
  justify-content: center;
  width: 26px;
  height: 24px;
  padding: 0;
  border-radius: 999px;
  border: 1px solid var(--border-strong);
  background: var(--surface);
  color: var(--ink);
  box-shadow: var(--pill-shadow);
  cursor: pointer;
  transition: border-color 120ms, background-color 120ms;
  user-select: none;
}
.trigger-btn:hover {
  border-color: var(--accent-strong);
  background: var(--surface-hover);
}
.trigger-btn:focus-visible {
  outline: 2px solid var(--accent-strong);
  outline-offset: 2px;
}
.brand-dot {
  fill: var(--brand-dot);
  transition: fill 120ms;
}
.brand-dot.online { fill: #0284c7; }
.brand-dot.unread { fill: #f97316; }
.brand-dot.warning { fill: #d97706; }
.brand-dot.disconnected { fill: #dc2626; }

.dropdown {
  position: fixed;
  pointer-events: auto;
  width: 328px;
  max-width: calc(100vw - 16px);
  background: var(--surface);
  border: 1px solid var(--border);
  border-radius: 12px;
  box-shadow: var(--float-shadow);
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
.cand-row {
  width: 100%;
  display: flex;
  align-items: center;
  gap: 6px;
  padding: 3px 5px 3px 3px;
  border: 1px solid transparent;
  border-radius: 8px;
  background: transparent;
  transition: background-color 100ms, border-color 100ms;
}
.cand-row:hover, .cand-row.active {
  background: var(--surface-hover);
}
.cand-row.active {
  border-color: var(--border-strong);
}
.cand-main {
  flex: 1;
  min-width: 0;
  display: flex;
  align-items: center;
  gap: 10px;
  padding: 6px 4px 6px 7px;
  border: none;
  border-radius: 6px;
  background: transparent;
  color: var(--ink);
  text-align: left;
  cursor: pointer;
}
.cand-main:focus-visible {
  outline: 2px solid var(--accent-strong);
  outline-offset: -2px;
}
.cand-read-btn {
  width: 28px;
  height: 28px;
  flex-shrink: 0;
  border-radius: 7px;
  border: 1px solid var(--border);
  background: var(--surface-subtle);
  color: var(--ink-muted);
  box-shadow: 0 1px 1px rgba(13, 16, 23, 0.04);
  display: inline-flex;
  align-items: center;
  justify-content: center;
  cursor: pointer;
  touch-action: manipulation;
  transition: background-color 120ms, border-color 120ms, color 120ms, box-shadow 120ms, transform 120ms;
}
.cand-row:hover .cand-read-btn,
.cand-row.active .cand-read-btn {
  background: var(--surface);
  border-color: var(--border-strong);
  color: var(--ink-muted);
  box-shadow: 0 1px 2px rgba(13, 16, 23, 0.06);
}
.cand-row .cand-read-btn:hover,
.cand-read-btn:hover {
  background: var(--read-hover-bg);
  border-color: var(--read-hover-border);
  color: var(--read-hover-fg);
  box-shadow: 0 1px 2px rgba(21, 128, 61, 0.12);
}
.cand-row .cand-read-btn:active:not(:disabled),
.cand-read-btn:active:not(:disabled) {
  background: var(--read-active-bg);
  border-color: var(--read-active-border);
  color: var(--read-active-fg);
  transform: scale(0.95);
}
.cand-read-btn:focus-visible {
  outline: 2px solid var(--accent-strong);
  outline-offset: 1px;
}
.cand-row .cand-read-btn:disabled,
.cand-read-btn:disabled {
  opacity: 0.45;
  cursor: not-allowed;
  background: var(--surface-subtle);
  border-color: var(--border);
  color: var(--ink-faint);
  box-shadow: none;
  transform: none;
}
.cand-icon {
  width: 32px;
  height: 32px;
  border-radius: 8px;
  display: inline-flex;
  align-items: center;
  justify-content: center;
  flex-shrink: 0;
  background: var(--accent-soft);
  color: var(--accent);
}
.cand-icon.sms {
  background: var(--sms-bg);
  color: var(--sms-fg);
}
.cand-icon.spam {
  background: var(--warn-bg);
  color: var(--warn-fg);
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
  color: var(--ink);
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
  background: var(--accent-soft);
  color: var(--accent);
  border: 1px solid var(--accent-border);
}
.cand-badge.brand {
  background: var(--surface-subtle);
  color: var(--ink-muted);
  border: 1px solid var(--border);
}
.cand-badge.sim {
  background: var(--warn-bg);
  color: var(--warn-fg);
}
.cand-badge.spam {
  background: var(--warn-bg);
  color: var(--warn-fg);
  border: 1px solid var(--warn-border);
}
.cand-sub {
  display: flex;
  align-items: center;
  gap: 6px;
  font-size: 12px;
  color: var(--ink-faint);
  min-width: 0;
}
.cand-mask {
  font-family: 'Cascadia Mono', 'JetBrains Mono', ui-monospace, Consolas, monospace;
  font-variant-numeric: tabular-nums;
  font-weight: 700;
  letter-spacing: 0.04em;
  color: var(--ink);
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
  color: var(--ink-faint);
  flex-shrink: 0;
}

.empty-box {
  padding: 16px 14px;
  color: var(--ink-muted);
  font-size: 12.5px;
  display: flex;
  flex-direction: column;
  gap: 4px;
}
.empty-title {
  font-weight: 600;
  color: var(--ink);
}
.empty-sub {
  color: var(--ink-faint);
  font-size: 12px;
  line-height: 1.55;
}
.empty-actions {
  display: flex;
  align-items: center;
  gap: 8px;
  margin-top: 6px;
  flex-wrap: wrap;
}
.empty-btn {
  border: 1px solid var(--border-strong);
  border-radius: 7px;
  background: var(--surface);
  color: var(--ink);
  padding: 5px 10px;
  font-size: 12px;
  font-weight: 500;
  cursor: pointer;
  white-space: nowrap;
  touch-action: manipulation;
  transition: background-color 120ms, border-color 120ms;
}
.empty-btn:hover {
  background: var(--surface-hover);
}
.empty-btn:focus-visible {
  outline: 2px solid var(--accent-strong);
  outline-offset: 2px;
}
.empty-btn-primary {
  background: #121620;
  border-color: #121620;
  color: #ffffff;
  font-weight: 600;
}
.empty-btn-primary:hover {
  background: #1e2536;
  border-color: #1e2536;
}

.dropdown-footer {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  padding: 7px 12px;
  border-top: 1px solid var(--border);
  background: var(--surface-subtle);
}
.footer-status {
  display: flex;
  align-items: center;
  gap: 6px;
  font-size: 11.5px;
  color: var(--ink-faint);
  min-width: 0;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.status-dot {
  width: 7px;
  height: 7px;
  border-radius: 999px;
  background: #22c55e;
  flex-shrink: 0;
}
.status-dot.warn { background: #f59e0b; }
.status-dot.err { background: #ef4444; }

.footer-actions {
  display: flex;
  align-items: center;
  gap: 6px;
  flex-shrink: 0;
}
.footer-read-all-btn {
  height: 28px;
  padding: 0 8px;
  border-radius: 7px;
  border: 1px solid var(--border-strong);
  background: var(--surface);
  color: var(--ink-muted);
  font-size: 11.5px;
  font-weight: 500;
  white-space: nowrap;
  display: inline-flex;
  align-items: center;
  gap: 4px;
  cursor: pointer;
  touch-action: manipulation;
  transition: background-color 120ms, color 120ms, border-color 120ms;
}
.footer-read-all-btn:hover {
  background: var(--surface-hover);
  color: var(--ink);
}
.footer-read-all-btn:focus-visible {
  outline: 2px solid var(--accent-strong);
  outline-offset: 2px;
}
.footer-read-all-btn:disabled {
  opacity: 0.55;
  cursor: not-allowed;
}

.gear-btn {
  width: 28px;
  height: 28px;
  border-radius: 7px;
  border: 1px solid var(--border-strong);
  background: var(--surface);
  color: var(--ink-muted);
  display: inline-flex;
  align-items: center;
  justify-content: center;
  cursor: pointer;
  flex-shrink: 0;
  touch-action: manipulation;
  transition: background-color 120ms, color 120ms, border-color 120ms;
}
.gear-btn:hover {
  background: var(--surface-hover);
  color: var(--ink);
}
.gear-btn:focus-visible {
  outline: 2px solid var(--accent-strong);
  outline-offset: 2px;
}

@media (prefers-reduced-motion: reduce) {
  .trigger-btn,
  .cand-row,
  .cand-read-btn,
  .footer-read-all-btn,
  .gear-btn {
    transition: none;
  }
  .cand-row .cand-read-btn:active:not(:disabled),
  .cand-read-btn:active:not(:disabled) {
    transform: none;
  }
}

.toast {
  position: fixed;
  right: 16px;
  bottom: 16px;
  pointer-events: auto;
  max-width: 340px;
  background: var(--toast-bg);
  color: var(--toast-fg);
  border: 1px solid rgba(255, 255, 255, 0.1);
  border-radius: 10px;
  padding: 10px 12px;
  box-shadow: var(--float-shadow);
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
  border: none;
  background: var(--toast-btn-bg);
  color: var(--toast-btn-fg);
  border-radius: 6px;
  padding: 4px 10px;
  font-size: 12px;
  font-weight: 600;
  cursor: pointer;
  white-space: nowrap;
}
.toast-action:hover { opacity: 0.92; }
.toast-close {
  border: none;
  background: transparent;
  color: #94a3b8;
  font-size: 15px;
  line-height: 1;
  cursor: pointer;
  padding: 2px 4px;
}
.toast-close:hover { color: #ffffff; }
`;

function svgBrandMark(size: number, status: ExtensionIndicatorStatus = 'online'): SVGSVGElement {
  const ns = 'http://www.w3.org/2000/svg';
  const svg = document.createElementNS(ns, 'svg');
  svg.setAttribute('width', String(size));
  svg.setAttribute('height', String(size));
  svg.setAttribute('viewBox', '0 0 24 24');
  svg.setAttribute('fill', 'none');
  svg.setAttribute('aria-hidden', 'true');

  const p1 = document.createElementNS(ns, 'path');
  p1.setAttribute('d', 'M4 6.8C4 5.8 4.8 5 5.8 5H17.5C18.6 5 19.2 6.3 18.5 7.1L16.2 9.8H5.8C4.8 9.8 4 9 4 8V6.8Z');
  p1.setAttribute('fill', 'currentColor');

  const p2 = document.createElementNS(ns, 'path');
  p2.setAttribute('d', 'M4 13.8C4 12.8 4.8 12 5.8 12H13.4C14.5 12 15.1 13.2 14.4 14.1L12.1 17.1C11.7 17.7 11 18 10.3 18H5.8C4.8 18 4 17.2 4 16.2V13.8Z');
  p2.setAttribute('fill', 'currentColor');
  p2.setAttribute('fill-opacity', '0.78');

  const c = document.createElementNS(ns, 'circle');
  c.setAttribute('cx', '17.8');
  c.setAttribute('cy', '16.2');
  c.setAttribute('r', '2.8');
  c.setAttribute('class', `brand-dot ${status}`);

  svg.append(p1, p2, c);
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

function svgCheck(): SVGSVGElement {
  const ns = 'http://www.w3.org/2000/svg';
  const svg = document.createElementNS(ns, 'svg');
  svg.setAttribute('width', '14');
  svg.setAttribute('height', '14');
  svg.setAttribute('viewBox', '0 0 24 24');
  svg.setAttribute('fill', 'none');
  svg.setAttribute('stroke', 'currentColor');
  svg.setAttribute('stroke-width', '2.15');
  svg.setAttribute('stroke-linecap', 'round');
  svg.setAttribute('stroke-linejoin', 'round');
  svg.setAttribute('aria-hidden', 'true');
  const p = document.createElementNS(ns, 'path');
  p.setAttribute('d', 'M20 6 9 17l-5-5');
  svg.appendChild(p);
  return svg;
}

function svgCheckCheck(): SVGSVGElement {
  const ns = 'http://www.w3.org/2000/svg';
  const svg = document.createElementNS(ns, 'svg');
  svg.setAttribute('width', '13');
  svg.setAttribute('height', '13');
  svg.setAttribute('viewBox', '0 0 24 24');
  svg.setAttribute('fill', 'none');
  svg.setAttribute('stroke', 'currentColor');
  svg.setAttribute('stroke-width', '2');
  svg.setAttribute('stroke-linecap', 'round');
  svg.setAttribute('stroke-linejoin', 'round');
  svg.setAttribute('aria-hidden', 'true');
  for (const d of ['M18 6 7 17l-5-5', 'm22 10-7.5 7.5L13 16']) {
    const p = document.createElementNS(ns, 'path');
    p.setAttribute('d', d);
    svg.appendChild(p);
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
  if (sec >= 3600) {
    const h = Math.floor(sec / 3600);
    const m = Math.floor((sec % 3600) / 60);
    const s = sec % 60;
    return `${h}:${String(m).padStart(2, '0')}:${String(s).padStart(2, '0')}`;
  }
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

function clampCoord(v: number, limit: number): number {
  if (limit <= 1) return 0;
  return Math.max(0, Math.min(Math.round(v), limit - 1));
}

function shadowAwareContains(ancestor: Element, node: Element): boolean {
  let cur: Node | null = node;
  while (cur) {
    if (ancestor.contains(cur)) return true;
    const root = cur.getRootNode();
    cur = root instanceof ShadowRoot ? root.host : null;
  }
  return false;
}

function isKnownOverlayOrPopupElement(el: Element): boolean {
  const tag = el.tagName.toLowerCase();
  if (tag === 'iframe' || tag === 'dialog' || tag === 'object' || tag === 'embed') {
    return true;
  }
  if (tag.startsWith('com-1password-') || tag.startsWith('bw-') || tag.startsWith('dashlane-')) {
    return true;
  }
  if (
    el.hasAttribute('data-1p-menu') ||
    el.hasAttribute('data-bw-inline-menu-list') ||
    el.hasAttribute('data-bw-inline-menu') ||
    el.hasAttribute('data-lastpass-icon-root') ||
    el.hasAttribute('data-lastpass-root') ||
    el.hasAttribute('popover')
  ) {
    return true;
  }
  const role = (el.getAttribute('role') || '').trim().toLowerCase();
  return POPUP_ROLES.has(role);
}

function isFloatingPositionedElement(el: Element): boolean {
  const pos = window.getComputedStyle(el).position;
  return pos === 'fixed' || pos === 'sticky' || pos === 'absolute';
}

function isOwnTargetHit(el: Element, target: OTPTarget): boolean {
  if (el === target.primary || el === target.anchorElement) return true;
  for (const inp of target.inputs) {
    if (el === inp) return true;
  }
  if (el.shadowRoot && shadowAwareContains(el, target.primary)) {
    return true;
  }
  return false;
}

function getHitStackAt(x: number, y: number, overlayHost: Element | null, target: OTPTarget): Element[] {
  if (typeof document.elementsFromPoint !== 'function') return [];
  const raw = document.elementsFromPoint(x, y);
  if (!Array.isArray(raw) || raw.length === 0) return [];
  const out: Element[] = [];
  for (const el of raw) {
    if (!el || el === overlayHost || el.hasAttribute?.(HOST_ATTR)) continue;
    if (
      el.shadowRoot &&
      shadowAwareContains(el, target.primary) &&
      typeof el.shadowRoot.elementsFromPoint === 'function'
    ) {
      const inner = el.shadowRoot.elementsFromPoint(x, y);
      if (Array.isArray(inner) && inner.length > 0) {
        for (const innerEl of inner) {
          if (innerEl && innerEl !== el) out.push(innerEl);
        }
      }
    }
    out.push(el);
  }
  return out;
}

function isPointInsideTarget(x: number, y: number, target: OTPTarget, targetRect: DOMRect): boolean {
  if (target.kind === 'segmented' && target.inputs.length > 0) {
    for (const inp of target.inputs) {
      const r = inp.getBoundingClientRect();
      if (r.width > 0 && r.height > 0 && x >= r.left && x <= r.right && y >= r.top && y <= r.bottom) {
        return true;
      }
    }
    return false;
  }
  return x >= targetRect.left && x <= targetRect.right && y >= targetRect.top && y <= targetRect.bottom;
}

function isExteriorHitStackOccluded(hits: Element[], target: OTPTarget): boolean {
  if (hits.length === 0) return false;
  const topEl = hits[0];
  const targetRef: Element = target.anchorElement || target.primary;
  let cur: Element | null = topEl;
  while (cur && cur !== document.documentElement && !shadowAwareContains(cur, targetRef)) {
    if (isKnownOverlayOrPopupElement(cur) || isFloatingPositionedElement(cur)) {
      return true;
    }
    cur = cur.parentElement;
  }
  return false;
}

function isInteriorHitStackOccluded(hits: Element[], target: OTPTarget): boolean {
  if (hits.length === 0) return false;
  const targetRef: Element = target.anchorElement || target.primary;
  const targetIdx = hits.findIndex((el) => isOwnTargetHit(el, target));
  if (targetIdx === -1) {
    return true;
  }
  for (let i = 0; i < targetIdx; i++) {
    const frontEl = hits[i];
    let cur: Element | null = frontEl;
    let hitPopup = false;
    while (cur && cur !== document.documentElement && !shadowAwareContains(cur, targetRef)) {
      if (isKnownOverlayOrPopupElement(cur) || isFloatingPositionedElement(cur)) {
        hitPopup = true;
        break;
      }
      cur = cur.parentElement;
    }
    if (hitPopup) return true;

    if (
      frontEl.tagName === 'LABEL' &&
      ((frontEl as HTMLLabelElement).control === target.primary || frontEl.contains(target.primary))
    ) {
      continue;
    }

    if (
      target.anchorElement &&
      target.anchorElement.contains(frontEl) &&
      !isKnownOverlayOrPopupElement(frontEl)
    ) {
      continue;
    }

    return true;
  }
  return false;
}

/**
 * Checks via multi-point viewport hit-testing (`document.elementsFromPoint`) whether
 * the passive inline trigger pill or its underlying OTP input is covered by a floating
 * layer (1Password / Bitwarden menu, site autocomplete popup, modal, sticky header, etc.).
 */
export function isTriggerOccluded(
  target: OTPTarget,
  targetRect: DOMRect,
  pillRect: DOMRect,
  overlayHost: Element | null = null
): boolean {
  if (typeof document === 'undefined' || typeof document.elementsFromPoint !== 'function') {
    return false;
  }
  const vw = window.innerWidth;
  const vh = window.innerHeight;
  if (
    vw <= 0 ||
    vh <= 0 ||
    targetRect.width <= 0 ||
    targetRect.height <= 0 ||
    pillRect.width <= 0 ||
    pillRect.height <= 0
  ) {
    return false;
  }

  const pillCy = clampCoord(pillRect.top + pillRect.height / 2, vh);
  const pillLeftEdgeX = clampCoord(pillRect.left + 4, vw);
  const pillCenterX = clampCoord(pillRect.left + pillRect.width / 2, vw);
  const pillRightEdgeX = clampCoord(pillRect.left + Math.max(4, pillRect.width - 4), vw);

  let anchorBoxRect = targetRect;
  if (target.kind === 'segmented' && target.inputs.length > 0) {
    let bestDist = Infinity;
    for (const inp of target.inputs) {
      const r = inp.getBoundingClientRect();
      if (r.width <= 0 || r.height <= 0) continue;
      const dist = Math.abs(r.left + r.width / 2 - pillCenterX);
      if (dist < bestDist) {
        bestDist = dist;
        anchorBoxRect = r;
      }
    }
  }
  const anchorX = clampCoord(anchorBoxRect.left + anchorBoxRect.width / 2, vw);
  const anchorY = clampCoord(anchorBoxRect.top + anchorBoxRect.height / 2, vh);

  const rawPoints: Array<{ x: number; y: number; forceInterior: boolean }> = [
    { x: pillLeftEdgeX, y: pillCy, forceInterior: false },
    { x: pillCenterX, y: pillCy, forceInterior: false },
    { x: pillRightEdgeX, y: pillCy, forceInterior: false },
    { x: anchorX, y: anchorY, forceInterior: true },
  ];

  const seen = new Set<string>();
  for (const pt of rawPoints) {
    const key = `${pt.x},${pt.y},${pt.forceInterior ? 1 : 0}`;
    if (seen.has(key)) continue;
    seen.add(key);

    const hits = getHitStackAt(pt.x, pt.y, overlayHost, target);
    if (hits.length === 0) continue;

    const insideTarget = pt.forceInterior || isPointInsideTarget(pt.x, pt.y, target, targetRect);
    if (insideTarget) {
      if (isInteriorHitStackOccluded(hits, target)) return true;
    } else {
      if (isExteriorHitStackOccluded(hits, target)) return true;
    }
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
  private toastEl: HTMLDivElement | null = null;
  private toastTimer: ReturnType<typeof setTimeout> | null = null;
  private ttlTimer: ReturnType<typeof setInterval> | null = null;
  private rafId: number | null = null;
  private activeIdx = 0;

  private state: OverlayRenderState = {
    connectionState: 'disconnected',
    lastError: '',
    showInstallPrompt: false,
    candidates: [],
    target: null,
    dropdownOpen: false,
    triggerPosition: 'auto',
    markingRead: false,
  };

  constructor(callbacks: OverlayCallbacks) {
    this.callbacks = callbacks;
  }

  private syncHostZIndex(): void {
    if (!this.host) return;
    const elevated = this.state.dropdownOpen || Boolean(this.toastEl);
    const nextZ = elevated ? ACTIVE_HOST_Z_INDEX : PASSIVE_HOST_Z_INDEX;
    if (this.host.style.zIndex !== nextZ) {
      this.host.style.zIndex = nextZ;
    }
    if (elevated) {
      this.host.setAttribute('data-elevated', 'true');
    } else {
      this.host.removeAttribute('data-elevated');
    }
  }

  private ensureMounted(): ShadowRoot {
    if (this.shadow && this.host?.isConnected) {
      this.syncHostZIndex();
      return this.shadow;
    }
    // Remove any stale host left over by extension reload.
    document.querySelectorAll(`[${HOST_ATTR}="true"]`).forEach((n) => n.remove());

    const host = document.createElement('div');
    host.setAttribute(HOST_ATTR, 'true');
    host.style.cssText =
      `all: initial; position: fixed; inset: 0; pointer-events: none; z-index: ${PASSIVE_HOST_Z_INDEX};`;
    (document.documentElement || document.body).appendChild(host);

    const shadow = host.attachShadow({ mode: 'closed' });
    const style = document.createElement('style');
    style.textContent = SHADOW_CSS;
    shadow.appendChild(style);

    this.host = host;
    this.shadow = shadow;
    this.syncHostZIndex();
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

  scheduleReposition(): void {
    if (this.rafId !== null) return;
    let finishedSync = false;
    const id = requestAnimationFrame(() => {
      finishedSync = true;
      this.rafId = null;
      this.positionElements();
    });
    if (!finishedSync) {
      this.rafId = id;
    }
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
    closeBtn.setAttribute('aria-label', t('overlayCloseToastAria'));
    closeBtn.textContent = '×';
    closeBtn.addEventListener('click', () => this.clearToast());
    toast.appendChild(closeBtn);

    shadow.appendChild(toast);
    this.toastEl = toast;
    this.syncHostZIndex();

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
    this.syncHostZIndex();
  }

  hideAll(): void {
    this.state = { ...this.state, target: null, dropdownOpen: false };
    this.triggerBtn?.remove();
    this.triggerBtn = null;
    this.dropdownEl?.remove();
    this.dropdownEl = null;
    this.stopTtlTimer();
    this.syncHostZIndex();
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
      this.stopTtlTimer();
      this.syncHostZIndex();
      return;
    }

    const shadow = this.ensureMounted();

    // 1. Trigger Pill
    if (!this.triggerBtn) {
      const btn = document.createElement('button');
      btn.type = 'button';
      btn.className = 'trigger-btn';
      btn.addEventListener('mousedown', (e) => {
        // Prevent blurring the OTP input when clicking the trigger pill.
        e.preventDefault();
      });
      btn.addEventListener('click', (e) => {
        e.preventDefault();
        e.stopPropagation();
        this.state.dropdownOpen = !this.state.dropdownOpen;
        this.renderDropdown();
        this.positionElements();
      });
      shadow.appendChild(btn);
      this.triggerBtn = btn;
    }

    const indicatorStatus = resolveExtensionIndicatorStatus(
      this.state.connectionState,
      this.state.candidates.length
    );
    this.triggerBtn.setAttribute('aria-label', t('overlayTriggerAria'));
    this.triggerBtn.setAttribute('data-status', indicatorStatus);
    this.triggerBtn.title =
      indicatorStatus === 'unread'
        ? t('overlayTriggerUnreadTitle', [this.state.candidates.length])
        : indicatorStatus === 'online'
          ? t('overlayTriggerOnlineTitle')
          : indicatorStatus === 'warning'
            ? t('overlayTriggerWarnTitle')
            : t('overlayTriggerOfflineTitle');
    this.triggerBtn.replaceChildren(svgBrandMark(16, indicatorStatus));

    // 2. Dropdown Card
    this.renderDropdown();
    this.positionElements();

    if (this.state.dropdownOpen && this.state.candidates.length > 0) {
      this.startTtlTimer();
    } else {
      this.stopTtlTimer();
    }
  }

  private renderDropdown(): void {
    if (!this.state.dropdownOpen || !this.state.target) {
      this.dropdownEl?.remove();
      this.dropdownEl = null;
      this.syncHostZIndex();
      return;
    }
    const shadow = this.ensureMounted();
    this.syncHostZIndex();
    if (!this.dropdownEl) {
      const dd = document.createElement('div');
      dd.className = 'dropdown';
      dd.setAttribute('role', 'listbox');
      dd.addEventListener('mousedown', (e) => {
        // Keep focus on target input while interacting with dropdown.
        e.preventDefault();
      });
      shadow.appendChild(dd);
      this.dropdownEl = dd;
    }
    this.dropdownEl.setAttribute('aria-label', t('overlayDropdownAria'));

    this.dropdownEl.replaceChildren();

    if (this.state.candidates.length > 0) {
      const list = document.createElement('div');
      list.className = 'dropdown-list';

      this.state.candidates.forEach((cand, idx) => {
        const row = document.createElement('div');
        row.className = idx === this.activeIdx ? 'cand-row active' : 'cand-row';
        row.setAttribute('role', 'option');
        row.setAttribute('aria-selected', String(idx === this.activeIdx));

        const mainBtn = document.createElement('button');
        mainBtn.type = 'button';
        mainBtn.className = 'cand-main';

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
          spamBadge.textContent = t('badgeSpam');
          top.appendChild(spamBadge);
        }

        if (cand.simulated) {
          const badge = document.createElement('span');
          badge.className = 'cand-badge sim';
          badge.textContent = t('badgeSimulated');
          top.appendChild(badge);
        } else if (cand.matchLevel === 'exact_domain' || cand.matchLevel === 'root_domain') {
          const badge = document.createElement('span');
          badge.className = 'cand-badge match';
          badge.textContent = t('badgeThisSite');
          top.appendChild(badge);
        } else if (cand.matchLevel === 'brand_only') {
          const badge = document.createElement('span');
          badge.className = 'cand-badge brand';
          badge.textContent = t('badgeBrandSimilar');
          top.appendChild(badge);
        }

        const sub = document.createElement('span');
        sub.className = 'cand-sub';

        const mask = document.createElement('span');
        mask.className = 'cand-mask';
        mask.setAttribute('translate', 'no');
        mask.textContent = cand.code;

        const src = document.createElement('span');
        src.className = 'cand-source';
        src.textContent = cand.sourceLabel || (cand.channel === 'sms' ? t('channelSmsLong') : t('channelEmail'));

        const ttl = document.createElement('span');
        ttl.className = 'cand-ttl';
        ttl.setAttribute('data-expires-at', cand.expiresAt);
        ttl.textContent = formatRemaining(cand.expiresAt);

        sub.append(mask, src, ttl);
        body.append(top, sub);
        mainBtn.append(iconWrap, body);

        mainBtn.addEventListener('click', (e) => {
          e.preventDefault();
          e.stopPropagation();
          this.callbacks.onSelectCandidate(cand.id);
        });

        const readBtn = document.createElement('button');
        readBtn.type = 'button';
        readBtn.className = 'cand-read-btn';
        readBtn.title = t('commonMarkRead');
        readBtn.setAttribute('aria-label', t('overlayMarkReadItemAria', [cand.issuer || t('defaultIssuerGeneric')]));
        readBtn.disabled = Boolean(this.state.markingRead);
        readBtn.appendChild(svgCheck());
        readBtn.addEventListener('click', (e) => {
          e.preventDefault();
          e.stopPropagation();
          if (this.state.markingRead) return;
          this.callbacks.onMarkCandidateRead?.(cand.id);
        });

        row.append(mainBtn, readBtn);

        row.addEventListener('mouseenter', () => {
          this.activeIdx = idx;
          Array.from(list.children).forEach((child, ci) => {
            child.classList.toggle('active', ci === idx);
            child.setAttribute('aria-selected', String(ci === idx));
          });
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
        title.textContent = t('overlayEmptyAuthTitle');
        sub.textContent = t('overlayEmptyAuthSub');
      } else if (this.state.connectionState === 'permission_required') {
        title.textContent = t('overlayEmptyPermTitle');
        sub.textContent = t('overlayEmptyPermSub');
      } else if (this.state.connectionState !== 'connected' && this.state.showInstallPrompt) {
        title.textContent = t('overlayEmptyInstallTitle');
        sub.textContent = t('overlayEmptyInstallSub');
      } else if (this.state.connectionState !== 'connected') {
        title.textContent = t('overlayEmptyOfflineTitle');
        sub.textContent = t('overlayEmptyOfflineSub');
      } else {
        title.textContent = t('overlayEmptyConnectedTitle');
        sub.textContent = t('overlayEmptyConnectedSub');
      }
      empty.append(title, sub);

      if (this.state.connectionState !== 'connected' && this.state.showInstallPrompt) {
        const actions = document.createElement('div');
        actions.className = 'empty-actions';

        const guideBtn = document.createElement('button');
        guideBtn.type = 'button';
        guideBtn.className = 'empty-btn empty-btn-primary';
        guideBtn.textContent = t('overlayInstallGuideBtn');
        guideBtn.addEventListener('click', (e) => {
          e.preventDefault();
          e.stopPropagation();
          if (this.callbacks.onOpenWelcome) {
            this.callbacks.onOpenWelcome();
          } else {
            this.callbacks.onOpenOptions();
          }
          this.callbacks.onDismiss();
        });

        const settingsBtn = document.createElement('button');
        settingsBtn.type = 'button';
        settingsBtn.className = 'empty-btn';
        settingsBtn.textContent = t('overlayConnectServerBtn');
        settingsBtn.addEventListener('click', (e) => {
          e.preventDefault();
          e.stopPropagation();
          this.callbacks.onOpenOptions();
          this.callbacks.onDismiss();
        });

        actions.append(guideBtn, settingsBtn);
        empty.appendChild(actions);
      }

      this.dropdownEl.appendChild(empty);
    }

    // Bottom footer bar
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
        ? t('overlayFooterConnected')
        : this.state.connectionState === 'connecting'
          ? t('overlayFooterConnecting')
          : this.state.connectionState === 'auth_required'
            ? t('overlayFooterAuth')
            : t('overlayFooterOffline');
    status.append(sDot, sText);

    const footerActions = document.createElement('div');
    footerActions.className = 'footer-actions';

    if (this.state.candidates.length > 0) {
      const readAllBtn = document.createElement('button');
      readAllBtn.type = 'button';
      readAllBtn.className = 'footer-read-all-btn';
      readAllBtn.disabled = Boolean(this.state.markingRead);
      readAllBtn.title = t('overlayMarkAllReadTitle');
      readAllBtn.appendChild(svgCheckCheck());
      const readAllLabel = document.createElement('span');
      readAllLabel.textContent = this.state.markingRead ? t('commonWorking') : t('commonMarkAllRead');
      readAllBtn.appendChild(readAllLabel);
      readAllBtn.addEventListener('click', (e) => {
        e.preventDefault();
        e.stopPropagation();
        if (this.state.markingRead) return;
        const ids = this.state.candidates.map((c) => c.id);
        if (ids.length > 0) {
          this.callbacks.onMarkAllRead?.(ids);
        }
      });
      footerActions.appendChild(readAllBtn);
    }

    const gearBtn = document.createElement('button');
    gearBtn.type = 'button';
    gearBtn.className = 'gear-btn';
    gearBtn.setAttribute('aria-label', t('overlayOpenSettingsAria'));
    gearBtn.title = t('overlayOpenSettingsTitle');
    gearBtn.appendChild(svgSliders());
    gearBtn.addEventListener('click', (e) => {
      e.preventDefault();
      e.stopPropagation();
      this.callbacks.onOpenOptions();
      this.callbacks.onDismiss();
    });

    footerActions.appendChild(gearBtn);
    footer.append(status, footerActions);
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
    this.syncHostZIndex();
    if (!this.state.target || !this.state.target.primary.isConnected) return;
    const rect = getTargetBoundingRect(this.state.target);
    const vw = window.innerWidth;
    const vh = window.innerHeight;

    // Hide gracefully if target scrolled completely out of viewport.
    if (rect.bottom < 0 || rect.top > vh || rect.right < 0 || rect.left > vw) {
      if (this.triggerBtn) this.triggerBtn.style.display = 'none';
      if (this.dropdownEl) this.dropdownEl.style.display = 'none';
      return;
    }

    if (this.triggerBtn) {
      this.triggerBtn.style.display = 'inline-flex';
      const btnW = this.triggerBtn.offsetWidth || 34;
      const btnH = this.triggerBtn.offsetHeight || 24;
      const left = Math.round(this.computeTriggerLeft(this.state.target, rect, btnW, vw));
      const top = Math.round(Math.max(6, Math.min(rect.top + (rect.height - btnH) / 2, vh - btnH - 6)));
      this.triggerBtn.style.left = `${left}px`;
      this.triggerBtn.style.top = `${top}px`;

      if (!this.state.dropdownOpen) {
        const pillRect = new DOMRect(left, top, btnW, btnH);
        if (isTriggerOccluded(this.state.target, rect, pillRect, this.host)) {
          this.triggerBtn.style.display = 'none';
        }
      }
    }

    const pmMenuBelow = hasPasswordManagerMenuBelow(rect);

    if (this.dropdownEl) {
      this.dropdownEl.style.display = 'flex';
      const ddW = Math.min(328, vw - 16);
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
  }

  private startTtlTimer(): void {
    if (this.ttlTimer !== null) return;
    this.ttlTimer = setInterval(() => {
      this.dropdownEl?.querySelectorAll<HTMLElement>('[data-expires-at]').forEach((node) => {
        const exp = node.getAttribute('data-expires-at');
        if (exp) node.textContent = formatRemaining(exp);
      });
    }, 1000);
  }

  private stopTtlTimer(): void {
    if (this.ttlTimer !== null) {
      clearInterval(this.ttlTimer);
      this.ttlTimer = null;
    }
  }
}
