import { afterEach, describe, expect, it, vi } from 'vitest';
import { OTPOverlay } from '../src/content/overlay';
import type { OTPTarget } from '../src/content/detector';
import {
  getActionIconPaths,
  resolveExtensionIndicatorStatus,
  type ExtensionIndicatorStatus,
} from '../src/shared/status-indicator';
import type { DesensitizedCandidate } from '../src/shared/types';

function makeCandidate(id = 'otp-1'): DesensitizedCandidate {
  return {
    id,
    channel: 'sms',
    issuer: 'GitHub',
    sourceLabel: 'Android 手机',
    code: '482916',
    codeLength: 6,
    compactLength: 6,
    receivedAt: new Date().toISOString(),
    expiresAt: new Date(Date.now() + 300_000).toISOString(),
    matchLevel: 'exact_domain',
    autoFillTrusted: true,
    simulated: false,
    fromSpam: false,
  };
}

describe('Extension tray-matching 4-state indicator', () => {
  afterEach(() => {
    vi.restoreAllMocks();
    document.body.innerHTML = '';
    document.querySelectorAll('[data-fy1otp-host="true"]').forEach((n) => n.remove());
  });

  it('matches canonical desktop tray priority: disconnected > unread > warning > online', () => {
    expect(resolveExtensionIndicatorStatus('disconnected', 0)).toBe('disconnected');
    expect(resolveExtensionIndicatorStatus('disconnected', 3)).toBe('disconnected');

    expect(resolveExtensionIndicatorStatus('connected', 1)).toBe('unread');
    expect(resolveExtensionIndicatorStatus('connecting', 2)).toBe('unread');
    expect(resolveExtensionIndicatorStatus('auth_required', 1)).toBe('unread');
    expect(resolveExtensionIndicatorStatus('permission_required', 1)).toBe('unread');

    expect(resolveExtensionIndicatorStatus('connecting', 0)).toBe('warning');
    expect(resolveExtensionIndicatorStatus('auth_required', 0)).toBe('warning');
    expect(resolveExtensionIndicatorStatus('permission_required', 0)).toBe('warning');

    expect(resolveExtensionIndicatorStatus('connected', 0)).toBe('online');
  });

  it('maps every status to its canonical 16/32/48px toolbar icon paths', () => {
    expect(getActionIconPaths('online')).toEqual({
      16: 'icons/icon16.png',
      32: 'icons/icon32.png',
      48: 'icons/icon48.png',
    });
    expect(getActionIconPaths('unread')).toEqual({
      16: 'icons/icon-unread-16.png',
      32: 'icons/icon-unread-32.png',
      48: 'icons/icon-unread-48.png',
    });
    expect(getActionIconPaths('warning')).toEqual({
      16: 'icons/icon-warning-16.png',
      32: 'icons/icon-warning-32.png',
      48: 'icons/icon-warning-48.png',
    });
    expect(getActionIconPaths('disconnected')).toEqual({
      16: 'icons/icon-disconnected-16.png',
      32: 'icons/icon-disconnected-32.png',
      48: 'icons/icon-disconnected-48.png',
    });
  });

  it('renders single brand mark with tray-matching dot class and zero redundant trigger-dot in Shadow DOM', () => {
    let capturedShadow: ShadowRoot | null = null;
    const origAttach = Element.prototype.attachShadow;
    vi.spyOn(Element.prototype, 'attachShadow').mockImplementation(function (
      this: Element,
      init: ShadowRootInit
    ) {
      const sr = origAttach.call(this, init);
      capturedShadow = sr;
      return sr;
    });

    const input = document.createElement('input');
    input.type = 'text';
    document.body.appendChild(input);
    vi.spyOn(input, 'getBoundingClientRect').mockReturnValue(new DOMRect(100, 100, 240, 38));

    const target: OTPTarget = {
      kind: 'single',
      primary: input,
      inputs: [input],
      form: null,
      score: 10,
      autoFillEligible: true,
      isOverlayInput: false,
    };

    const overlay = new OTPOverlay({
      onSelectCandidate: () => {},
      onOpenOptions: () => {},
      onDismiss: () => {},
    });

    const assertState = (
      connectionState: 'connected' | 'connecting' | 'auth_required' | 'disconnected',
      candidates: DesensitizedCandidate[],
      expected: ExtensionIndicatorStatus
    ) => {
      overlay.update({ target, connectionState, candidates, dropdownOpen: false });
      const btn = capturedShadow!.querySelector<HTMLButtonElement>('.trigger-btn')!;
      expect(btn).not.toBeNull();
      expect(btn.getAttribute('data-status')).toBe(expected);
      expect(btn.querySelector('.trigger-dot')).toBeNull();
      const dot = btn.querySelector('.brand-dot');
      expect(dot).not.toBeNull();
      expect(dot!.getAttribute('class')).toBe(`brand-dot ${expected}`);
    };

    assertState('connected', [], 'online');
    assertState('connected', [makeCandidate()], 'unread');
    assertState('connecting', [], 'warning');
    assertState('auth_required', [], 'warning');
    assertState('disconnected', [makeCandidate()], 'disconnected');

    overlay.destroy();
  });
});
