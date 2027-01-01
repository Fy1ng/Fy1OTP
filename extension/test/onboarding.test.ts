import { afterEach, describe, expect, it, vi } from 'vitest';
import { detectOTPTargetForElement } from '../src/content/detector';
import { OTPOverlay } from '../src/content/overlay';
import { setActiveLanguage } from '../src/shared/i18n';
import {
  detectDownloadRegion,
  getDownloadLinks,
  GITCODE_RELEASES_URL,
  GITCODE_REPO_URL,
  GITHUB_RELEASES_URL,
  GITHUB_REPO_URL,
  inferLegacyAlreadyConnected,
  isDefaultLocalServerUrl,
  shouldOpenWelcomeOnInstall,
  shouldShowClientInstallPrompt,
} from '../src/shared/onboarding';
import { loadOnboardingState, updateOnboardingState } from '../src/shared/storage';
import { DEFAULT_SETTINGS } from '../src/shared/types';

describe('onboarding region routing (zero-network timezone detection)', () => {
  it('routes China mainland timezones to GitCode primary + GitHub mirror', () => {
    for (const tz of ['Asia/Shanghai', 'Asia/Chongqing', 'Asia/Harbin', 'Asia/Urumqi', 'PRC', 'asia/shanghai']) {
      expect(detectDownloadRegion(tz), `expected cn for ${tz}`).toBe('cn');
    }
    const links = getDownloadLinks('cn');
    expect(links).toEqual({
      region: 'cn',
      primaryProvider: 'gitcode',
      primaryUrl: GITCODE_RELEASES_URL,
      altProvider: 'github',
      altUrl: GITHUB_RELEASES_URL,
      docsUrl: GITCODE_REPO_URL,
    });
  });

  it('routes non-mainland and invalid/empty timezones to GitHub primary + GitCode mirror', () => {
    for (const tz of [
      'Asia/Hong_Kong',
      'Asia/Taipei',
      'Asia/Tokyo',
      'Asia/Singapore',
      'America/Los_Angeles',
      'Europe/London',
      'UTC',
      'Invalid/Zone',
    ]) {
      expect(detectDownloadRegion(tz), `expected global for ${tz}`).toBe('global');
    }
    const links = getDownloadLinks('global');
    expect(links).toEqual({
      region: 'global',
      primaryProvider: 'github',
      primaryUrl: GITHUB_RELEASES_URL,
      altProvider: 'gitcode',
      altUrl: GITCODE_RELEASES_URL,
      docsUrl: GITHUB_REPO_URL,
    });
  });
});

describe('client install prompt & welcome auto-open gating', () => {
  it('shows install prompt ONLY when disconnected, never connected before, and targeting default local port', () => {
    expect(
      shouldShowClientInstallPrompt({
        connectionState: 'disconnected',
        hasEverConnected: false,
        serverUrl: 'http://127.0.0.1:18492',
      })
    ).toBe(true);

    expect(
      shouldShowClientInstallPrompt({
        connectionState: 'disconnected',
        hasEverConnected: false,
        serverUrl: 'http://localhost:18492/',
      })
    ).toBe(true);

    // Once connected at least once, never prompts to install client again even when offline
    expect(
      shouldShowClientInstallPrompt({
        connectionState: 'disconnected',
        hasEverConnected: true,
        serverUrl: 'http://127.0.0.1:18492',
      })
    ).toBe(false);

    // Non-disconnected states must never show install prompt
    for (const state of ['connecting', 'connected', 'auth_required', 'permission_required'] as const) {
      expect(
        shouldShowClientInstallPrompt({
          connectionState: state,
          hasEverConnected: false,
          serverUrl: 'http://127.0.0.1:18492',
        })
      ).toBe(false);
    }

    // Custom LAN, remote HTTPS, or non-default port must show regular offline diagnostics instead
    for (const url of [
      'http://192.168.1.10:18492',
      'https://otp.example.com',
      'http://127.0.0.1:19999',
      'not-a-url',
    ]) {
      expect(isDefaultLocalServerUrl(url)).toBe(false);
      expect(
        shouldShowClientInstallPrompt({
          connectionState: 'disconnected',
          hasEverConnected: false,
          serverUrl: url,
        })
      ).toBe(false);
    }
  });

  it('opens welcome page strictly once on fresh install and never on updates', () => {
    expect(shouldOpenWelcomeOnInstall({ reason: 'install' }, false)).toBe(true);
    expect(shouldOpenWelcomeOnInstall({ reason: 'install' }, true)).toBe(false);
    expect(shouldOpenWelcomeOnInstall({ reason: 'update' }, false)).toBe(false);
    expect(shouldOpenWelcomeOnInstall({ reason: 'chrome_update' }, false)).toBe(false);
    expect(shouldOpenWelcomeOnInstall(undefined, false)).toBe(false);
  });

  it('infers already-onboarded state for legacy users with customized settings while keeping fresh installs clean', () => {
    expect(inferLegacyAlreadyConnected(undefined)).toBe(false);
    expect(inferLegacyAlreadyConnected({})).toBe(false);
    expect(inferLegacyAlreadyConnected({ ...DEFAULT_SETTINGS })).toBe(false);
    expect(inferLegacyAlreadyConnected({ serverUrl: 'http://192.168.1.10:18492' })).toBe(true);
    expect(inferLegacyAlreadyConnected({ autofillMode: 'auto' })).toBe(true);
    expect(inferLegacyAlreadyConnected({ disabledHosts: ['bank.example.com'] })).toBe(true);
    expect(inferLegacyAlreadyConnected({ trustedAnyOtpOrigins: ['https://sso.example.edu'] })).toBe(true);
    expect(inferLegacyAlreadyConnected({ autoCopyNewOtp: true })).toBe(true);
  });
});

