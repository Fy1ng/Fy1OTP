export interface OTPEntry {
  id: string;
  dedupeKey: string;
  code: string;
  channel: 'sms' | 'email';
  sourceLabel: string;
  issuer: string;
  domainHints?: string[];
  sender: string;
  snippet: string;
  redacted: boolean;
  simulated: boolean;
  fromSpam?: boolean;
  sourceTimestamp?: string;
  receivedAt: string;
  expiresAt: string;
  usedAt: string | null;
  matchConfidence?: 'high' | 'medium' | 'none';
  matchScore?: number;
}

export type WorkerState =
  | 'disabled'
  | 'connecting'
  | 'idle'
  | 'polling'
  | 'reconnecting'
  | 'auth_error';

export interface AccountStatus {
  accountId: string;
  state: WorkerState;
  mode: string;
  lastError: string;
  lastSyncAt?: string;
  updatedAt: string;
}

export type MarkReadMode = 'off' | 'on_extract' | 'on_used';

export interface EmailAccount {
  id: string;
  version: number;
  name: string;
  provider: string;
  email: string;
  imapHost: string;
  imapPort: number;
  useTls: boolean;
  authType: 'password' | 'oauth_microsoft' | 'oauth_google';
  mailbox: string;
  sendImapId: boolean;
  proxyUrl: string;
  oauthClientId?: string;
  markReadMode: MarkReadMode;
  enabled: boolean;
  createdAt?: number;
  hasPassword: boolean;
  hasOAuthClientSecret: boolean;
  hasOAuthToken: boolean;
  tokenExpiry?: number;
  status: AccountStatus;
}

export interface ServerSettings {
  listenAddr: string;
  lanEnabled: boolean;
  allowedHosts: string[];
  otpTtlSeconds: number;
  globalProxy: string;
  monitorSpam: boolean;
  authEnabled: boolean;
  hasSecret: boolean;
}

export interface ServerInfo {
  version: string;
  listenAddr: string;
  lanEnabled: boolean;
  lanEndpoints: string[];
  otpTtlSeconds: number;
  wsClients: number;
}

export type DesktopNotifyMode = 'custom' | 'native' | 'off';
export type DesktopNotifyTrigger = 'when_no_otp_input' | 'always';

export interface DesktopPrefs {
  mode: 'local' | 'remote';
  remoteUrl: string;
  hasRemoteToken: boolean;
  startHidden: boolean;
  autoStart: boolean;
  notifyMode: DesktopNotifyMode;
  notifyTrigger: DesktopNotifyTrigger;
  notifyDurationSec: number;
  notifySound: boolean;
  notifyHideCodeInNative: boolean;
}

export type FirewallStatus =
  | 'not_needed'
  | 'ok'
  | 'missing'
  | 'blocked_by_policy'
  | 'declined';

export interface DesktopBootstrap {
  isDesktop: boolean;
  platform?: string;
  version: string;
  prefs: DesktopPrefs;
  localListen: string;
  localError: string;
  firewallStatus?: FirewallStatus;
  firewallError?: string;
  nativeNotifyAvailable?: boolean;
  nativeNotifyError?: string;
  customTitleBar?: boolean;
  customToastSupported?: boolean;
  windowTitle?: string;
  windowMaximized?: boolean;
}

export interface DiscoveredLANServer {
  url: string;
  ip: string;
  port: number;
  version: string;
  authRequired: boolean;
  source: string;
}

export interface PairingSession {
  pairId: string;
  endpoints: string[];
  expiresAt: string;
  qrPayload: string;
  authRequired: boolean;
}

export interface AccountSyncSession {
  syncId: string;
  endpoints: string[];
  expiresAt: string;
  ttlSeconds: number;
  accountCount: number;
  passwordCount: number;
  oauthMicrosoftCount: number;
  oauthGoogleCount: number;
  qrPayload: string;
}

export interface AccountSyncClaimedEvent {
  syncId: string;
  deviceName: string;
  claimedAt?: string;
}

export type DevicePresenceStatus = 'online' | 'sleeping' | 'paused' | 'offline';

export interface PairedDevice {
  id: string;
  name: string;
  pairedAt: string;
  lastSeenAt: string;
  status?: DevicePresenceStatus;
  lastHeartbeatAt?: string;
}

export interface OAuthCapability {
  provider: string;
  loopbackPkce: boolean;
  deviceCodeFlow: boolean;
  hasDefaultClientId?: boolean;
  recommended: string;
  notice: string;
}

export interface OAuthFlowStatus {
  flowId: string;
  provider: string;
  mode: string;
  accountId: string;
  state: 'pending' | 'completed' | 'failed' | 'expired';
  authUrl?: string;
  userCode?: string;
  verificationUri?: string;
  error?: string;
  expiresAt: number;
}
