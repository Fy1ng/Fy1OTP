import { parseAndValidateServerUrl } from '../shared/domain';
import { t } from '../shared/i18n';
import type { WSEventEnvelope } from '../shared/sync-state';
import type { ConnectionState } from '../shared/types';

export interface WSClientHooks {
  getConfig: () => Promise<{ serverUrl: string; sessionSecret: string }>;
  onStateChange: (state: ConnectionState, lastError: string, authRequired: boolean) => void;
  onEvent: (ev: WSEventEnvelope) => void;
  onConnected?: () => void;
  onHeartbeat?: () => void;
}

const PING_INTERVAL_MS = 20_000;
const PONG_TIMEOUT_MS = 15_000;
const INITIAL_BACKOFF_MS = 2_000;
const MAX_BACKOFF_MS = 30_000;

/**
 * Single-instance MV3 Service Worker WebSocket client:
 * - Verifies optional host permission for non-loopback servers before connecting
 * - Exchanges Bearer secret for a 30s single-use ws-ticket via POST /api/v1/auth/ws-ticket when authRequired=true
 * - Keeps MV3 SW alive with 20s ping frames + 15s pong watchdog timeout
 * - Uses strict generation counters so overlapping reconnects never create duplicate sockets
 */
export class Fy1WSClient {
  private hooks: WSClientHooks;
  private ws: WebSocket | null = null;
  private generation = 0;
  private backoffMs = INITIAL_BACKOFF_MS;
  private reconnectTimer: ReturnType<typeof setTimeout> | null = null;
  private pingTimer: ReturnType<typeof setInterval> | null = null;
  private pongTimer: ReturnType<typeof setTimeout> | null = null;
  private connecting = false;
  private hasAttempted = false;
  private currentState: ConnectionState = 'disconnected';
  private lastError = '';
  private lastErrorFactory: (() => string) | null = null;
  private authRequired = false;
  private currentIsLoopback = false;
  private serverVersion = '';

  constructor(hooks: WSClientHooks) {
    this.hooks = hooks;
  }

  get state(): ConnectionState {
    return this.currentState;
  }

  get error(): string {
    return this.lastError;
  }

  get version(): string {
    return this.serverVersion;
  }

  get isAuthRequired(): boolean {
    return this.authRequired;
  }

  get isOpen(): boolean {
    return this.ws !== null && this.ws.readyState === WebSocket.OPEN;
  }

  get isLoopbackOpen(): boolean {
    return this.isOpen && this.currentIsLoopback;
  }

  sendLoopbackPresence(payload: object): boolean {
    if (!this.isLoopbackOpen || !this.ws) {
      return false;
    }
    try {
      this.ws.send(JSON.stringify(payload));
      return true;
    } catch {
      return false;
    }
  }

  refreshLocale(): void {
    if (!this.lastErrorFactory) return;
    const nextError = this.lastErrorFactory();
    if (nextError !== this.lastError) {
      this.lastError = nextError;
      this.hooks.onStateChange(this.currentState, this.lastError, this.authRequired);
    }
  }

  private setState(
    state: ConnectionState,
    lastError: string | (() => string) = '',
    authRequired = this.authRequired
  ): void {
    const factory = typeof lastError === 'function' ? lastError : null;
    const resolvedError = typeof lastError === 'function' ? lastError() : lastError;
    this.lastErrorFactory = factory;
    if (
      this.currentState === state &&
      this.lastError === resolvedError &&
      this.authRequired === authRequired
    ) {
      return;
    }
    this.currentState = state;
    this.lastError = resolvedError;
    this.authRequired = authRequired;
    this.hooks.onStateChange(state, resolvedError, authRequired);
  }

  private clearTimers(): void {
    if (this.reconnectTimer !== null) {
      clearTimeout(this.reconnectTimer);
      this.reconnectTimer = null;
    }
    if (this.pingTimer !== null) {
      clearInterval(this.pingTimer);
      this.pingTimer = null;
    }
    if (this.pongTimer !== null) {
      clearTimeout(this.pongTimer);
      this.pongTimer = null;
    }
  }