describe('onboarding storage persistence & legacy migration', () => {
  const origChrome = (globalThis as Record<string, unknown>).chrome;

  function installMockStorage(initial: Record<string, unknown> = {}) {
    const store: Record<string, unknown> = { ...initial };
    const setSpy = vi.fn(async (items: Record<string, unknown>) => {
      Object.assign(store, items);
    });
    (globalThis as Record<string, unknown>).chrome = {
      storage: {
        local: {
          get: async (keys: string | string[]) => {
            const list = Array.isArray(keys) ? keys : [keys];
            const out: Record<string, unknown> = {};
            for (const k of list) out[k] = store[k];
            return out;
          },
          set: setSpy,
        },
      },
    };
    return { store, setSpy };
  }

  afterEach(() => {
    setActiveLanguage('auto');
    if (origChrome === undefined) {
      delete (globalThis as Record<string, unknown>).chrome;
    } else {
      (globalThis as Record<string, unknown>).chrome = origChrome;
    }
    vi.restoreAllMocks();
  });

  it('starts false on fresh install, persists patches, and avoids redundant writes on no-op patches', async () => {
    const { setSpy } = installMockStorage();

    const fresh = await loadOnboardingState();
    expect(fresh).toEqual({
      hasEverConnected: false,
      welcomeOpened: false,
      step2Done: false,
    });
    expect(setSpy).not.toHaveBeenCalled();

    const afterWelcome = await updateOnboardingState({ welcomeOpened: true });
    expect(afterWelcome).toEqual({
      hasEverConnected: false,
      welcomeOpened: true,
      step2Done: false,
    });
    expect(setSpy).toHaveBeenCalledTimes(1);

    // No-op patch must not trigger redundant storage write
    const noop = await updateOnboardingState({ welcomeOpened: true });
    expect(noop).toEqual(afterWelcome);
    expect(setSpy).toHaveBeenCalledTimes(1);

    const afterConn = await updateOnboardingState({ hasEverConnected: true, step2Done: true });
    expect(afterConn).toEqual({
      hasEverConnected: true,
      welcomeOpened: true,
      step2Done: true,
    });
    expect(setSpy).toHaveBeenCalledTimes(2);
    expect(await loadOnboardingState()).toEqual(afterConn);
  });

  it('migrates legacy customized users as already onboarded on first read', async () => {
    const { setSpy } = installMockStorage({
      fy1otp_settings_v1: {
        serverUrl: 'http://192.168.1.50:18492',
        autofillMode: 'dropdown',
      },
    });

    const migrated = await loadOnboardingState();
    expect(migrated).toEqual({
      hasEverConnected: true,
      welcomeOpened: true,
      step2Done: false,
    });
    expect(setSpy).toHaveBeenCalledTimes(1);
  });
});

describe('OTPOverlay inline install prompt when never connected', () => {
  afterEach(() => {
    setActiveLanguage('auto');
    vi.restoreAllMocks();
  });

  it('renders install guidance buttons when showInstallPrompt=true and regular offline copy when false', () => {
    document.body.innerHTML = `<input id="otp-input" type="text" autocomplete="one-time-code" />`;
    const otpInput = document.getElementById('otp-input') as HTMLInputElement;
    Object.defineProperty(otpInput, 'getBoundingClientRect', {
      configurable: true,
      value: () => new DOMRect(120, 140, 260, 42),
    });

    let capturedShadow: ShadowRoot | null = null;
    const origAttach = HTMLElement.prototype.attachShadow;
    vi.spyOn(HTMLElement.prototype, 'attachShadow').mockImplementation(function (this: HTMLElement, init) {
      const sr = origAttach.call(this, init);
      if (this.hasAttribute('data-fy1otp-host')) capturedShadow = sr;
      return sr;
    });

    const onOpenOptions = vi.fn();
    const onOpenWelcome = vi.fn();
    const onDismiss = vi.fn();

    setActiveLanguage('zh_CN');
    const ov = new OTPOverlay({
      onSelectCandidate: () => {},
      onOpenOptions,
      onOpenWelcome,
      onDismiss,
    });
    const target = detectOTPTargetForElement(otpInput)!;

    // 1. Never connected + disconnected -> shows install guidance & action buttons
    ov.update({
      connectionState: 'disconnected',
      showInstallPrompt: true,
      target,
      dropdownOpen: true,
      candidates: [],
    });

    expect(capturedShadow!.querySelector('.empty-title')?.textContent).toBe('尚未安装或连接 Fy1OTP 客户端');
    const buttons = Array.from(capturedShadow!.querySelectorAll<HTMLButtonElement>('.empty-actions .empty-btn'));
    expect(buttons.map((b) => b.textContent)).toEqual(['下载客户端与指引', '连接已有服务']);

    buttons[0].click();
    expect(onOpenWelcome).toHaveBeenCalledTimes(1);
    expect(onDismiss).toHaveBeenCalledTimes(1);

    buttons[1].click();
    expect(onOpenOptions).toHaveBeenCalledTimes(1);
    expect(onDismiss).toHaveBeenCalledTimes(2);

    // 2. Previously connected + temporarily offline -> hides install action buttons and shows regular offline message
    ov.update({
      connectionState: 'disconnected',
      showInstallPrompt: false,
      target,
      dropdownOpen: true,
      candidates: [],
    });

    expect(capturedShadow!.querySelector('.empty-title')?.textContent).toBe('未连接到 Fy1OTP 服务');
    expect(capturedShadow!.querySelector('.empty-actions')).toBeNull();

    ov.destroy();
  });
});
