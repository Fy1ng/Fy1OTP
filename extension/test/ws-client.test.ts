import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { Fy1WSClient } from '../src/background/ws-client';
import type { ConnectionState } from '../src/shared/types';

describe('Fy1WSClient offline backoff and anti-flicker guarantees', () => {
  const origFetch = globalThis.fetch;

  beforeEach(() => {
    vi.useFakeTimers();
  });

  afterEach(() => {
    vi.useRealTimers();
    globalThis.fetch = origFetch;
  });

  it('respects backoff on ensureConnected() and does not oscillate connecting/disconnected when server is offline', async () => {
    const fetchMock = vi.fn().mockRejectedValue(new TypeError('Failed to fetch'));
    globalThis.fetch = fetchMock as unknown as typeof fetch;

    const transitions: Array<{ state: ConnectionState; err: string }> = [];
    const client = new Fy1WSClient({
      getConfig: async () => ({ serverUrl: 'http://127.0.0.1:18492', sessionSecret: '' }),
      onStateChange: (state, err) => {
        transitions.push({ state, err });
        // Simulate Popup receiving SW_POPUP_REFRESH -> calling UI_GET_STATE -> ensureConnected()!
        client.ensureConnected();
      },
      onEvent: () => {},
    });

    // Initial boot connect -> fails immediately -> schedules 2s+ backoff
    client.ensureConnected();
    await vi.advanceTimersByTimeAsync(50);

    expect(fetchMock).toHaveBeenCalledTimes(1);
    expect(transitions.map((t) => t.state)).toEqual(['connecting', 'disconnected']);

    // Repeated ensureConnected() calls during backoff (e.g. popup open/refresh/tab focus) MUST NOT loop!
    client.ensureConnected();
    client.ensureConnected();
    client.ensureConnected();
    await vi.advanceTimersByTimeAsync(500);
    expect(fetchMock).toHaveBeenCalledTimes(1);
    expect(transitions.length).toBe(2);

    // When the scheduled background backoff timer fires (>2.6s), it retries silently WITHOUT flashing 'connecting'
    // and WITHOUT re-emitting duplicate 'disconnected' transitions!
    await vi.advanceTimersByTimeAsync(3_000);
    expect(fetchMock).toHaveBeenCalledTimes(2);
    expect(transitions.map((t) => t.state)).toEqual(['connecting', 'disconnected']);

    // Explicit manual reconnectNow() DOES show 'connecting' and retries immediately!
    client.reconnectNow();
    await vi.advanceTimersByTimeAsync(50);
    expect(fetchMock).toHaveBeenCalledTimes(3);
    expect(transitions.map((t) => t.state)).toEqual(['connecting', 'disconnected', 'connecting', 'disconnected']);

    client.disconnect();
  });

  it('sends client.presence ONLY when connected to a loopback server and sends zero frames to LAN/remote servers', async () => {
    const sentFrames: string[] = [];
    const origWS = globalThis.WebSocket;
    const origChrome = (globalThis as unknown as { chrome?: unknown }).chrome;
    (globalThis as unknown as { chrome?: unknown }).chrome = {
      permissions: { contains: vi.fn().mockResolvedValue(true) },
    };
    class FakeWebSocket {
      static OPEN = 1;
      readyState = 1;
      onopen: (() => void) | null = null;
      onmessage: ((ev: { data: string }) => void) | null = null;
      onerror: (() => void) | null = null;
      onclose: (() => void) | null = null;
      constructor(_url: string) {
        queueMicrotask(() => this.onopen?.());
      }
      send(data: string) {
        sentFrames.push(data);
      }
      close() {
        this.readyState = 3;
      }
    }
    globalThis.WebSocket = FakeWebSocket as unknown as typeof WebSocket;
    globalThis.fetch = vi.fn().mockResolvedValue({
      ok: true,
      status: 200,
      json: async () => ({ status: 'ok', authRequired: false }),
    }) as unknown as typeof fetch;

    try {
      // 1. LAN server: sendLoopbackPresence MUST return false and transmit zero frames!
      const lanClient = new Fy1WSClient({
        getConfig: async () => ({ serverUrl: 'http://192.168.1.10:18492', sessionSecret: '' }),
        onStateChange: () => {},
        onEvent: () => {},
      });
      await lanClient.connect(true);
      await vi.advanceTimersByTimeAsync(10);
      expect(lanClient.isOpen).toBe(true);
      expect(lanClient.isLoopbackOpen).toBe(false);
      expect(
        lanClient.sendLoopbackPresence({
          type: 'client.presence',
          clientType: 'browser_extension',
          browserFamily: 'chrome',
          browserFocused: true,
          activeTabHasOtpField: true,
        })
      ).toBe(false);
      expect(sentFrames.length).toBe(0);
      lanClient.disconnect();

      // 2. Loopback server: sendLoopbackPresence succeeds cleanly!
      const localClient = new Fy1WSClient({
        getConfig: async () => ({ serverUrl: 'http://127.0.0.1:18492', sessionSecret: '' }),
        onStateChange: () => {},
        onEvent: () => {},
      });
      await localClient.connect(true);
      await vi.advanceTimersByTimeAsync(10);
      expect(localClient.isLoopbackOpen).toBe(true);
      expect(
        localClient.sendLoopbackPresence({
          type: 'client.presence',
          clientType: 'browser_extension',
          browserFamily: 'chrome',
          browserFocused: true,
          activeTabHasOtpField: true,
        })
      ).toBe(true);
      expect(sentFrames.length).toBe(1);
      expect(JSON.parse(sentFrames[0]).type).toBe('client.presence');
      localClient.disconnect();
    } finally {
      globalThis.WebSocket = origWS;
      (globalThis as unknown as { chrome?: unknown }).chrome = origChrome;
    }
  });
});
