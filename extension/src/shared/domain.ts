import { parse as parseDomainPSL } from 'tldts';
import type {
  AutofillMode,
  DesensitizedCandidate,
  MatchLevel,
  OTPEntry,
  SpamAutofillPolicy,
} from './types';

export function normalizeHostname(raw: string): string {
  let h = (raw || '').trim().toLowerCase();
  if (!h) return '';
  if (h.includes('://')) {
    try {
      h = new URL(h).hostname.toLowerCase();
    } catch {
      return '';
    }
  }
  if (h.startsWith('[') && h.endsWith(']')) {
    h = h.slice(1, -1);
  }
  const colonIdx = h.indexOf(':');
  if (colonIdx > 0 && !h.includes(':', colonIdx + 1)) {
    h = h.slice(0, colonIdx);
  }
  h = h.replace(/\.+$/, '');
  return h;
}

export function isIPv4(host: string): boolean {
  const parts = host.split('.');
  if (parts.length !== 4) return false;
  return parts.every((p) => {
    if (!/^\d{1,3}$/.test(p)) return false;
    const n = Number(p);
    return n >= 0 && n <= 255;
  });
}

export function isIPv6(host: string): boolean {
  return host.includes(':');
}

export function isLoopbackHost(host: string): boolean {
  const h = normalizeHostname(host);
  return h === 'localhost' || h === '127.0.0.1' || h === '::1';
}

export function isPrivateRFC1918(host: string): boolean {
  if (!isIPv4(host)) return false;
  const [a, b] = host.split('.').map(Number);
  return a === 10 || (a === 172 && b >= 16 && b <= 31) || (a === 192 && b === 168);
}

/**
 * Validates and normalizes the Fy1OTP server URL.
 * Enforces HTTPS for all public/non-LAN hostnames (allows HTTP only for loopback & RFC1918 LAN IPs).
 */
export function parseAndValidateServerUrl(raw: string): {
  ok: true;
  normalizedUrl: string;
  origin: string;
  wsBaseUrl: string;
  isLoopback: boolean;
} | {
  ok: false;
  error: string;
} {
  const trimmed = (raw || '').trim();
  if (!trimmed) {
    return { ok: false, error: '请输入 Fy1OTP 服务地址' };
  }
  let u: URL;
  try {
    u = new URL(trimmed);
  } catch {
    return { ok: false, error: '服务地址格式无效, 例如 http://127.0.0.1:18492' };
  }
  if (u.protocol !== 'http:' && u.protocol !== 'https:') {
    return { ok: false, error: '仅支持 http:// 或 https:// 协议' };
  }
  if (u.username || u.password) {
    return { ok: false, error: '服务地址中不得包含明文账号密码' };
  }
  if (u.search || u.hash) {
    return { ok: false, error: '服务地址不需要查询参数或锚点' };
  }

  const host = normalizeHostname(u.hostname);
  if (!host) {
    return { ok: false, error: '服务地址缺少有效主机名' };
  }

  const loopback = isLoopbackHost(host);
  const privateLan = isPrivateRFC1918(host);

  if (u.protocol === 'http:' && !loopback && !privateLan) {
    return {
      ok: false,
      error: '公网或远程域名必须使用 https:// 加密连接 (仅本机回环或局域网私网 IP 允许 http://)',
    };
  }

  const cleanPath = u.pathname.replace(/\/+$/, '');
  const normalizedUrl = `${u.origin}${cleanPath}`;
  const wsProto = u.protocol === 'https:' ? 'wss:' : 'ws:';
  const wsBaseUrl = `${wsProto}//${u.host}${cleanPath}/ws`;

  return {
    ok: true,
    normalizedUrl,
    origin: u.origin,
    wsBaseUrl,
    isLoopback: loopback,
  };
}

/**
 * Returns the registrable domain (eTLD+1) using the full Mozilla Public Suffix List
 * (both ICANN and PRIVATE sections via tldts) so multi-tenant domains like blogspot.com,
 * github.io, com.ar, etc. never collapse independent tenants or sites into one root domain.
 * Returns empty string for IPs, single-label hosts, bare public suffixes, or unknown/uncertain suffixes.
 */
export function getRegistrableDomain(hostname: string): string {
  const h = normalizeHostname(hostname);
  if (!h || h === 'localhost' || isIPv4(h) || isIPv6(h)) {
    return '';
  }
  const parsed = parseDomainPSL(h, {
    allowIcannDomains: true,
    allowPrivateDomains: true,
    detectIp: true,
    validateHostname: true,
  });
  if (parsed.isIp || !parsed.domain || (!parsed.isIcann && !parsed.isPrivate)) {
    return '';
  }
  return parsed.domain.toLowerCase();
}

export interface DomainMatchResult {
  level: MatchLevel;
  score: number;
  autoFillTrusted: boolean;
}