  disconnect(): void {
    this.generation++;
    this.connecting = false;
    this.currentIsLoopback = false;
    this.serverVersion = '';
    this.clearTimers();
    if (this.ws) {
      try {
        this.ws.onopen = null;
        this.ws.onmessage = null;
        this.ws.onerror = null;
        this.ws.onclose = null;
        this.ws.close();
      } catch {
        // ignore close errors
      }
      this.ws = null;
    }
  }

  /**
   * Forces an immediate reconnect (resets backoff). Safe to call on settings save, resync gap, or explicit user click.
   */
  reconnectNow(): void {
    this.backoffMs = INITIAL_BACKOFF_MS;
    this.disconnect();
    void this.connect(true);
  }

  /**
   * Ensures a connection is open, in-flight, or waiting on backoff (idempotent for alarm watchdog / popup / focus wake).
   * Strictly respects active backoff timers so offline servers NEVER trigger a tight reconnect loop.
   */
  ensureConnected(): void {
    if (this.isOpen || this.connecting || this.reconnectTimer !== null) {
      return;
    }
    this.backoffMs = INITIAL_BACKOFF_MS;
    void this.connect(false);
  }

  notifyPongReceived(): void {
    if (this.pongTimer !== null) {
      clearTimeout(this.pongTimer);
      this.pongTimer = null;
    }
  }

  private scheduleReconnect(gen: number): void {
    if (gen !== this.generation) return;
    if (this.reconnectTimer !== null) return;
    const jitter = Math.floor(Math.random() * 600);
    const delay = this.backoffMs + jitter;
    this.backoffMs = Math.min(this.backoffMs * 2, MAX_BACKOFF_MS);
    this.reconnectTimer = setTimeout(() => {
      this.reconnectTimer = null;
      if (gen === this.generation) {
        void this.connect(false);
      }
    }, delay);
  }

