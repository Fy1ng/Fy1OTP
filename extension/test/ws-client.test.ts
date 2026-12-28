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
});