/**
 * Evaluates domain binding between an OTP entry and the actual frame hostname.
 * Strict security invariant: ONLY exact host or verified registrable root-domain match
 * on a non-simulated, non-spam OTP qualifies as `autoFillTrusted`.
 * Spam and brand-only matches are NEVER silently autoFillTrusted.
 */
export function evaluateDomainMatch(entry: OTPEntry, rawFrameHost: string): DomainMatchResult {
  const frameHost = normalizeHostname(rawFrameHost);
  if (!frameHost) {
    return { level: 'none', score: 0, autoFillTrusted: false };
  }
  const frameRoot = getRegistrableDomain(frameHost);
  const hints = Array.isArray(entry.domainHints) ? entry.domainHints : [];
  const trustedEligible = !entry.simulated && !entry.fromSpam;

  for (const rawHint of hints) {
    const hint = normalizeHostname(rawHint);
    if (!hint) continue;
    if (hint === frameHost) {
      return {
        level: 'exact_domain',
        score: 100,
        autoFillTrusted: trustedEligible,
      };
    }
  }

  if (frameRoot) {
    for (const rawHint of hints) {
      const hint = normalizeHostname(rawHint);
      if (!hint) continue;
      const hintRoot = getRegistrableDomain(hint);
      if (hintRoot && hintRoot === frameRoot) {
        return {
          level: 'root_domain',
          score: 90,
          autoFillTrusted: trustedEligible,
        };
      }
    }
  }

  // Brand-only hint: useful for ranking in manual dropdown, NEVER trusted for zero-confirm autofill.
  if (entry.issuer && frameRoot) {
    const issuerLow = entry.issuer.trim().toLowerCase().replace(/\s+/g, '');
    const brandLabel = frameRoot.split('.')[0];
    if (
      brandLabel.length >= 3 &&
      issuerLow.length >= 3 &&
      (issuerLow === brandLabel || issuerLow.includes(brandLabel) || brandLabel.includes(issuerLow))
    ) {
      return {
        level: 'brand_only',
        score: 60,
        autoFillTrusted: false,
      };
    }
  }

  return { level: 'none', score: 0, autoFillTrusted: false };
}

export function maskOTPCode(code: string): string {
  const clean = (code || '').trim();
  if (!clean) return '••••';
  if (clean.length >= 6) {
    return `${'•'.repeat(Math.min(clean.length - 2, 6))}${clean.slice(-2)}`;
  }
  return '•'.repeat(Math.max(4, clean.length));
}

export function toDesensitizedCandidate(entry: OTPEntry, match: DomainMatchResult): DesensitizedCandidate {
  const cleanCode = (entry.code || '').trim();
  const compactCode = cleanCode.replace(/[\s-]+/g, '');
  return {
    id: entry.id,
    channel: entry.channel,
    issuer: entry.issuer || (entry.channel === 'sms' ? '短信验证码' : '邮箱验证码'),
    sourceLabel: entry.sourceLabel || '',
    maskedCode: maskOTPCode(cleanCode),
    codeLength: cleanCode.length,
    compactLength: compactCode.length,
    receivedAt: entry.receivedAt,
    expiresAt: entry.expiresAt,
    matchLevel: match.level,
    autoFillTrusted: match.autoFillTrusted,
    simulated: Boolean(entry.simulated),
    fromSpam: Boolean(entry.fromSpam),
  };
}

/**
 * Selects an unambiguous candidate ID eligible for zero-confirm autofill, or null (downgrades to manual dropdown).
 * Enforces:
 * - Only non-simulated, non-spam, unused, unexpired entries (spam OTPs NEVER zero-confirm silently!).
 * - Strictly 1 unambiguous trusted domain match -> eligible.
 * - Multiple domain matches -> null (user must choose).
 * - Explicit per-origin allowlist (user-added exact origin) permits a single fresh (<60s) non-simulated,
 *   non-spam OTP when no domain-matched OTP exists.
 */
export function selectZeroConfirmCandidate(
  unusedActiveEntries: OTPEntry[],
  frameHost: string,
  frameOrigin: string,
  trustedAnyOtpOrigins: string[],
  nowMs: number = Date.now()
): string | null {
  const validEntries = unusedActiveEntries.filter(
    (e) => !e.simulated && !e.fromSpam && e.usedAt === null && nowMs < Date.parse(e.expiresAt)
  );
  if (validEntries.length === 0) {
    return null;
  }

  const domainMatched = validEntries.filter((e) => evaluateDomainMatch(e, frameHost).autoFillTrusted);
  if (domainMatched.length === 1) {
    return domainMatched[0].id;
  }
  if (domainMatched.length > 1) {
    // Ambiguous multiple candidates for the same site -> downgrade to manual selection.
    return null;
  }

  // Per-origin explicit opt-in (e.g. university SSO whose SMS lacks a domain hint).
  const normOrigin = (frameOrigin || '').trim().toLowerCase();
  const isOriginAllowed = trustedAnyOtpOrigins.some((o) => o.trim().toLowerCase() === normOrigin);
  if (!isOriginAllowed) {
    return null;
  }

  const fresh = validEntries.filter((e) => {
    const rec = Date.parse(e.receivedAt);
    return Number.isFinite(rec) && nowMs - rec <= 60_000;
  });
  return fresh.length === 1 ? fresh[0].id : null;
}

