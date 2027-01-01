import { afterEach, describe, expect, it, vi } from 'vitest';
import enMessages from '../_locales/en/messages.json';
import zhCnMessages from '../_locales/zh_CN/messages.json';
import baseManifest from '../manifest.json';
import { buildExtensionManifest } from '../manifest-builder.mjs';
import { readExtensionTextFile } from './text-loader.mjs';
import { Fy1WSClient } from '../src/background/ws-client';
import { detectOTPTargetForElement } from '../src/content/detector';
import { OTPOverlay } from '../src/content/overlay';
import { evaluateDomainMatch, parseAndValidateServerUrl, toDesensitizedCandidate } from '../src/shared/domain';
import {
  applyStaticI18n,
  detectBrowserLocale,
  formatMessageTemplate,
  normalizeLanguagePref,
  resolveLocale,
  setActiveLanguage,
  t,
  type MessageKey,
} from '../src/shared/i18n';
import { loadSettings, saveSettingsWithSecretHygiene } from '../src/shared/storage';
import { DEFAULT_SETTINGS, type DesensitizedCandidate, type OTPEntry } from '../src/shared/types';

function extractPlaceholders(msg: string): string[] {
  const matches = msg.match(/(?<!\$)\$[1-9]/g) || [];
  return Array.from(new Set(matches)).sort();
}

describe('WebExtension _locales & manifest i18n integrity', () => {
  it('keeps en and zh_CN message catalogs in 100% key and placeholder parity', () => {
    const enKeys = Object.keys(enMessages).sort();
    const zhKeys = Object.keys(zhCnMessages).sort();
    expect(zhKeys).toEqual(enKeys);
    expect(enKeys.length).toBeGreaterThan(100);

    const enMap = enMessages as Record<string, { message: string }>;
    const zhMap = zhCnMessages as Record<string, { message: string }>;

    for (const key of enKeys) {
      const enVal = enMap[key]?.message;
      const zhVal = zhMap[key]?.message;
      expect(typeof enVal, `en.${key} must be string`).toBe('string');
      expect(typeof zhVal, `zh_CN.${key} must be string`).toBe('string');
      expect(enVal.trim().length, `en.${key} must be non-empty`).toBeGreaterThan(0);
      expect(zhVal.trim().length, `zh_CN.${key} must be non-empty`).toBeGreaterThan(0);

      // Ensure English strings never accidentally retain Chinese text
      expect(/[\u4e00-\u9fff]/.test(enVal), `en.${key} leaked CJK: ${enVal}`).toBe(false);

      // Placeholder slots ($1, $2, ...) must match identically between locales
      expect(extractPlaceholders(zhVal), `placeholder mismatch on ${key}`).toEqual(extractPlaceholders(enVal));
    }

    // Store manifest limits (Chrome Web Store: name <= 75, description <= 132)
    expect(enMessages.extName.message.length).toBeLessThanOrEqual(75);
    expect(zhCnMessages.extName.message.length).toBeLessThanOrEqual(75);
    expect(enMessages.extDescription.message.length).toBeLessThanOrEqual(132);
    expect(zhCnMessages.extDescription.message.length).toBeLessThanOrEqual(132);
  });

  it('declares default_locale="en" and resolves every __MSG_*__ token in Chromium and Firefox manifests', () => {
    const enMap = enMessages as Record<string, { message: string }>;
    const zhMap = zhCnMessages as Record<string, { message: string }>;

    for (const target of ['chromium', 'firefox'] as const) {
      const built = buildExtensionManifest(baseManifest, target);
      expect(built.default_locale).toBe('en');

      const serialized = JSON.stringify(built);
      const tokens = Array.from(serialized.matchAll(/__MSG_([A-Za-z0-9_]+)__/g)).map((m) => m[1]);
      expect(tokens.length).toBeGreaterThanOrEqual(4);
      expect(tokens).toContain('extName');
      expect(tokens).toContain('extDescription');
      expect(tokens).toContain('actionTitle');
      expect(tokens).toContain('cmdFillDesc');

      for (const token of tokens) {
        expect(enMap[token]?.message, `missing en.${token}`).toBeTruthy();
        expect(zhMap[token]?.message, `missing zh_CN.${token}`).toBeTruthy();
      }
    }
  });

  it('verifies every data-i18n* attribute in popup.html and options.html maps to valid keys and applies cleanly', () => {
    const enMap = enMessages as Record<string, { message: string }>;
    const zhMap = zhCnMessages as Record<string, { message: string }>;

    for (const relPath of ['src/popup/popup.html', 'src/options/options.html', 'src/welcome/welcome.html']) {
      const html = readExtensionTextFile(relPath);
      const attrMatches = Array.from(
        html.matchAll(/data-i18n(?:-(?:placeholder|title|aria-label))?="([^"]+)"/g)
      ).map((m) => m[1]);
      expect(attrMatches.length, `${relPath} must declare data-i18n attributes`).toBeGreaterThan(5);

      for (const key of attrMatches) {
        expect(enMap[key]?.message, `${relPath} references unknown en.${key}`).toBeTruthy();
        expect(zhMap[key]?.message, `${relPath} references unknown zh_CN.${key}`).toBeTruthy();
      }

      // Strip external asset tags so happy-dom doesn't attempt network fetches for local CSS/JS during DOM test
      const sanitizedHtml = html
        .replace(/<link\b[^>]*>/gi, '')
        .replace(/<script\b[^>]*>[\s\S]*?<\/script>/gi, '');
      const parser = new DOMParser();
      const doc = parser.parseFromString(sanitizedHtml, 'text/html');

      setActiveLanguage('zh_CN');
      applyStaticI18n(doc);
      expect(doc.documentElement.lang).toBe('zh-CN');
      const firstI18n = doc.querySelector<HTMLElement>('[data-i18n]')!;
      const firstKey = firstI18n.getAttribute('data-i18n') as MessageKey;
      expect(firstI18n.textContent).toBe(zhMap[firstKey].message);

      setActiveLanguage('en');
      applyStaticI18n(doc);
      expect(doc.documentElement.lang).toBe('en');
      expect(firstI18n.textContent).toBe(enMap[firstKey].message);
    }
    setActiveLanguage('auto');
  });
});

