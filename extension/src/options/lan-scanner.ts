import { isLoopbackHost, isPrivateRFC1918, normalizeHostname, parseAndValidateServerUrl } from '../shared/domain';

export type DiscoverySource = 'loopback' | 'udp' | 'granted' | 'subnet';

export interface DiscoveredServer {
  url: string;
  ip: string;
  port: number;
  version: string;
  authRequired: boolean;
  source: DiscoverySource;
}

export interface SubnetProgress {
  prefix: string;
  done: number;
  total: number;
  foundCount: number;
}

export const DEFAULT_FY1OTP_PORT = 18492;
export const DEFAULT_SUBNET_PREFIXES = [
  '192.168.1',
  '192.168.0',
  '192.168.31',
  '192.168.50',
  '192.168.2',
  '10.0.0',
];

/**
 * Extracts and validates an RFC1918 /24 subnet prefix ("a.b.c") from either a
 * prefix string ("192.168.1" / "192.168.1.x") or a full URL ("http://192.168.1.10:18492").
 * Strictly rejects public IPs and malformed input.
 */
export function extractRFC1918Prefix(raw: string): string | null {
  const trimmed = (raw || '').trim();
  if (!trimmed) return null;

  let candidate = trimmed;
  if (candidate.includes('://')) {
    try {
      candidate = new URL(candidate).hostname;
    } catch {
      return null;
    }
  } else {
    candidate = candidate.replace(/\/.*$/, '').replace(/:.*$/, '');
  }

  candidate = candidate.replace(/\.+$/, '');
  const parts = candidate.split('.');
  if (parts.length < 3 || parts.length > 4) return null;

  const octets = parts.slice(0, 3).map((p) => {
    if (!/^\d{1,3}$/.test(p)) return -1;
    return Number(p);
  });
  if (octets.some((n) => n < 0 || n > 255)) return null;

  const sampleIp = `${octets[0]}.${octets[1]}.${octets[2]}.1`;
  if (!isPrivateRFC1918(sampleIp)) return null;
  return `${octets[0]}.${octets[1]}.${octets[2]}`;
}

export function extractPortOrDefault(rawUrl: string, fallback = DEFAULT_FY1OTP_PORT): number {
  try {
    const u = new URL((rawUrl || '').trim());
    if (u.port) {
      const p = Number(u.port);
      if (Number.isInteger(p) && p >= 1 && p <= 65535) return p;
    }
  } catch {
    // fallback
  }
  return fallback;
}

export function buildSubnetScanOrder(customPrefix?: string, currentUrl?: string): string[] {
  const explicit = extractRFC1918Prefix(customPrefix || '');
  if (explicit) {
    return [explicit];
  }
  const seen = new Set<string>();
  const out: string[] = [];
  const add = (p: string | null) => {
    if (p && !seen.has(p)) {
      seen.add(p);
      out.push(p);
    }
  };
  add(extractRFC1918Prefix(currentUrl || ''));
  for (const p of DEFAULT_SUBNET_PREFIXES) {
    add(p);
  }
  return out;
}

/**
 * Extracts previously granted RFC1918 IP origins from `chrome.permissions.getAll().origins`.
 */
export function extractGrantedPrivateOrigins(origins: string[]): string[] {
  const seen = new Set<string>();
  const out: string[] = [];
  for (const pattern of origins || []) {
    const clean = pattern.replace(/\/\*$/, '');
    try {
      const u = new URL(clean);
      if (u.protocol !== 'http:') continue;
      const host = normalizeHostname(u.hostname);
      if (!isPrivateRFC1918(host)) continue;
      const key = u.origin.toLowerCase();
      if (!seen.has(key)) {
        seen.add(key);
        out.push(u.origin);
      }
    } catch {
      // Ignore wildcard patterns such as http://*/*
    }
  }
  return out;
}

function makeTimedSignal(timeoutMs: number, parent?: AbortSignal): { signal: AbortSignal; cleanup: () => void } {
  const ctrl = new AbortController();
  const onParentAbort = () => ctrl.abort(parent?.reason);
  if (parent) {
    if (parent.aborted) {
      ctrl.abort(parent.reason);
    } else {
      parent.addEventListener('abort', onParentAbort, { once: true });
    }
  }
  const timer = setTimeout(() => ctrl.abort(new Error('timeout')), timeoutMs);
  return {
    signal: ctrl.signal,
    cleanup: () => {
      clearTimeout(timer);
      if (parent) parent.removeEventListener('abort', onParentAbort);
    },
  };
}

/**
 * Strictly probes a single loopback or RFC1918 Fy1OTP `/api/v1/health` endpoint:
 * - Never probes public IPs or non-HTTP schemes.
 * - Never sends credentials/cookies and forbids redirects.
 * - Requires exact `{ service: "fy1otp", status: "ok" }` JSON signature.
 */
