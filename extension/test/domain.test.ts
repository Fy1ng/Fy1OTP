import { describe, expect, it } from 'vitest';
import {
  evaluateDomainMatch,
  getRegistrableDomain,
  maskOTPCode,
  parseAndValidateServerUrl,
  selectDoubleConfirmCandidate,
  selectZeroConfirmCandidate,
  toDesensitizedCandidate,
} from '../src/shared/domain';
import type { OTPEntry } from '../src/shared/types';

function makeOTP(overrides: Partial<OTPEntry> = {}): OTPEntry {
  const now = Date.now();
  return {
    id: 'otp_1',
    dedupeKey: 'email:1:1',
    code: '482910',
    channel: 'email',
    sourceLabel: 'Gmail',
    issuer: 'Cloudflare',
    domainHints: ['cloudflare.com'],
    sender: 'no-reply@notify.cloudflare.com',
    snippet: 'Your verification code is 482910',
    redacted: false,
    simulated: false,
    receivedAt: new Date(now - 5_000).toISOString(),
    expiresAt: new Date(now + 240_000).toISOString(),
    usedAt: null,
    ...overrides,
  };
}

describe('parseAndValidateServerUrl', () => {
  it('allows http on loopback and RFC1918 private LAN IPs', () => {
    const local = parseAndValidateServerUrl('http://127.0.0.1:18492/');
    expect(local.ok).toBe(true);
    if (local.ok) {
      expect(local.normalizedUrl).toBe('http://127.0.0.1:18492');
      expect(local.wsBaseUrl).toBe('ws://127.0.0.1:18492/ws');
      expect(local.isLoopback).toBe(true);
    }

    const lan = parseAndValidateServerUrl('http://192.168.1.25:18492');
    expect(lan.ok).toBe(true);
    if (lan.ok) {
      expect(lan.isLoopback).toBe(false);
    }
  });

  it('enforces https on public hostnames and tailscale domains', () => {
    const badPublic = parseAndValidateServerUrl('http://otp.example.com:18492');
    expect(badPublic.ok).toBe(false);

    const badTailscale = parseAndValidateServerUrl('http://homebox.tail123.ts.net');
    expect(badTailscale.ok).toBe(false);

    const okHttps = parseAndValidateServerUrl('https://homebox.tail123.ts.net/');
    expect(okHttps.ok).toBe(true);
    if (okHttps.ok) {
      expect(okHttps.wsBaseUrl).toBe('wss://homebox.tail123.ts.net/ws');
    }
  });

  it('rejects embedded credentials or query strings', () => {
    expect(parseAndValidateServerUrl('http://user:pass@127.0.0.1:18492').ok).toBe(false);
    expect(parseAndValidateServerUrl('http://127.0.0.1:18492?token=abc').ok).toBe(false);
  });
});