describe('runtime i18n engine, locale detection, and storage persistence', () => {
  const origChrome = (globalThis as Record<string, unknown>).chrome;

  afterEach(() => {
    setActiveLanguage('auto');
    if (origChrome === undefined) {
      delete (globalThis as Record<string, unknown>).chrome;
    } else {
      (globalThis as Record<string, unknown>).chrome = origChrome;
    }
    vi.restoreAllMocks();
  });

  it('detects Chinese vs English browser tags and respects explicit override', () => {
    expect(detectBrowserLocale('zh-CN')).toBe('zh_CN');
    expect(detectBrowserLocale('zh_CN')).toBe('zh_CN');
    expect(detectBrowserLocale('zh-Hans-SG')).toBe('zh_CN');
    expect(detectBrowserLocale('zh-TW')).toBe('zh_CN');
    expect(detectBrowserLocale('zh')).toBe('zh_CN');
    expect(detectBrowserLocale('en-US')).toBe('en');
    expect(detectBrowserLocale('en-GB')).toBe('en');
    expect(detectBrowserLocale('ja-JP')).toBe('en');
    expect(detectBrowserLocale('de-DE')).toBe('en');

    expect(resolveLocale('zh_CN', 'en-US')).toBe('zh_CN');
    expect(resolveLocale('en', 'zh-CN')).toBe('en');
    expect(resolveLocale('auto', 'zh-CN')).toBe('zh_CN');
    expect(resolveLocale('auto', 'en-US')).toBe('en');

    expect(normalizeLanguagePref('zh_CN')).toBe('zh_CN');
    expect(normalizeLanguagePref('en')).toBe('en');
    expect(normalizeLanguagePref('fr_FR')).toBe('auto');
    expect(normalizeLanguagePref(undefined)).toBe('auto');
  });

  it('prefers chrome.i18n.getUILanguage() when available', () => {
    (globalThis as Record<string, unknown>).chrome = {
      i18n: { getUILanguage: () => 'zh-CN' },
    };
    expect(detectBrowserLocale()).toBe('zh_CN');

    (globalThis as Record<string, unknown>).chrome = {
      i18n: { getUILanguage: () => 'en-GB' },
    };
    expect(detectBrowserLocale()).toBe('en');
  });

  it('substitutes positional placeholders safely without double-expanding $ tokens in user values', () => {
    expect(formatMessageTemplate('Hello $1 ($2)', ['Fy1OTP', 3])).toBe('Hello Fy1OTP (3)');
    expect(formatMessageTemplate('Price: $$100 for $1', ['item'])).toBe('Price: $100 for item');
    // User-supplied value containing $2 or $& must remain literal
    expect(formatMessageTemplate('A=$1 B=$2', ['$2$&', 'ok'])).toBe('A=$2$& B=ok');
    expect(formatMessageTemplate('Missing=$2', ['only1'])).toBe('Missing=');
  });

  it('persists language preference in storage and defaults legacy configs to auto', async () => {
    const localStore: Record<string, unknown> = {
      fy1otp_settings_v1: {
        serverUrl: 'http://127.0.0.1:18492',
        autofillMode: 'dropdown',
      },
    };
    const sessionStore: Record<string, unknown> = {};
    (globalThis as Record<string, unknown>).chrome = {
      storage: {
        local: {
          get: async (key: string) => ({ [key]: localStore[key] }),
          set: async (items: Record<string, unknown>) => Object.assign(localStore, items),
        },
        session: {
          get: async (key: string) => ({ [key]: sessionStore[key] }),
          set: async (items: Record<string, unknown>) => Object.assign(sessionStore, items),
          remove: async (key: string) => {
            delete sessionStore[key];
          },
        },
      },
    };

    const legacy = await loadSettings();
    expect(legacy.language).toBe('auto');

    await saveSettingsWithSecretHygiene({ ...DEFAULT_SETTINGS, language: 'en' });
    expect((await loadSettings()).language).toBe('en');

    await saveSettingsWithSecretHygiene({ ...DEFAULT_SETTINGS, language: 'zh_CN' });
    expect((await loadSettings()).language).toBe('zh_CN');
  });

  it('localizes domain validation, fallback candidate issuer, WS errors, and OTPOverlay across en and zh_CN', async () => {
    setActiveLanguage('en');
    const badEn = parseAndValidateServerUrl('http://example.com');
    expect(badEn.ok).toBe(false);
    if (!badEn.ok) expect(badEn.error).toContain('https://');

    const now = Date.now();
    const blankIssuerEntry: OTPEntry = {
      id: 'o-en',
      dedupeKey: 'sms:1',
      code: '123456',
      channel: 'sms',
      sourceLabel: '',
      issuer: '',
      domainHints: [],
      sender: '1069',
      snippet: '',
      redacted: false,
      simulated: false,
      receivedAt: new Date(now).toISOString(),
      expiresAt: new Date(now + 120_000).toISOString(),
      usedAt: null,
    };
    const candEn = toDesensitizedCandidate(blankIssuerEntry, evaluateDomainMatch(blankIssuerEntry, 'example.com'));
    expect(candEn.issuer).toBe('SMS code');

    setActiveLanguage('zh_CN');
    const candZh = toDesensitizedCandidate(blankIssuerEntry, evaluateDomainMatch(blankIssuerEntry, 'example.com'));
    expect(candZh.issuer).toBe('短信验证码');

    // WS client live locale refresh re-translates cached error without dropping state
    const origFetch = globalThis.fetch;
    globalThis.fetch = vi.fn().mockResolvedValue({
      ok: true,
      status: 200,
      json: async () => ({ status: 'ok', authRequired: true }),
    }) as unknown as typeof fetch;
    try {
      const states: Array<{ state: string; err: string }> = [];
      const ws = new Fy1WSClient({
        getConfig: async () => ({ serverUrl: 'http://127.0.0.1:18492', sessionSecret: '' }),
        onStateChange: (st, err) => states.push({ state: st, err }),
        onEvent: () => {},
      });
      setActiveLanguage('zh_CN');
      await ws.connect(true);
      expect(ws.state).toBe('auth_required');
      expect(ws.error).toBe(t('wsErrAuthRequired', undefined, 'zh_CN'));

      setActiveLanguage('en');
      ws.refreshLocale();
      expect(ws.error).toBe(t('wsErrAuthRequired', undefined, 'en'));
      expect(states[states.length - 1]?.err).toBe(t('wsErrAuthRequired', undefined, 'en'));
      ws.disconnect();
    } finally {
      globalThis.fetch = origFetch;
    }

    // OTPOverlay English rendering verification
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

    setActiveLanguage('en');
    const ov = new OTPOverlay({
      onSelectCandidate: () => {},
      onOpenOptions: () => {},
      onDismiss: () => {},
    });
    const target = detectOTPTargetForElement(otpInput)!;
    const enCandidate: DesensitizedCandidate = {
      id: 'c1',
      channel: 'email',
      issuer: 'GitHub',
      sourceLabel: 'Gmail',
      code: '482916',
      codeLength: 6,
      compactLength: 6,
      receivedAt: new Date(now).toISOString(),
      expiresAt: new Date(now + 180_000).toISOString(),
      matchLevel: 'exact_domain',
      autoFillTrusted: true,
      simulated: false,
      fromSpam: true,
    };
    ov.update({
      connectionState: 'connected',
      target,
      dropdownOpen: true,
      candidates: [enCandidate],
    });
    expect(capturedShadow!.querySelector('.cand-badge.spam')?.textContent).toBe('Spam');
    expect(capturedShadow!.querySelector('.cand-badge.match')?.textContent).toBe('This site');
    expect(capturedShadow!.querySelector('.footer-status')?.textContent).toContain('Fy1OTP · Connected');
    expect(capturedShadow!.querySelector('.footer-read-all-btn')?.textContent).toContain('Mark all read');

    ov.update({ candidates: [] });
    expect(capturedShadow!.querySelector('.empty-title')?.textContent).toBe('No new codes');
    ov.destroy();
  });
});