export async function probeFy1OTPHealth(
  baseUrl: string,
  source: DiscoverySource,
  opts?: { timeoutMs?: number; signal?: AbortSignal; fetchFn?: typeof fetch }
): Promise<DiscoveredServer | null> {
  const parsed = parseAndValidateServerUrl(baseUrl);
  if (!parsed.ok) return null;
  let u: URL;
  try {
    u = new URL(parsed.normalizedUrl);
  } catch {
    return null;
  }
  const host = normalizeHostname(u.hostname);
  if (u.protocol !== 'http:' || (!isLoopbackHost(host) && !isPrivateRFC1918(host))) {
    return null;
  }
  const port = u.port ? Number(u.port) : 80;
  if (!Number.isInteger(port) || port <= 0 || port > 65535) return null;

  const fetchImpl = opts?.fetchFn ?? fetch;
  const { signal, cleanup } = makeTimedSignal(opts?.timeoutMs ?? 420, opts?.signal);
  try {
    const res = await fetchImpl(`${parsed.normalizedUrl}/api/v1/health`, {
      method: 'GET',
      cache: 'no-store',
      credentials: 'omit',
      redirect: 'error',
      signal,
    });
    if (!res.ok) return null;
    const data = (await res.json()) as {
      service?: unknown;
      status?: unknown;
      version?: unknown;
      authRequired?: unknown;
    };
    if (data?.service !== 'fy1otp' || data?.status !== 'ok') {
      return null;
    }
    return {
      url: parsed.normalizedUrl,
      ip: host,
      port,
      version: typeof data.version === 'string' ? data.version : '',
      authRequired: Boolean(data.authRequired),
      source,
    };
  } catch {
    return null;
  } finally {
    cleanup();
  }
}

/**
 * Queries a verified local loopback Fy1OTP instance for native UDP LAN discovery results.
 * Strictly validates every returned URL is an RFC1918 private HTTP server before accepting.
 */
export async function queryLoopbackUDPDiscovery(
  loopbackBaseUrl: string,
  opts?: { sessionSecret?: string; timeoutMs?: number; signal?: AbortSignal; fetchFn?: typeof fetch }
): Promise<DiscoveredServer[]> {
  const parsed = parseAndValidateServerUrl(loopbackBaseUrl);
  if (!parsed.ok || !parsed.isLoopback) return [];

  const fetchImpl = opts?.fetchFn ?? fetch;
  const { signal, cleanup } = makeTimedSignal(opts?.timeoutMs ?? 2200, opts?.signal);
  try {
    const headers: Record<string, string> = {};
    if (opts?.sessionSecret && opts.sessionSecret.trim() !== '') {
      headers.Authorization = `Bearer ${opts.sessionSecret.trim()}`;
    }
    const res = await fetchImpl(`${parsed.normalizedUrl}/api/v1/discovery/lan`, {
      method: 'POST',
      cache: 'no-store',
      credentials: 'omit',
      redirect: 'error',
      headers,
      signal,
    });
    if (!res.ok) return [];
    const body = (await res.json()) as { items?: unknown };
    if (!Array.isArray(body?.items)) return [];

    const out: DiscoveredServer[] = [];
    const seen = new Set<string>();
    for (const raw of body.items) {
      if (!raw || typeof raw !== 'object') continue;
      const item = raw as Record<string, unknown>;
      if (typeof item.url !== 'string') continue;
      const check = parseAndValidateServerUrl(item.url);
      if (!check.ok) continue;
      const u = new URL(check.normalizedUrl);
      const host = normalizeHostname(u.hostname);
      if (u.protocol !== 'http:' || !isPrivateRFC1918(host)) continue;
      const port = u.port ? Number(u.port) : 80;
      if (seen.has(check.normalizedUrl)) continue;
      seen.add(check.normalizedUrl);
      out.push({
        url: check.normalizedUrl,
        ip: host,
        port,
        version: typeof item.version === 'string' ? item.version : '',
        authRequired: Boolean(item.authRequired),
        source: 'udp',
      });
    }
    return out;
  } catch {
    return [];
  } finally {
    cleanup();
  }
}

export interface Tier1Result {
  items: DiscoveredServer[];
  loopbackOnline: boolean;
  aborted: boolean;
}

/**
 * Tier 1 zero-extra-permission LAN discovery:
 * 1. Probes local loopback `http://127.0.0.1:<port>/api/v1/health`.
 * 2. If loopback is online, asks it for native UDP LAN discovery results (zero extra browser permissions).
 * 3. Probes any previously granted private RFC1918 origins from `chrome.permissions.getAll()`.
 */
