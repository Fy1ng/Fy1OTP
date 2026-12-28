import { describe, expect, it, vi } from 'vitest';
import {
  buildSubnetScanOrder,
  extractGrantedPrivateOrigins,
  extractRFC1918Prefix,
  probeFy1OTPHealth,
  queryLoopbackUDPDiscovery,
  runTier1SilentDiscovery,
  runTier2SubnetScan,
} from '../src/options/lan-scanner';

function jsonResponse(body: unknown, status = 200): Response {
  return new Response(JSON.stringify(body), {
    status,
    headers: { 'Content-Type': 'application/json' },
  });
}

describe('RFC1918 prefix extraction & scan ordering', () => {
  it('accepts valid RFC1918 prefixes/URLs and strictly rejects public IPs & invalid strings', () => {
    expect(extractRFC1918Prefix('192.168.1')).toBe('192.168.1');
    expect(extractRFC1918Prefix('http://192.168.50.10:18492')).toBe('192.168.50');
    expect(extractRFC1918Prefix('10.20.30')).toBe('10.20.30');
    expect(extractRFC1918Prefix('172.16.5')).toBe('172.16.5');
    expect(extractRFC1918Prefix('172.31.255')).toBe('172.31.255');

    // Public IPs and out-of-range octets MUST be rejected!
    expect(extractRFC1918Prefix('8.8.8')).toBeNull();
    expect(extractRFC1918Prefix('172.32.0')).toBeNull();
    expect(extractRFC1918Prefix('127.0.0')).toBeNull();
    expect(extractRFC1918Prefix('http://example.com')).toBeNull();
    expect(extractRFC1918Prefix('192.168.999')).toBeNull();
  });

  it('prioritizes explicit custom prefix or current RFC1918 subnet without duplicates', () => {
    expect(buildSubnetScanOrder('192.168.10', 'http://192.168.1.5:18492')).toEqual(['192.168.10']);
    const order = buildSubnetScanOrder('', 'http://192.168.88.2:18492');
    expect(order[0]).toBe('192.168.88');
    expect(order).toContain('192.168.1');
    expect(new Set(order).size).toBe(order.length);
  });

  it('filters chrome.permissions origins strictly to private RFC1918 HTTP origins', () => {
    const origins = extractGrantedPrivateOrigins([
      'http://127.0.0.1/*',
      'http://*/*',
      'https://otp.example.com/*',
      'http://192.168.1.10/*',
      'http://10.0.0.5:18492/*',
      'http://8.8.8.8/*',
    ]);
    expect(origins).toEqual(['http://192.168.1.10', 'http://10.0.0.5:18492']);
  });
});

describe('probeFy1OTPHealth & queryLoopbackUDPDiscovery security invariants', () => {
  it('verifies strict service="fy1otp" signature, forbids public IPs, and sends no credentials', async () => {
    const fetchSpy = vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
      expect(init?.credentials).toBe('omit');
      expect(init?.redirect).toBe('error');
      const u = String(input);
      if (u === 'http://192.168.1.10:18492/api/v1/health') {
        return jsonResponse({ service: 'fy1otp', status: 'ok', version: '0.2.0', authRequired: true });
      }
      if (u === 'http://192.168.1.20:18492/api/v1/health') {
        // Non-Fy1OTP service returning generic ok MUST be rejected!
        return jsonResponse({ status: 'ok', version: '1.0.0' });
      }
      throw new Error('unexpected fetch: ' + u);
    });

    const hit = await probeFy1OTPHealth('http://192.168.1.10:18492', 'subnet', { fetchFn: fetchSpy });
    expect(hit).toEqual({
      url: 'http://192.168.1.10:18492',
      ip: '192.168.1.10',
      port: 18492,
      version: '0.2.0',
      authRequired: true,
      source: 'subnet',
    });

    const spoof = await probeFy1OTPHealth('http://192.168.1.20:18492', 'subnet', { fetchFn: fetchSpy });
    expect(spoof).toBeNull();

    // Public IP MUST never even invoke fetch!
    const pub = await probeFy1OTPHealth('http://8.8.8.8:18492', 'subnet', { fetchFn: fetchSpy });
    expect(pub).toBeNull();
    expect(fetchSpy).toHaveBeenCalledTimes(2);
  });

  it('filters loopback UDP discovery results strictly to private RFC1918 HTTP servers', async () => {
    const fetchSpy = vi.fn(async () =>
      jsonResponse({
        items: [
          { url: 'http://192.168.1.10:18492', version: '0.1.0', authRequired: false },
          { url: 'https://evil.example.com:443', version: '0.1.0', authRequired: false },
          { url: 'http://8.8.8.8:18492', version: '0.1.0', authRequired: false },
        ],
      })
    );
    const items = await queryLoopbackUDPDiscovery('http://127.0.0.1:18492', { fetchFn: fetchSpy });
    expect(items).toHaveLength(1);
    expect(items[0].url).toBe('http://192.168.1.10:18492');
    expect(items[0].source).toBe('udp');
  });
});

