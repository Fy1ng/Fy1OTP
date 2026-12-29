import { describe, expect, it } from 'vitest';
import {
  buildClientPresenceFrame,
  canMutateTrackedFrame,
  detectBrowserFamily,
  isWindowActivelyFocused,
} from '../src/shared/presence';

describe('browser presence helpers', () => {
  it('detects common Chromium and Firefox browser families accurately', () => {
    expect(
      detectBrowserFamily(
        'Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/136.0.0.0 Safari/537.36 Edg/136.0.0.0'
      )
    ).toBe('edge');
    expect(
      detectBrowserFamily(
        'Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/136.0.0.0 Safari/537.36'
      )
    ).toBe('chrome');
    expect(
      detectBrowserFamily('Mozilla/5.0 (Windows NT 10.0; Win64; x64; rv:136.0) Gecko/20100101 Firefox/136.0')
    ).toBe('firefox');
    expect(detectBrowserFamily('Chrome/136 OPR/119.0')).toBe('opera');
    expect(detectBrowserFamily('Chrome/136 Vivaldi/7.1')).toBe('vivaldi');
    expect(detectBrowserFamily('')).toBe('');
  });

  it('requires window focused AND not minimized', () => {
    expect(isWindowActivelyFocused({ focused: true, state: 'normal' })).toBe(true);
    expect(isWindowActivelyFocused({ focused: true, state: 'maximized' })).toBe(true);
    expect(isWindowActivelyFocused({ focused: true, state: 'minimized' })).toBe(false);
    expect(isWindowActivelyFocused({ focused: false, state: 'normal' })).toBe(false);
    expect(isWindowActivelyFocused(null)).toBe(false);
  });

  it('forces activeTabHasOtpField false whenever browserFocused is false', () => {
    expect(buildClientPresenceFrame('chrome', false, true)).toEqual({
      type: 'client.presence',
      clientType: 'browser_extension',
      browserFamily: 'chrome',
      browserFocused: false,
      activeTabHasOtpField: false,
    });
    expect(buildClientPresenceFrame('edge', true, true)).toEqual({
      type: 'client.presence',
      clientType: 'browser_extension',
      browserFamily: 'edge',
      browserFocused: true,
      activeTabHasOtpField: true,
    });
  });

  it('prevents stale document cleanup from mutating newer navigated document entries', () => {
    expect(canMutateTrackedFrame('doc-new', 'doc-old')).toBe(false);
    expect(canMutateTrackedFrame('doc-same', 'doc-same')).toBe(true);
    expect(canMutateTrackedFrame(undefined, 'doc-any')).toBe(true);
  });
});
