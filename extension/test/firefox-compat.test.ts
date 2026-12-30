import { describe, expect, it, vi } from 'vitest';
import baseManifest from '../manifest.json';
import { buildExtensionManifest, FIREFOX_GECKO_ID, FIREFOX_STRICT_MIN_VERSION } from '../manifest-builder.mjs';
import { copyTextDirectlyInContext, isTrustedExtensionSender } from '../src/shared/runtime-compat';

describe('isTrustedExtensionSender (Chromium & Firefox)', () => {
  it('accepts Chromium popup/options sender matching runtime ID and base URL', () => {
    const ok = isTrustedExtensionSender(
      { id: 'abcdefghijklmnop', url: 'chrome-extension://abcdefghijklmnop/options.html' },
      'abcdefghijklmnop',
      'chrome-extension://abcdefghijklmnop/'
    );
    expect(ok).toBe(true);
  });

  it('accepts Firefox sender where Gecko add-on ID differs from internal moz-extension UUID', () => {
    const ok = isTrustedExtensionSender(
      { id: FIREFOX_GECKO_ID, url: 'moz-extension://8b5c6e71-1234-4a5b-9c0d-ef0123456789/popup.html' },
      FIREFOX_GECKO_ID,
      'moz-extension://8b5c6e71-1234-4a5b-9c0d-ef0123456789/'
    );
    expect(ok).toBe(true);
  });

  it('rejects mismatched extension IDs, prefix collisions, web origins, and malformed base URLs', () => {
    expect(
      isTrustedExtensionSender(
        { id: 'other-ext@evil.org', url: 'moz-extension://uuid-1/popup.html' },
        FIREFOX_GECKO_ID,
        'moz-extension://uuid-1/'
      )
    ).toBe(false);

    // Prefix collision guard (must require trailing slash boundary)
    expect(
      isTrustedExtensionSender(
        { id: 'abc', url: 'chrome-extension://abcdef/popup.html' },
        'abc',
        'chrome-extension://abc'
      )
    ).toBe(false);

    // Web page or content script sender must never pass
    expect(
      isTrustedExtensionSender(
        { id: FIREFOX_GECKO_ID, url: 'https://example.com/login' },
        FIREFOX_GECKO_ID,
        'moz-extension://uuid-1/'
      )
    ).toBe(false);

    // Malformed / non-extension baseUrl must fail closed
    expect(
      isTrustedExtensionSender(
        { id: FIREFOX_GECKO_ID, url: 'https://example.com/popup.html' },
        FIREFOX_GECKO_ID,
        'https://example.com/'
      )
    ).toBe(false);

    expect(
      isTrustedExtensionSender(
        { id: FIREFOX_GECKO_ID, url: 'moz-extension:///popup.html' },
        FIREFOX_GECKO_ID,
        'moz-extension:///'
      )
    ).toBe(false);

    expect(isTrustedExtensionSender({ id: FIREFOX_GECKO_ID }, FIREFOX_GECKO_ID, 'moz-extension://uuid-1/')).toBe(
      false
    );
  });
});

describe('copyTextDirectlyInContext (Firefox Event Page clipboard)', () => {
  it('writes via navigator.clipboard.writeText when available', async () => {
    const writeText = vi.fn().mockResolvedValue(undefined);
    const ok = await copyTextDirectlyInContext('482910', { writeText, document: null });
    expect(ok).toBe(true);
    expect(writeText).toHaveBeenCalledWith('482910');
  });

  it('falls back to hidden textarea execCommand and wipes residue when writeText rejects', async () => {
    const writeText = vi.fn().mockRejectedValue(new Error('not focused'));
    const execCommand = vi.fn().mockReturnValue(true);
    Object.defineProperty(document, 'execCommand', {
      value: execCommand,
      configurable: true,
      writable: true,
    });

    const beforeCount = document.body.querySelectorAll('textarea').length;
    const ok = await copyTextDirectlyInContext('913742', { writeText, document });
    expect(ok).toBe(true);
    expect(execCommand).toHaveBeenCalledWith('copy');
    expect(document.body.querySelectorAll('textarea').length).toBe(beforeCount);
    expect(document.body.textContent).not.toContain('913742');
  });

  it('returns false cleanly on empty text or when both mechanisms fail', async () => {
    expect(await copyTextDirectlyInContext('', { writeText: vi.fn(), document: null })).toBe(false);
    expect(
      await copyTextDirectlyInContext('123456', {
        writeText: vi.fn().mockRejectedValue(new Error('denied')),
        document: null,
      })
    ).toBe(false);
  });
});

describe('buildExtensionManifest (dual Chromium & Firefox MV3 output)', () => {
  const realBaseManifest = baseManifest;

  it('keeps Chromium manifest intact with service_worker and offscreen permission', () => {
    const out = buildExtensionManifest(realBaseManifest, 'chromium');
    expect(out.manifest_version).toBe(3);
    expect(out.background).toEqual({ service_worker: 'background.js', type: 'module' });
    expect(out.permissions).toContain('offscreen');
    expect(out.permissions).toContain('clipboardWrite');
    expect(out.browser_specific_settings).toBeUndefined();
  });

  it('transforms base manifest into a warning-free Firefox MV3 manifest without mutating source', () => {
    const snapshotBefore = JSON.stringify(realBaseManifest);
    const out = buildExtensionManifest(realBaseManifest, 'firefox');

    // Original object untouched
    expect(JSON.stringify(realBaseManifest)).toBe(snapshotBefore);

    // Event Page scripts instead of service_worker
    expect(out.background).toEqual({ scripts: ['background.js'], type: 'module' });
    expect(out.background.service_worker).toBeUndefined();

    // No unsupported offscreen permission, keeps clipboardWrite & host permissions
    expect(out.permissions).not.toContain('offscreen');
    expect(out.permissions).toContain('clipboardWrite');
    expect(out.permissions).toContain('storage');
    expect(out.host_permissions).toEqual(['http://127.0.0.1/*', 'http://localhost/*']);
    expect(out.optional_host_permissions).toEqual(['http://*/*', 'https://*/*']);

    // Required Gecko metadata including AMO built-in data consent
    expect(out.browser_specific_settings).toEqual({
      gecko: {
        id: FIREFOX_GECKO_ID,
        strict_min_version: FIREFOX_STRICT_MIN_VERSION,
        data_collection_permissions: {
          required: ['none'],
        },
      },
    });
  });

  it('throws on invalid target or missing service_worker', () => {
    expect(() => buildExtensionManifest(realBaseManifest, 'safari' as 'firefox')).toThrow(/Unsupported/);
    expect(() => buildExtensionManifest({ manifest_version: 3, background: {} }, 'firefox')).toThrow(
      /service_worker/
    );
  });
});