describe('getRegistrableDomain & evaluateDomainMatch', () => {
  it('handles full Mozilla PSL (ICANN + PRIVATE) and isolates independent domains & tenants', () => {
    expect(getRegistrableDomain('auth.whpu.edu.cn')).toBe('whpu.edu.cn');
    expect(getRegistrableDomain('login.bbc.co.uk')).toBe('bbc.co.uk');
    expect(getRegistrableDomain('a.com.ar')).toBe('a.com.ar');
    expect(getRegistrableDomain('b.com.ar')).toBe('b.com.ar');
    expect(getRegistrableDomain('victim.blogspot.com')).toBe('victim.blogspot.com');
    expect(getRegistrableDomain('evil.blogspot.com')).toBe('evil.blogspot.com');
    expect(getRegistrableDomain('victim.github.io')).toBe('victim.github.io');
    expect(getRegistrableDomain('evil.github.io')).toBe('evil.github.io');
    // Bare public suffixes and IPs must return empty string (never auto-matched as root domain).
    expect(getRegistrableDomain('com.ar')).toBe('');
    expect(getRegistrableDomain('blogspot.com')).toBe('');
    expect(getRegistrableDomain('github.io')).toBe('');
    expect(getRegistrableDomain('127.0.0.1')).toBe('');
  });

  it('prevents cross-tenant and cross-registrable-domain match on blogspot.com, com.ar, and github.io', () => {
    const ghOtp = makeOTP({ issuer: 'VictimApp', domainHints: ['victim.github.io'] });
    expect(evaluateDomainMatch(ghOtp, 'evil.github.io').autoFillTrusted).toBe(false);

    const blogOtp = makeOTP({ issuer: 'SiteA', domainHints: ['victim.blogspot.com'] });
    expect(evaluateDomainMatch(blogOtp, 'evil.blogspot.com').autoFillTrusted).toBe(false);

    const arOtp = makeOTP({ issuer: 'BankA', domainHints: ['banka.com.ar'] });
    expect(evaluateDomainMatch(arOtp, 'bankb.com.ar').autoFillTrusted).toBe(false);

    // Bare public suffix hint must never match subdomains
    const bareOtp = makeOTP({ issuer: 'Generic', domainHints: ['com.ar'] });
    expect(evaluateDomainMatch(bareOtp, 'banka.com.ar').autoFillTrusted).toBe(false);
  });

  it('downgrades brand-only matches and simulated OTPs from autoFillTrusted', () => {
    const brandOnly = makeOTP({ issuer: 'Cloudflare', domainHints: [] });
    const brandRes = evaluateDomainMatch(brandOnly, 'dash.cloudflare.com');
    expect(brandRes.level).toBe('brand_only');
    expect(brandRes.autoFillTrusted).toBe(false);

    const sim = makeOTP({ simulated: true, domainHints: ['cloudflare.com'] });
    const simRes = evaluateDomainMatch(sim, 'dash.cloudflare.com');
    expect(simRes.level).toBe('root_domain');
    expect(simRes.autoFillTrusted).toBe(false);
  });
});