  async connect(explicit = false): Promise<void> {
    if (this.isOpen || this.connecting) return;
    const gen = ++this.generation;
    this.connecting = true;
    this.clearTimers();
    // Only show transient "connecting" UI on first boot or explicit user action;
    // silent background retries stay calmly on "disconnected" so the popup never flickers or resizes!
    const shouldShowConnecting = explicit || !this.hasAttempted || this.currentState !== 'disconnected';
    this.hasAttempted = true;
    if (shouldShowConnecting) {
      this.setState('connecting', '');
    }

    try {
      const { serverUrl, sessionSecret } = await this.hooks.getConfig();
      if (gen !== this.generation) return;

      const parsed = parseAndValidateServerUrl(serverUrl);
      if (!parsed.ok) {
        this.connecting = false;
        this.setState(
          'disconnected',
          () => {
            const rechecked = parseAndValidateServerUrl(serverUrl);
            return rechecked.ok ? '' : rechecked.error;
          },
          false
        );
        return;
      }

      // Check host permission for non-loopback servers before attempting fetch/WS.
      if (!parsed.isLoopback && chrome.permissions?.contains) {
        const permitted = await chrome.permissions.contains({ origins: [`${parsed.origin}/*`] });
        if (gen !== this.generation) return;
        if (!permitted) {
          this.connecting = false;
          this.setState('permission_required', () => t('wsErrPermissionRequired'), false);
          return;
        }
      }

      // Step 1: Probe /api/v1/health to check server availability and authRequired.
      const healthResp = await fetch(`${parsed.normalizedUrl}/api/v1/health`, {
        method: 'GET',
        cache: 'no-store',
        signal: AbortSignal.timeout(6_000),
      });
      if (gen !== this.generation) return;
      if (!healthResp.ok) {
        const status = healthResp.status;
        throw { localize: () => t('wsErrHealthFailed', [status]) };
      }
      const health = (await healthResp.json()) as {
        status?: string;
        version?: string;
        authRequired?: boolean;
      };
      const authReq = Boolean(health.authRequired);
      const detectedVersion = typeof health.version === 'string' ? health.version.trim() : '';
      this.authRequired = authReq;
      this.serverVersion = detectedVersion;

      // Step 2: If server requires auth, exchange session Bearer secret for a 30s single-use WS ticket.
      let wsUrl = parsed.wsBaseUrl;
      if (authReq) {
        if (!sessionSecret) {
          this.connecting = false;
          this.setState('auth_required', () => t('wsErrAuthRequired'), true);
          return;
        }
        const ticketResp = await fetch(`${parsed.normalizedUrl}/api/v1/auth/ws-ticket`, {
          method: 'POST',
          cache: 'no-store',
          headers: { Authorization: `Bearer ${sessionSecret}` },
          signal: AbortSignal.timeout(6_000),
        });
        if (gen !== this.generation) return;
        if (ticketResp.status === 401 || ticketResp.status === 403) {
          this.connecting = false;
          this.setState('auth_required', () => t('wsErrAuthInvalid'), true);
          return;
        }
        if (!ticketResp.ok) {
          const status = ticketResp.status;
          throw { localize: () => t('wsErrTicketFailed', [status]) };
        }
        const ticketData = (await ticketResp.json()) as { ticket?: string; authRequired?: boolean };
        if (ticketData.authRequired && !ticketData.ticket) {
          throw { localize: () => t('wsErrTicketMissing') };
        }
        if (ticketData.ticket) {
          wsUrl = `${parsed.wsBaseUrl}?ticket=${encodeURIComponent(ticketData.ticket)}`;
        }
      }

      // Step 3: Establish single WebSocket instance.
      const ws = new WebSocket(wsUrl);
      this.ws = ws;
      const targetIsLoopback = parsed.isLoopback;

      ws.onopen = () => {
        if (gen !== this.generation) {
          ws.close();
          return;
        }
        this.connecting = false;
        this.currentIsLoopback = targetIsLoopback;
        this.backoffMs = INITIAL_BACKOFF_MS;
        this.setState('connected', '', authReq);
        this.startHeartbeat(gen, ws);
        this.hooks.onConnected?.();
      };

      ws.onmessage = (ev) => {
        if (gen !== this.generation) return;
        try {
          const parsedEv = JSON.parse(String(ev.data)) as WSEventEnvelope;
          if (parsedEv.type === 'pong') {
            this.notifyPongReceived();
          }
          this.hooks.onEvent(parsedEv);
        } catch {
          // Ignore malformed JSON frames
        }
      };

      ws.onerror = () => {
        // Browser always fires onclose after onerror; let onclose handle state transition & backoff.
      };

      ws.onclose = () => {
        if (gen !== this.generation) return;
        this.connecting = false;
        this.currentIsLoopback = false;
        this.serverVersion = '';
        this.clearTimers();
        this.ws = null;
        // Schedule backoff timer BEFORE emitting state change so any re-entrant ensureConnected() respects backoff!
        this.scheduleReconnect(gen);
        this.setState('disconnected', () => t('wsErrDisconnectedReconnecting'), this.authRequired);
      };
    } catch (err) {
      if (gen !== this.generation) return;
      this.connecting = false;
      this.currentIsLoopback = false;
      this.serverVersion = '';
      this.clearTimers();
      this.ws = null;
      const localizeDetail =
        err && typeof err === 'object' && 'localize' in err && typeof (err as { localize?: unknown }).localize === 'function'
          ? (err as { localize: () => string }).localize
          : () => (err instanceof Error && err.message ? err.message : t('wsErrGenericConnect'));
      // Schedule backoff timer BEFORE emitting state change so any re-entrant ensureConnected() respects backoff!
      this.scheduleReconnect(gen);
      this.setState('disconnected', () => t('wsErrConnectFailed', [localizeDetail()]), this.authRequired);
    }
  }

  private startHeartbeat(gen: number, ws: WebSocket): void {
    this.pingTimer = setInterval(() => {
      if (gen !== this.generation || ws.readyState !== WebSocket.OPEN) {
        this.clearTimers();
        return;
      }
      try {
        ws.send(JSON.stringify({ type: 'ping' }));
      } catch {
        try {
          ws.close();
        } catch {
          // ignore
        }
        return;
      }
      this.hooks.onHeartbeat?.();
      if (this.pongTimer === null) {
        this.pongTimer = setTimeout(() => {
          this.pongTimer = null;
          if (gen === this.generation && this.ws === ws) {
            try {
              ws.close();
            } catch {
              // ignore
            }
          }
        }, PONG_TIMEOUT_MS);
      }
    }, PING_INTERVAL_MS);
  }
}
