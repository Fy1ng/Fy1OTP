import { useEffect } from 'react';

export type NonClientRegionKind = 'caption' | 'minimize' | 'maximize' | 'close';

export interface NonClientRectInput {
  kind: NonClientRegionKind;
  left: number;
  top: number;
  right: number;
  bottom: number;
}

export interface PhysicalNonClientRegion {
  kind: NonClientRegionKind;
  left: number;
  top: number;
  right: number;
  bottom: number;
}

interface WailsBridgeWindow extends Window {
  _wails?: {
    invoke?: (msg: string) => void;
    flags?: {
      nonClientRegionTracking?: boolean;
    };
  };
}

const VALID_KINDS = new Set<NonClientRegionKind>(['caption', 'minimize', 'maximize', 'close']);

const REGION_PRIORITY: Record<NonClientRegionKind, number> = {
  caption: 0,
  minimize: 1,
  maximize: 2,
  close: 3,
};

/**
 * Extracts a short test/instance label from custom desktop window titles such as
 * "Fy1OTP [真机联调]" -> "真机联调". Returns null for the standard production title "Fy1OTP".
 */
export function extractCustomWindowBadge(title?: string): string | null {
  const trimmed = (title ?? '').trim();
  if (!trimmed || trimmed.toLowerCase() === 'fy1otp') {
    return null;
  }
  const bracketed = trimmed.match(/^fy1otp\s*[\[(【](.+?)[\])】]$/i);
  if (bracketed && bracketed[1].trim()) {
    return bracketed[1].trim();
  }
  const dashed = trimmed.match(/^fy1otp\s*[-·—:]\s*(.+)$/i);
  if (dashed && dashed[1].trim()) {
    return dashed[1].trim();
  }
  return trimmed;
}

/**
 * Pure geometry normalizer for Wails v3.2.0 Windows non-client hit-testing.
 * - Returns an empty list while a modal backdrop is active so clicks over modals never drag or hit buttons behind.
 * - Converts CSS pixel rectangles to physical pixel bounds using devicePixelRatio.
 * - Always emits caption regions before caption-button regions (Wails resolves overlapping rects last-wins).
 */
export function buildNonClientRegions(
  inputs: readonly NonClientRectInput[],
  devicePixelRatio: number,
  blockedByModal: boolean
): PhysicalNonClientRegion[] {
  if (blockedByModal) {
    return [];
  }
  const scale = Number.isFinite(devicePixelRatio) && devicePixelRatio > 0 ? devicePixelRatio : 1;
  const out: PhysicalNonClientRegion[] = [];

  for (const item of inputs) {
    if (!VALID_KINDS.has(item.kind)) continue;
    if (
      !Number.isFinite(item.left) ||
      !Number.isFinite(item.top) ||
      !Number.isFinite(item.right) ||
      !Number.isFinite(item.bottom)
    ) {
      continue;
    }
    const left = Math.floor(item.left * scale);
    const top = Math.floor(item.top * scale);
    const right = Math.ceil(item.right * scale);
    const bottom = Math.ceil(item.bottom * scale);
    if (right <= left || bottom <= top) continue;
    out.push({ kind: item.kind, left, top, right, bottom });
  }

  out.sort((a, b) => REGION_PRIORITY[a.kind] - REGION_PRIORITY[b.kind]);
  return out;
}

function isElementVisible(el: HTMLElement): boolean {
  const st = window.getComputedStyle(el);
  return st.display !== 'none' && st.visibility !== 'hidden' && st.opacity !== '0';
}

/**
 * Reports `[data-nc-region="caption|minimize|maximize|close"]` rectangles to Wails v3.2.0
 * on Windows (`wails:non-client-region:` IPC), unlocking native dragging, Aero Snap,
 * double-click maximize, right-click system menu, and Win11 Snap Layouts on hover.
 */
export function useNonClientRegions(enabled: boolean, depsKey: string): void {
  useEffect(() => {
    if (!enabled) return;

    let rafId: number | null = null;
    let lastPayload = '';

    const getInvoke = () => (window as WailsBridgeWindow)._wails?.invoke;

    const pushNow = () => {
      rafId = null;
      const invoke = getInvoke();
      if (typeof invoke !== 'function') return;

      const blockedByModal = document.querySelector('.modal-backdrop') !== null;
      const inputs: NonClientRectInput[] = [];
      if (!blockedByModal) {
        const nodes = document.querySelectorAll<HTMLElement>('[data-nc-region]');
        for (const el of nodes) {
          const kind = el.dataset.ncRegion as NonClientRegionKind | undefined;
          if (!kind || !VALID_KINDS.has(kind) || !isElementVisible(el)) continue;
          const rect = el.getBoundingClientRect();
          if (rect.width <= 0 || rect.height <= 0) continue;
          inputs.push({
            kind,
            left: rect.left,
            top: rect.top,
            right: rect.right,
            bottom: rect.bottom,
          });
        }
      }

      const regions = buildNonClientRegions(inputs, window.devicePixelRatio || 1, blockedByModal);
      const payload = JSON.stringify({ version: 1, regions });
      if (payload === lastPayload) return;
      lastPayload = payload;
      invoke('wails:non-client-region:' + payload);
    };

    const schedule = () => {
      if (rafId !== null) return;
      rafId = window.requestAnimationFrame(pushNow);
    };

    const onRuntimeReady = () => {
      lastPayload = '';
      schedule();
    };

    window.addEventListener('wails:runtime-config-ready', onRuntimeReady);
    window.addEventListener('resize', schedule, { passive: true });
    window.visualViewport?.addEventListener('resize', schedule, { passive: true });

    let ro: ResizeObserver | null = null;
    if (typeof ResizeObserver !== 'undefined') {
      ro = new ResizeObserver(schedule);
      ro.observe(document.documentElement);
    }

    const mo = new MutationObserver(schedule);
    mo.observe(document.body, { childList: true, subtree: true, attributes: true, attributeFilter: ['data-nc-region', 'class', 'style'] });

    // Initial push + short follow-up in case Wails injects window._wails slightly after first paint.
    schedule();
    const fallbackTimer = window.setTimeout(schedule, 150);

    return () => {
      window.clearTimeout(fallbackTimer);
      window.removeEventListener('wails:runtime-config-ready', onRuntimeReady);
      window.removeEventListener('resize', schedule);
      window.visualViewport?.removeEventListener('resize', schedule);
      ro?.disconnect();
      mo.disconnect();
      if (rafId !== null) {
        window.cancelAnimationFrame(rafId);
      }
      const invoke = getInvoke();
      if (typeof invoke === 'function') {
        invoke('wails:non-client-region:' + JSON.stringify({ version: 1, regions: [] }));
      }
    };
  }, [enabled, depsKey]);
}