describe('selectZeroConfirmCandidate & candidate desensitization', () => {
  it('selects single unambiguous trusted domain match, and rejects ambiguous duplicates', () => {
    const a = makeOTP({ id: 'otp_a', domainHints: ['cloudflare.com'] });
    const b = makeOTP({ id: 'otp_b', domainHints: ['cloudflare.com'] });
    const other = makeOTP({ id: 'otp_other', issuer: 'GitHub', domainHints: ['github.com'] });

    expect(selectZeroConfirmCandidate([a, other], 'dash.cloudflare.com', 'https://dash.cloudflare.com', [])).toBe('otp_a');
    // Multiple matching candidates -> must downgrade to manual dropdown!
    expect(selectZeroConfirmCandidate([a, b], 'dash.cloudflare.com', 'https://dash.cloudflare.com', [])).toBeNull();
  });

  it('requires explicit per-origin allowlist for non-domain SMS and enforces 60s freshness', () => {
    const now = Date.now();
    const sms = makeOTP({
      id: 'otp_sms',
      channel: 'sms',
      issuer: '校园认证',
      domainHints: [],
      receivedAt: new Date(now - 10_000).toISOString(),
    });
    expect(selectZeroConfirmCandidate([sms], 'sso.whpu.edu.cn', 'https://sso.whpu.edu.cn', [], now)).toBeNull();
    expect(
      selectZeroConfirmCandidate([sms], 'sso.whpu.edu.cn', 'https://sso.whpu.edu.cn', ['https://sso.whpu.edu.cn'], now)
    ).toBe('otp_sms');

    // Stale (>60s) non-domain SMS must NOT auto-fill even on allowlisted origin.
    const oldSms = makeOTP({
      ...sms,
      receivedAt: new Date(now - 90_000).toISOString(),
    });
    expect(
      selectZeroConfirmCandidate([oldSms], 'sso.whpu.edu.cn', 'https://sso.whpu.edu.cn', ['https://sso.whpu.edu.cn'], now)
    ).toBeNull();
  });

  it('masks OTP code and never leaks raw code or snippet in DesensitizedCandidate', () => {
    expect(maskOTPCode('482910')).toBe('••••10');
    expect(maskOTPCode('1234')).toBe('••••');
    const otp = makeOTP({ code: '482910', snippet: 'Secret body 482910' });
    const cand = toDesensitizedCandidate(otp, evaluateDomainMatch(otp, 'dash.cloudflare.com'));
    const serialized = JSON.stringify(cand);
    expect(serialized).not.toContain('482910');
    expect(serialized).not.toContain('Secret body');
    expect(cand.maskedCode).toBe('••••10');
    expect(cand.codeLength).toBe(6);
    expect(cand.fromSpam).toBe(false);
  });

  it('strictly blocks spam OTPs from zero-confirm autofill and routes them via configurable double-confirm', () => {
    const now = Date.now();
    const spamOtp = makeOTP({
      id: 'otp_spam',
      fromSpam: true,
      sourceLabel: 'Gmail · 垃圾箱',
      issuer: 'Gitee',
      domainHints: ['gitee.com'],
      receivedAt: new Date(now - 5_000).toISOString(),
    });

    // Hard security invariant: spam OTP NEVER gets autoFillTrusted or zero-confirm!
    const match = evaluateDomainMatch(spamOtp, 'gitee.com');
    expect(match.level).toBe('exact_domain');
    expect(match.autoFillTrusted).toBe(false);
    expect(
      selectZeroConfirmCandidate([spamOtp], 'gitee.com', 'https://gitee.com', ['https://gitee.com'], now)
    ).toBeNull();

    // Desensitized candidate preserves fromSpam marker without leaking raw code.
    const cand = toDesensitizedCandidate(spamOtp, match);
    expect(cand.fromSpam).toBe(true);

    // In `auto` mode + spamAutofillPolicy='confirm' -> proposes floating double-confirm bar!
    expect(
      selectDoubleConfirmCandidate([spamOtp], 'gitee.com', 'https://gitee.com', [], 'auto', 'confirm', now)
    ).toBe('otp_spam');

    // In `auto` mode + spamAutofillPolicy='manual' -> never pops confirm bar!
    expect(
      selectDoubleConfirmCandidate([spamOtp], 'gitee.com', 'https://gitee.com', [], 'auto', 'manual', now)
    ).toBeNull();

    // In `dropdown` mode -> never pops confirm bar!
    expect(
      selectDoubleConfirmCandidate([spamOtp], 'gitee.com', 'https://gitee.com', [], 'dropdown', 'confirm', now)
    ).toBeNull();

    // In `confirm` mode -> normal domain/brand OTPs pop confirm bar; spam respects spamAutofillPolicy.
    const smsBrand = makeOTP({
      id: 'otp_sms_brand',
      channel: 'sms',
      issuer: 'GitHub',
      domainHints: [],
      receivedAt: new Date(now - 4_000).toISOString(),
    });
    expect(
      selectDoubleConfirmCandidate([smsBrand], 'github.com', 'https://github.com', [], 'confirm', 'confirm', now)
    ).toBe('otp_sms_brand');
    expect(
      selectDoubleConfirmCandidate([spamOtp], 'gitee.com', 'https://gitee.com', [], 'confirm', 'confirm', now)
    ).toBe('otp_spam');
    expect(
      selectDoubleConfirmCandidate([spamOtp], 'gitee.com', 'https://gitee.com', [], 'confirm', 'manual', now)
    ).toBeNull();

    // Brand-only spam MUST NOT trigger double-confirm (spam requires domain match or explicit origin allowlist).
    const spamBrandOnly = makeOTP({
      id: 'otp_spam_brand',
      fromSpam: true,
      issuer: 'Gitee',
      domainHints: [],
    });
    expect(
      selectDoubleConfirmCandidate([spamBrandOnly], 'gitee.com', 'https://gitee.com', [], 'confirm', 'confirm', now)
    ).toBeNull();
  });
});