export async function runTier1SilentDiscovery(params: {
  port: number;
  grantedOrigins: string[];
  loopbackSecret?: string;
  signal?: AbortSignal;
  fetchFn?: typeof fetch;
}): Promise<Tier1Result> {
  const { port, grantedOrigins, loopbackSecret, signal, fetchFn } = params;
  const byUrl = new Map<string, DiscoveredServer>();
  const add = (item: DiscoveredServer | null) => {
    if (!item) return;
    if (!byUrl.has(item.url)) {
      byUrl.set(item.url, item);
    }
  };

  const loopbackUrl = `http://127.0.0.1:${port}`;
  const privateOrigins = extractGrantedPrivateOrigins(grantedOrigins).map((origin) => {
    const u = new URL(origin);
    return u.port ? origin : `${origin}:${port}`;
  });

  const [loopbackHit, ...grantedHits] = await Promise.all([
    probeFy1OTPHealth(loopbackUrl, 'loopback', { timeoutMs: 450, signal, fetchFn }),
    ...privateOrigins.map((url) => probeFy1OTPHealth(url, 'granted', { timeoutMs: 500, signal, fetchFn })),
  ]);

  if (signal?.aborted) {
    return { items: [], loopbackOnline: false, aborted: true };
  }

  add(loopbackHit);
  for (const g of grantedHits) add(g);

  if (loopbackHit) {
    const udpItems = await queryLoopbackUDPDiscovery(loopbackUrl, {
      sessionSecret: loopbackSecret,
      signal,
      fetchFn,
    });
    if (signal?.aborted) {
      return { items: [], loopbackOnline: true, aborted: true };
    }
    for (const u of udpItems) add(u);
  }

  const items = Array.from(byUrl.values()).sort((a, b) => {
    // Prefer LAN UDP/granted entries before loopback if user is searching LAN? Keep deterministic URL order, loopback first.
    if (a.source === 'loopback' && b.source !== 'loopback') return -1;
    if (b.source === 'loopback' && a.source !== 'loopback') return 1;
    return a.url.localeCompare(b.url);
  });

  return {
    items,
    loopbackOnline: Boolean(loopbackHit),
    aborted: false,
  };
}

export interface Tier2Result {
  items: DiscoveredServer[];
  scannedPrefixes: string[];
  aborted: boolean;
}

/**
 * Tier 2 pure-extension RFC1918 `/24` HTTP subnet probe.
 * Always completes an entire `/24` subnet once any server is found in it so multi-server
 * LANs never falsely collapse into a premature single-candidate auto-select.
 */
export async function runTier2SubnetScan(params: {
  port: number;
  prefixes: string[];
  concurrency?: number;
  timeoutMs?: number;
  signal?: AbortSignal;
  onProgress?: (p: SubnetProgress) => void;
  fetchFn?: typeof fetch;
}): Promise<Tier2Result> {
  const {
    port,
    prefixes,
    concurrency = 24,
    timeoutMs = 380,
    signal,
    onProgress,
    fetchFn,
  } = params;

  const found = new Map<string, DiscoveredServer>();
  const scannedPrefixes: string[] = [];

  for (const rawPrefix of prefixes) {
    const prefix = extractRFC1918Prefix(rawPrefix);
    if (!prefix) continue;
    if (signal?.aborted) {
      return { items: [], scannedPrefixes, aborted: true };
    }
    scannedPrefixes.push(prefix);

    const hosts: string[] = [];
    for (let i = 1; i <= 254; i++) {
      const ip = `${prefix}.${i}`;
      if (isPrivateRFC1918(ip)) {
        hosts.push(`http://${ip}:${port}`);
      }
    }

    let cursor = 0;
    let done = 0;
    const total = hosts.length;
    onProgress?.({ prefix, done: 0, total, foundCount: found.size });

    const workerCount = Math.min(Math.max(1, concurrency), total);
    const workers: Promise<void>[] = [];
    for (let w = 0; w < workerCount; w++) {
      workers.push(
        (async () => {
          while (!signal?.aborted) {
            const idx = cursor++;
            if (idx >= total) return;
            const hit = await probeFy1OTPHealth(hosts[idx], 'subnet', {
              timeoutMs,
              signal,
              fetchFn,
            });
            done++;
            if (hit && !signal?.aborted) {
              found.set(hit.url, hit);
            }
            if (!signal?.aborted && (done % 16 === 0 || done === total || hit)) {
              onProgress?.({ prefix, done, total, foundCount: found.size });
            }
          }
        })()
      );
    }

    await Promise.all(workers);

    if (signal?.aborted) {
      return { items: [], scannedPrefixes, aborted: true };
    }

    // Stop after finishing the first subnet that contains at least one Fy1OTP server
    // (all 254 IPs of that subnet were scanned so multi-server setups on the same LAN are all found).
    if (found.size > 0) {
      break;
    }
  }

  const items = Array.from(found.values()).sort((a, b) => a.url.localeCompare(b.url));
  return { items, scannedPrefixes, aborted: false };
}