describe('Two-tier discovery flows & cancellation invariants', () => {
  it('Tier 1 merges loopback, UDP peers, and previously granted LAN origins without duplicates', async () => {
    const fetchSpy = vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
      const u = String(input);
      if (u === 'http://127.0.0.1:18492/api/v1/health') {
        return jsonResponse({ service: 'fy1otp', status: 'ok', version: '0.1.0', authRequired: false });
      }
      if (u === 'http://127.0.0.1:18492/api/v1/discovery/lan' && init?.method === 'POST') {
        return jsonResponse({
          items: [
            { url: 'http://192.168.1.10:18492', version: '0.1.0', authRequired: true },
            { url: 'http://192.168.1.15:18492', version: '0.1.0', authRequired: false },
          ],
        });
      }
      if (u === 'http://192.168.1.10:18492/api/v1/health') {
        return jsonResponse({ service: 'fy1otp', status: 'ok', version: '0.1.0', authRequired: true });
      }
      throw new Error('offline');
    });

    const res = await runTier1SilentDiscovery({
      port: 18492,
      grantedOrigins: ['http://192.168.1.10/*'],
      fetchFn: fetchSpy,
    });
    expect(res.aborted).toBe(false);
    expect(res.loopbackOnline).toBe(true);
    expect(res.items.map((i) => i.url)).toEqual([
      'http://127.0.0.1:18492',
      'http://192.168.1.10:18492',
      'http://192.168.1.15:18492',
    ]);
  });

  it('Tier 2 completes the entire /24 subnet before stopping so multi-server LANs are never truncated to 1', async () => {
    const scannedIps: string[] = [];
    const fetchSpy = vi.fn(async (input: RequestInfo | URL) => {
      const u = String(input);
      scannedIps.push(u);
      if (u === 'http://192.168.1.10:18492/api/v1/health') {
        return jsonResponse({ service: 'fy1otp', status: 'ok', version: '0.1.0', authRequired: false });
      }
      if (u === 'http://192.168.1.240:18492/api/v1/health') {
        return jsonResponse({ service: 'fy1otp', status: 'ok', version: '0.1.0', authRequired: true });
      }
      throw new Error('timeout');
    });

    const res = await runTier2SubnetScan({
      port: 18492,
      prefixes: ['192.168.1', '192.168.0'],
      concurrency: 32,
      timeoutMs: 100,
      fetchFn: fetchSpy,
    });

    expect(res.aborted).toBe(false);
    expect(res.scannedPrefixes).toEqual(['192.168.1']); // Did NOT waste time on 192.168.0
    expect(scannedIps.length).toBe(254); // Finished ALL 254 IPs of 192.168.1.x!
    expect(res.items.map((i) => i.url)).toEqual([
      'http://192.168.1.10:18492',
      'http://192.168.1.240:18492',
    ]);
  });

  it('Tier 2 aborts cleanly and returns aborted=true with empty items when canceled mid-scan', async () => {
    const ctrl = new AbortController();
    let count = 0;
    const fetchSpy = vi.fn(async (input: RequestInfo | URL) => {
      count++;
      if (count === 5) ctrl.abort();
      if (String(input).includes('192.168.1.2:')) {
        return jsonResponse({ service: 'fy1otp', status: 'ok', version: '0.1.0', authRequired: false });
      }
      throw new Error('aborted');
    });

    const res = await runTier2SubnetScan({
      port: 18492,
      prefixes: ['192.168.1'],
      concurrency: 4,
      signal: ctrl.signal,
      fetchFn: fetchSpy,
    });
    expect(res.aborted).toBe(true);
    expect(res.items).toEqual([]);
  });
});