/**
 * Selects a candidate ID for the floating Shadow-DOM double-confirm bar (`[确认填入] / [忽略]`).
 * - Never triggers in `dropdown` mode.
 * - In `confirm` mode: proposes a single unambiguous domain-matched (or non-spam brand-matched /
 *   explicitly origin-allowlisted fresh) OTP, honoring `spamAutofillPolicy` (`manual` excludes spam).
 * - In `auto` mode: when zero-confirm does NOT handle it (e.g. spam OTP blocked from silent autofill)
 *   and `spamAutofillPolicy === 'confirm'`, proposes a single domain-matched or origin-allowlisted
 *   fresh spam OTP for explicit user confirmation.
 */
export function selectDoubleConfirmCandidate(
  unusedActiveEntries: OTPEntry[],
  frameHost: string,
  frameOrigin: string,
  trustedAnyOtpOrigins: string[],
  autofillMode: AutofillMode,
  spamAutofillPolicy: SpamAutofillPolicy,
  nowMs: number = Date.now()
): string | null {
  if (autofillMode === 'dropdown') {
    return null;
  }

  const activeReal = unusedActiveEntries.filter(
    (e) => !e.simulated && e.usedAt === null && nowMs < Date.parse(e.expiresAt)
  );
  if (activeReal.length === 0) {
    return null;
  }

  const normOrigin = (frameOrigin || '').trim().toLowerCase();
  const isOriginAllowed = trustedAnyOtpOrigins.some((o) => o.trim().toLowerCase() === normOrigin);
  const isFresh = (e: OTPEntry) => {
    const rec = Date.parse(e.receivedAt);
    return Number.isFinite(rec) && nowMs - rec <= 60_000;
  };
  const isDomainMatched = (e: OTPEntry) => {
    const lvl = evaluateDomainMatch(e, frameHost).level;
    return lvl === 'exact_domain' || lvl === 'root_domain';
  };

  if (autofillMode === 'auto') {
    if (spamAutofillPolicy !== 'confirm') {
      return null;
    }
    // If zero-confirm already picked a non-spam candidate, do not double-prompt.
    if (selectZeroConfirmCandidate(activeReal, frameHost, frameOrigin, trustedAnyOtpOrigins, nowMs)) {
      return null;
    }
    // Do not propose a spam OTP if non-spam domain-matched OTPs already exist (ambiguous or handled).
    const nonSpamDomainMatches = activeReal.filter((e) => !e.fromSpam && isDomainMatched(e));
    if (nonSpamDomainMatches.length > 0) {
      return null;
    }
    const spamEntries = activeReal.filter((e) => Boolean(e.fromSpam));
    if (spamEntries.length === 0) {
      return null;
    }
    const spamDomainMatches = spamEntries.filter(isDomainMatched);
    if (spamDomainMatches.length === 1) {
      return spamDomainMatches[0].id;
    }
    if (spamDomainMatches.length > 1) {
      return null;
    }
    if (!isOriginAllowed) {
      return null;
    }
    const freshSpam = spamEntries.filter(isFresh);
    return freshSpam.length === 1 ? freshSpam[0].id : null;
  }

  // autofillMode === 'confirm'
  const pool =
    spamAutofillPolicy === 'manual' ? activeReal.filter((e) => !e.fromSpam) : activeReal;
  if (pool.length === 0) {
    return null;
  }

  const domainMatches = pool.filter(isDomainMatched);
  if (domainMatches.length === 1) {
    return domainMatches[0].id;
  }
  if (domainMatches.length > 1) {
    return null;
  }

  // Non-spam brand-only matches (e.g. SMS "【GitHub】" on github.com) can show explicit confirm bar.
  const brandMatches = pool.filter(
    (e) => !e.fromSpam && evaluateDomainMatch(e, frameHost).level === 'brand_only'
  );
  if (brandMatches.length === 1) {
    return brandMatches[0].id;
  }
  if (brandMatches.length > 1) {
    return null;
  }

  if (!isOriginAllowed) {
    return null;
  }
  const fresh = pool.filter(isFresh);
  return fresh.length === 1 ? fresh[0].id : null;
}

export function isHostDisabled(host: string, disabledHosts: string[]): boolean {
  const h = normalizeHostname(host);
  if (!h) return false;
  return disabledHosts.some((d) => {
    const nd = normalizeHostname(d);
    if (!nd) return false;
    return h === nd || h.endsWith(`.${nd}`);
  });
}
