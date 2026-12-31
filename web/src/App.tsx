import { useCallback, useEffect, useLayoutEffect, useMemo, useRef, useState } from 'react';
import QRCode from 'qrcode';
import {
  Check,
  ChevronDown,
  Copy,
  GripVertical,
  KeyRound,
  Mail,
  Pencil,
  Plus,
  QrCode,
  RefreshCw,
  Search,
  Send,
  Settings,
  ShieldCheck,
  Smartphone,
  Trash2,
  Wifi,
  WifiOff,
  X,
} from 'lucide-react';
import { APIError, api, humanizeConnectionError, wsURL } from './api';
import { ActionMenu, type ActionMenuItem } from './components/ActionMenu';
import {
  buildAccountSubline,
  collectPlatformCounts,
  computeDragRowShifts,
  computeDragSettleDeltaY,
  computeDragTargetIndex,
  filterAndSortAccounts,
  getAccountPrimaryBadge,
  moveAccountIdByStep,
  needsInlineOAuthAction,
  reorderVisibleAccountsByIndex,
  type AccountSortMode,
} from './components/accountListUtils';
import { BrandLogo } from './components/BrandLogo';
import { CustomScrollArea } from './components/CustomScrollArea';
import { CustomSelect } from './components/CustomSelect';
import { EmailAccountModal, type AccountFormPayload } from './components/EmailAccountModal';
import { extractCustomWindowBadge, useNonClientRegions } from './components/nonClientRegions';
import {
  NOTIFY_DURATION_DEFAULT_SEC,
  NOTIFY_DURATION_MAX_SEC,
  NOTIFY_DURATION_MIN_SEC,
  clampNotifyDurationSec,
  durationSliderPercent,
  formatNotifyDurationLabel,
  getNotifyModeIndex,
  getNotifyModeOption,
  getNotifyModeOptionsForPlatform,
  nextNotifyModeByKey,
} from './components/notifyPrefsUtils';
import { AccountSyncModal } from './components/AccountSyncModal';
import { IosShortcutGuideCard } from './components/IosShortcutGuideCard';
import { ProviderLogo } from './components/ProviderLogos';
import {
  RUNTIME_MODE_OPTIONS,
  getRuntimeModeIndex,
  getRuntimeModeOption,
  isDesktopRuntimeDirty,
  isLoopbackListenAddr,
  isServerSettingsDirty,
  nextRuntimeModeByKey,
  toggleLanListenAddr,
  type RuntimeMode,
} from './components/settingsUtils';
import { WindowControls } from './components/WindowControls';
import type {
  AccountStatus,
  AccountSyncClaimedEvent,
  DesktopBootstrap,
  DesktopNotifyMode,
  DesktopNotifyTrigger,
  DiscoveredLANServer,
  EmailAccount,
  OAuthCapability,
  OAuthFlowStatus,
  OTPEntry,
  PairedDevice,
  PairingSession,
  ServerInfo,
  ServerSettings,
} from './types';

type Tab = 'otps' | 'accounts' | 'pairing' | 'settings';
type ConnState = 'connecting' | 'connected' | 'disconnected' | 'auth_required';

function formatRemaining(expiresAtISO: string, nowMs: number): string {
  const diffSec = Math.max(0, Math.floor((Date.parse(expiresAtISO) - nowMs) / 1000));
  if (diffSec >= 3600) {
    const h = Math.floor(diffSec / 3600);
    const m = Math.floor((diffSec % 3600) / 60);
    const s = diffSec % 60;
    return `${h}:${String(m).padStart(2, '0')}:${String(s).padStart(2, '0')}`;
  }
  const m = Math.floor(diffSec / 60);
  const s = diffSec % 60;
  return `${m}:${String(s).padStart(2, '0')}`;
}

function deviceStatusMeta(
  dev: PairedDevice,
  nowMs: number
): { text: string; cls: string; dot: string } {
  if (dev.status === 'paused') {
    return { text: '已暂停', cls: 'warn', dot: 'warn' };
  }
  const hbMs = dev.lastHeartbeatAt ? Date.parse(dev.lastHeartbeatAt) : Number.NaN;
  if (dev.status === 'online') {
    if (!Number.isFinite(hbMs) || nowMs - hbMs <= 165_000) {
      return { text: '在线', cls: 'ok', dot: 'ok' };
    }
    if (nowMs - hbMs <= 4 * 3_600_000) {
      return { text: '休眠待机中', cls: 'blue', dot: 'blue' };
    }
  }
  if (dev.status === 'sleeping') {
    if (!Number.isFinite(hbMs) || nowMs - hbMs <= 4 * 3_600_000) {
      return { text: '休眠待机中', cls: 'blue', dot: 'blue' };
    }
  }
  return { text: '离线', cls: '', dot: '' };
}

export function App() {
  const [tab, setTab] = useState<Tab>('otps');
  const [bootstrap, setBootstrap] = useState<DesktopBootstrap | null>(null);
  const [windowMaximized, setWindowMaximized] = useState(false);
  const [connState, setConnState] = useState<ConnState>('connecting');
  const [connError, setConnError] = useState<string>('');
  const [notice, setNotice] = useState<{ kind: 'info' | 'success' | 'error'; text: string } | null>(null);

  const [otps, setOtps] = useState<OTPEntry[]>([]);
  const [accounts, setAccounts] = useState<EmailAccount[]>([]);
  const [settings, setSettings] = useState<ServerSettings | null>(null);
  const [info, setInfo] = useState<ServerInfo | null>(null);
  const [oauthCaps, setOAuthCaps] = useState<OAuthCapability[]>([]);

  const [nowMs, setNowMs] = useState(() => Date.now());
  const [copiedId, setCopiedId] = useState<string>('');

  // Auth unlock state
  const [unlockSecret, setUnlockSecret] = useState('');
  const [unlockError, setUnlockError] = useState('');
  const [unlockBusy, setUnlockBusy] = useState(false);

  // Account modal & list filter/sort/drag state
  const [accountModalOpen, setAccountModalOpen] = useState(false);
  const [editingAccount, setEditingAccount] = useState<EmailAccount | null>(null);
  const [testingId, setTestingId] = useState('');
  const [checkingId, setCheckingId] = useState('');
  const [refreshingAll, setRefreshingAll] = useState(false);
  const [togglingId, setTogglingId] = useState('');
  const [accountPlatformFilter, setAccountPlatformFilter] = useState<string>('all');
  const [accountSearchQuery, setAccountSearchQuery] = useState<string>('');
  const [accountSortMode, setAccountSortMode] = useState<AccountSortMode>(() => {
    try {
      const saved = window.localStorage.getItem('fy1otp_accounts_sort_mode');
      if (saved === 'custom' || saved === 'created_desc' || saved === 'created_asc' || saved === 'platform') {
        return saved;
      }
    } catch {
      // ignore storage restrictions
    }
    return 'custom';
  });
  const [dragState, setDragState] = useState<{
    draggedId: string;
    fromIndex: number;
    toIndex: number;
    phase: 'dragging' | 'settling';
    settleDeltaY: number;
    rowShifts: Record<string, number>;
  } | null>(null);
  const accountListRef = useRef<HTMLDivElement | null>(null);
  const activeDragPointerRef = useRef<{
    pointerId: number;
    draggedId: string;
    fromIndex: number;
    toIndex: number;
    startClientY: number;
    deltaY: number;
    minDeltaY: number;
    maxDeltaY: number;
    visibleIds: string[];
    rowTops: number[];
    rowHeights: number[];
    draggedEl: HTMLElement | null;
  } | null>(null);
  const dragSettleTimerRef = useRef<number | null>(null);
  const pendingSettleCommitRef = useRef<(() => void) | null>(null);
  const flipSnapshotRef = useRef<Map<string, number> | null>(null);
  const flipCleanupTimerRef = useRef<number | null>(null);

  // OAuth modal state
  const [oauthAccount, setOAuthAccount] = useState<EmailAccount | null>(null);
  const [oauthClientId, setOAuthClientId] = useState('');
  const [oauthClientSecret, setOAuthClientSecret] = useState('');
  const [oauthMode, setOAuthMode] = useState<'pkce_loopback' | 'device_code'>('device_code');
  const [oauthFlow, setOAuthFlow] = useState<OAuthFlowStatus | null>(null);
  const [oauthBusy, setOAuthBusy] = useState(false);
  const [oauthCopied, setOAuthCopied] = useState(false);
  const [oauthLinkCopied, setOAuthLinkCopied] = useState(false);
  const [oauthErr, setOAuthErr] = useState('');

  // Account sync to mobile modal state
  const [accountSyncModalOpen, setAccountSyncModalOpen] = useState(false);
  const [accountSyncClaimed, setAccountSyncClaimed] = useState<AccountSyncClaimedEvent | null>(null);

  // Pairing & simulator state
  const [pairing, setPairing] = useState<PairingSession | null>(null);
  const [qrDataUrl, setQrDataUrl] = useState('');
  const [pairingBusy, setPairingBusy] = useState(false);
  const [devices, setDevices] = useState<PairedDevice[]>([]);
  const [lastPairedDevice, setLastPairedDevice] = useState<PairedDevice | null>(null);
  const [firewallBusy, setFirewallBusy] = useState(false);
  const [simChannel, setSimChannel] = useState<'sms' | 'email'>('sms');
  const [simSender, setSimSender] = useState('10690012345');
  const [simBody, setSimBody] = useState('【Cloudflare】您的验证码是 482910，5分钟内有效，请勿泄露。');
  const [simBusy, setSimBusy] = useState(false);

  // Settings form state
  const [settingsForm, setSettingsForm] = useState({
    lanEnabled: false,
    listenAddr: '127.0.0.1:18492',
    otpTtlSeconds: 300,
    globalProxy: '',
    monitorSpam: true,
    allowedHostsText: '',
    authEnabled: false,
    newSharedSecret: '',
  });
  const [desktopForm, setDesktopForm] = useState({
    mode: 'local' as 'local' | 'remote',
    remoteUrl: '',
    newRemoteToken: '',
    startHidden: false,
    autoStart: false,
  });
  const [notifyForm, setNotifyForm] = useState<{
    notifyMode: DesktopNotifyMode;
    notifyTrigger: DesktopNotifyTrigger;
    notifyDurationSec: number;
    notifySound: boolean;
    notifyHideCodeInNative: boolean;
  }>({
    notifyMode: 'custom',
    notifyTrigger: 'when_no_otp_input',
    notifyDurationSec: NOTIFY_DURATION_DEFAULT_SEC,
    notifySound: true,
    notifyHideCodeInNative: true,
  });
  const [lastTimedDurationSec, setLastTimedDurationSec] = useState<number>(NOTIFY_DURATION_DEFAULT_SEC);
  const [notifyTestBusy, setNotifyTestBusy] = useState(false);
  const [runtimeSaveBusy, setRuntimeSaveBusy] = useState(false);
  const [serverSaveBusy, setServerSaveBusy] = useState(false);
  const [webhookCopied, setWebhookCopied] = useState(false);
  const [webhookPayloadCopied, setWebhookPayloadCopied] = useState(false);
  const [autosaveBadge, setAutosaveBadge] = useState<{ visible: boolean; text: string }>({
    visible: false,
    text: '已自动保存',
  });
  const notifyModeBtnRefs = useRef<Array<HTMLButtonElement | null>>([]);
  const runtimeModeBtnRefs = useRef<Array<HTMLButtonElement | null>>([]);
  const bootstrapRef = useRef<DesktopBootstrap | null>(bootstrap);
  bootstrapRef.current = bootstrap;
  const autosaveTimerRef = useRef<number | null>(null);
  const webhookCopyTimerRef = useRef<number | null>(null);
  const webhookPayloadCopyTimerRef = useRef<number | null>(null);
  const instantSaveSeqRef = useRef<number>(0);
  const durationCommitTimerRef = useRef<number | null>(null);
  const [lanScanBusy, setLanScanBusy] = useState(false);
  const [lanScanStatus, setLanScanStatus] = useState('');
  const [lanScanItems, setLanScanItems] = useState<DiscoveredLANServer[]>([]);

  const wsRef = useRef<WebSocket | null>(null);
  const reconnectTimerRef = useRef<number | null>(null);
  const pingTimerRef = useRef<number | null>(null);
  const noticeTimerRef = useRef<number | null>(null);
  const epochRef = useRef<number>(0);
  const lastSeqRef = useRef<number>(0);
  const tabRef = useRef<Tab>(tab);
  tabRef.current = tab;
  const reconnectDelayRef = useRef<number>(2000);
  const lanScanSeqRef = useRef<number>(0);
  const lanScanAbortRef = useRef<AbortController | null>(null);
  const lanAutoScannedRef = useRef<boolean>(false);
  const remoteTokenOriginRef = useRef<string>('');

  const stopLiveTransport = useCallback(() => {
    if (reconnectTimerRef.current !== null) {
      window.clearTimeout(reconnectTimerRef.current);
      reconnectTimerRef.current = null;
    }
    if (pingTimerRef.current !== null) {
      window.clearInterval(pingTimerRef.current);
      pingTimerRef.current = null;
    }
    if (wsRef.current) {
      wsRef.current.onopen = null;
      wsRef.current.onmessage = null;
      wsRef.current.onclose = null;
      wsRef.current.close();
      wsRef.current = null;
    }
  }, []);

  const clearTargetState = useCallback(() => {
    lastSeqRef.current = 0;
    setOtps([]);
    setAccounts([]);
    setSettings(null);
    setSettingsForm({
      lanEnabled: false,
      listenAddr: '',
      otpTtlSeconds: 300,
      globalProxy: '',
      monitorSpam: true,
      allowedHostsText: '',
      authEnabled: false,
      newSharedSecret: '',
    });
    setInfo(null);
    setOAuthCaps([]);
    setPairing(null);
    setQrDataUrl('');
    setPairingBusy(false);
    setDevices([]);
    setLastPairedDevice(null);
    setTestingId('');
    setCheckingId('');
    setTogglingId('');
  }, []);

  const flashNotice = useCallback((kind: 'info' | 'success' | 'error', text: string) => {
    setNotice({ kind, text });
    if (noticeTimerRef.current !== null) {
      window.clearTimeout(noticeTimerRef.current);
      noticeTimerRef.current = null;
    }
    if (kind !== 'error') {
      noticeTimerRef.current = window.setTimeout(() => {
        setNotice(null);
        noticeTimerRef.current = null;
      }, 3500);
    }
  }, []);

  const flashAutosave = useCallback((text = '已自动保存') => {
    setAutosaveBadge({ visible: true, text });
    if (autosaveTimerRef.current !== null) {
      window.clearTimeout(autosaveTimerRef.current);
    }
    autosaveTimerRef.current = window.setTimeout(() => {
      setAutosaveBadge((prev) => ({ ...prev, visible: false }));
      autosaveTimerRef.current = null;
    }, 1900);
  }, []);

  useEffect(() => {
    return () => {
      if (autosaveTimerRef.current !== null) {
        window.clearTimeout(autosaveTimerRef.current);
      }
      if (webhookCopyTimerRef.current !== null) {
        window.clearTimeout(webhookCopyTimerRef.current);
      }
      if (webhookPayloadCopyTimerRef.current !== null) {
        window.clearTimeout(webhookPayloadCopyTimerRef.current);
      }
      if (durationCommitTimerRef.current !== null) {
        window.clearTimeout(durationCommitTimerRef.current);
      }
    };
  }, []);

  const switchTab = useCallback((next: Tab) => {
    setTab(next);
    setNotice(null);
  }, []);

  // 1-second timer for honest live countdown & local expiry pruning.
  useEffect(() => {
    const id = window.setInterval(() => {
      const t = Date.now();
      setNowMs(t);
      setOtps((prev) => prev.filter((item) => Date.parse(item.expiresAt) > t));
    }, 1000);
    return () => window.clearInterval(id);
  }, []);

  // Sync host desktop window maximize/restore events (double-click, Aero Snap, Win11 Snap Layouts).
  useEffect(() => {
    const onWinState = (e: Event) => {
      const detail = (e as CustomEvent<{ maximized?: boolean }>).detail;
      if (typeof detail?.maximized === 'boolean') {
        setWindowMaximized(detail.maximized);
      }
    };
    window.addEventListener('fy1otp:window-state', onWinState);
    return () => window.removeEventListener('fy1otp:window-state', onWinState);
  }, []);

  const hasCustomTitleBar = Boolean(bootstrap?.customTitleBar);
  const customWindowBadge = useMemo(
    () => extractCustomWindowBadge(bootstrap?.windowTitle),
    [bootstrap?.windowTitle]
  );

  useNonClientRegions(
    hasCustomTitleBar,
    `${connState}:${tab}:${accountModalOpen ? 1 : 0}:${oauthAccount ? 1 : 0}:${windowMaximized ? 1 : 0}`
  );

  const handleWindowMinimize = useCallback(() => {
    void api.minimizeDesktopWindow().catch(() => {});
  }, []);

  const handleWindowToggleMaximize = useCallback(() => {
    void api
      .toggleMaximizeDesktopWindow()
      .then((res) => setWindowMaximized(Boolean(res.maximized)))
      .catch(() => {});
  }, []);

  const handleWindowClose = useCallback(() => {
    void api.closeDesktopWindow().catch(() => {});
  }, []);

  const prefersReducedMotion = useCallback(() => {
    try {
      return window.matchMedia('(prefers-reduced-motion: reduce)').matches;
    } catch {
      return false;
    }
  }, []);

  const captureAccountFlipSnapshot = useCallback(() => {
    if (prefersReducedMotion()) return;
    const container = accountListRef.current;
    if (!container) return;
    const rows = container.querySelectorAll<HTMLElement>('.account-row[data-account-id]');
    if (rows.length < 2) return;
    const map = new Map<string, number>();
    rows.forEach((row) => {
      const id = row.dataset.accountId;
      if (id) map.set(id, row.getBoundingClientRect().top);
    });
    flipSnapshotRef.current = map;
  }, [prefersReducedMotion]);

  const handleSortModeChange = useCallback((next: string) => {
    const mode: AccountSortMode =
      next === 'created_desc' || next === 'created_asc' || next === 'platform' ? next : 'custom';
    captureAccountFlipSnapshot();
    setAccountSortMode(mode);
    try {
      window.localStorage.setItem('fy1otp_accounts_sort_mode', mode);
    } catch {
      // ignore storage errors
    }
  }, [captureAccountFlipSnapshot]);

  const accountPlatformBuckets = useMemo(() => collectPlatformCounts(accounts), [accounts]);

  useEffect(() => {
    if (
      accountPlatformFilter !== 'all' &&
      !accountPlatformBuckets.some((b) => b.id === accountPlatformFilter)
    ) {
      setAccountPlatformFilter('all');
    }
  }, [accountPlatformBuckets, accountPlatformFilter]);

  const visibleAccounts = useMemo(
    () =>
      filterAndSortAccounts(accounts, {
        platform: accountPlatformFilter,
        query: accountSearchQuery,
        sortMode: accountSortMode,
      }),
    [accounts, accountPlatformFilter, accountSearchQuery, accountSortMode]
  );

  // Smooth FLIP transition for keyboard ArrowUp/ArrowDown and sort-mode switching.
  useLayoutEffect(() => {
    const prevTops = flipSnapshotRef.current;
    if (!prevTops) return;
    flipSnapshotRef.current = null;
    if (dragState || prefersReducedMotion()) return;
    const container = accountListRef.current;
    if (!container) return;

    const rows = Array.from(container.querySelectorAll<HTMLElement>('.account-row[data-account-id]'));
    const moved: Array<{ el: HTMLElement; dy: number }> = [];
    // Phase 1: batch all DOM reads
    for (const el of rows) {
      const id = el.dataset.accountId;
      if (!id) continue;
      const oldTop = prevTops.get(id);
      if (oldTop === undefined) continue;
      const dy = oldTop - el.getBoundingClientRect().top;
      if (Math.abs(dy) >= 0.5) {
        moved.push({ el, dy });
      }
    }
    if (moved.length === 0) return;

    // Phase 2: batch inverted transforms without transition
    for (const { el, dy } of moved) {
      el.style.transition = 'none';
      el.style.transform = `translate3d(0, ${dy}px, 0)`;
    }
    // Single forced reflow before playing forward transition
    void container.getBoundingClientRect();

    // Phase 3: animate cleanly back to resting slot
    for (const { el } of moved) {
      el.style.transition = 'transform 190ms cubic-bezier(0.2, 0.9, 0.2, 1)';
      el.style.transform = 'translate3d(0, 0, 0)';
    }
    if (flipCleanupTimerRef.current !== null) {
      window.clearTimeout(flipCleanupTimerRef.current);
    }
    flipCleanupTimerRef.current = window.setTimeout(() => {
      flipCleanupTimerRef.current = null;
      for (const { el } of moved) {
        el.style.transition = '';
        el.style.transform = '';
      }
    }, 210);
  }, [visibleAccounts, dragState, prefersReducedMotion]);

  const commitAccountReorder = useCallback(
    async (nextIds: string[]) => {
      const prevAccounts = accounts;
      const prevIds = prevAccounts.map((a) => a.id);
      if (nextIds.length === prevIds.length && nextIds.every((id, i) => id === prevIds[i])) {
        return;
      }
      const byId = new Map(prevAccounts.map((a) => [a.id, a]));
      const optimistic = nextIds
        .map((id) => byId.get(id))
        .filter((a): a is EmailAccount => Boolean(a));
      if (optimistic.length !== prevAccounts.length) return;

      setAccounts(optimistic);
      try {
        const res = await api.reorderAccounts(nextIds);
        if (Array.isArray(res.accounts)) {
          setAccounts(res.accounts);
        }
      } catch (err) {
        setAccounts(prevAccounts);
        flashNotice('error', err instanceof Error ? err.message : '保存邮箱排序失败');
      }
    },
    [accounts, flashNotice]
  );

  const flushPendingSettle = useCallback(() => {
    if (dragSettleTimerRef.current !== null) {
      window.clearTimeout(dragSettleTimerRef.current);
      dragSettleTimerRef.current = null;
    }
    const commit = pendingSettleCommitRef.current;
    pendingSettleCommitRef.current = null;
    if (commit) {
      commit();
    }
  }, []);

  const buildRowShiftMap = useCallback(
    (visibleIds: readonly string[], rowTops: readonly number[], rowHeights: readonly number[], fromIndex: number, toIndex: number) => {
      const shifts = computeDragRowShifts(rowTops, rowHeights, fromIndex, toIndex);
      const map: Record<string, number> = {};
      for (let i = 0; i < visibleIds.length; i++) {
        if (shifts[i] !== 0) {
          map[visibleIds[i]] = shifts[i];
        }
      }
      return map;
    },
    []
  );

  const finishAccountDragWithSettle = useCallback(
    (cur: NonNullable<typeof activeDragPointerRef.current>, commitOrder: boolean) => {
      activeDragPointerRef.current = null;
      document.body.classList.remove('cscroll-dragging');

      const finalToIndex = commitOrder ? cur.toIndex : cur.fromIndex;
      const changed = commitOrder && finalToIndex !== cur.fromIndex;
      const nextIds = changed
        ? reorderVisibleAccountsByIndex(
            accounts.map((a) => a.id),
            cur.visibleIds,
            cur.fromIndex,
            finalToIndex
          )
        : null;

      const finalize = () => {
        if (cur.draggedEl) {
          cur.draggedEl.style.transform = '';
        }
        setDragState(null);
        if (nextIds) {
          void commitAccountReorder(nextIds);
        }
      };

      const settleDeltaY = computeDragSettleDeltaY(cur.rowTops, cur.rowHeights, cur.fromIndex, finalToIndex);
      const remainingTravel = Math.abs(settleDeltaY - cur.deltaY);
      const shouldAnimateSettle = !prefersReducedMotion() && (remainingTravel >= 0.5 || Math.abs(cur.deltaY) >= 0.5);

      if (!shouldAnimateSettle) {
        finalize();
        return;
      }

      const rowShifts = buildRowShiftMap(cur.visibleIds, cur.rowTops, cur.rowHeights, cur.fromIndex, finalToIndex);
      setDragState({
        draggedId: cur.draggedId,
        fromIndex: cur.fromIndex,
        toIndex: finalToIndex,
        phase: 'settling',
        settleDeltaY,
        rowShifts,
      });

      pendingSettleCommitRef.current = finalize;
      dragSettleTimerRef.current = window.setTimeout(() => {
        dragSettleTimerRef.current = null;
        const fn = pendingSettleCommitRef.current;
        pendingSettleCommitRef.current = null;
        if (fn) fn();
      }, 195);
    },
    [accounts, buildRowShiftMap, commitAccountReorder, prefersReducedMotion]
  );

  const cancelAccountDrag = useCallback(() => {
    const cur = activeDragPointerRef.current;
    if (!cur) return;
    finishAccountDragWithSettle(cur, false);
  }, [finishAccountDragWithSettle]);

  useEffect(() => {
    return () => {
      if (dragSettleTimerRef.current !== null) {
        window.clearTimeout(dragSettleTimerRef.current);
      }
      if (flipCleanupTimerRef.current !== null) {
        window.clearTimeout(flipCleanupTimerRef.current);
      }
      if (activeDragPointerRef.current) {
        activeDragPointerRef.current = null;
        document.body.classList.remove('cscroll-dragging');
      }
    };
  }, []);

  const handleAccountDragStart = useCallback(
    (accountId: string, e: React.PointerEvent<HTMLButtonElement>) => {
      if (e.button !== 0 || accountSortMode !== 'custom' || visibleAccounts.length < 2) return;
      flushPendingSettle();
      const container = accountListRef.current;
      if (!container) return;

      const rows = Array.from(container.querySelectorAll<HTMLElement>('.account-row[data-account-id]'));
      const visibleIds: string[] = [];
      const rowTops: number[] = [];
      const rowHeights: number[] = [];
      let draggedEl: HTMLElement | null = null;
      let fromIndex = -1;

      for (const row of rows) {
        const rid = row.dataset.accountId;
        if (!rid) continue;
        const rect = row.getBoundingClientRect();
        if (rid === accountId) {
          fromIndex = visibleIds.length;
          draggedEl = row;
        }
        visibleIds.push(rid);
        rowTops.push(rect.top);
        rowHeights.push(rect.height);
      }
      if (fromIndex < 0 || visibleIds.length < 2) return;

      e.preventDefault();
      e.stopPropagation();

      const firstTop = rowTops[0];
      const lastBottom = rowTops[rowTops.length - 1] + rowHeights[rowHeights.length - 1];
      const minDeltaY = firstTop - rowTops[fromIndex] - 6;
      const maxDeltaY = lastBottom - (rowTops[fromIndex] + rowHeights[fromIndex]) + 6;

      activeDragPointerRef.current = {
        pointerId: e.pointerId,
        draggedId: accountId,
        fromIndex,
        toIndex: fromIndex,
        startClientY: e.clientY,
        deltaY: 0,
        minDeltaY,
        maxDeltaY,
        visibleIds,
        rowTops,
        rowHeights,
        draggedEl,
      };
      document.body.classList.add('cscroll-dragging');
      setDragState({
        draggedId: accountId,
        fromIndex,
        toIndex: fromIndex,
        phase: 'dragging',
        settleDeltaY: 0,
        rowShifts: {},
      });
      try {
        e.currentTarget.setPointerCapture(e.pointerId);
      } catch {
        // ignore synthetic pointer capture failures
      }
    },
    [accountSortMode, flushPendingSettle, visibleAccounts.length]
  );

  const handleAccountDragMove = useCallback(
    (e: React.PointerEvent<HTMLButtonElement>) => {
      const cur = activeDragPointerRef.current;
      if (!cur || cur.pointerId !== e.pointerId) return;

      const rawDeltaY = e.clientY - cur.startClientY;
      const clampedDeltaY = Math.max(cur.minDeltaY, Math.min(cur.maxDeltaY, rawDeltaY));
      cur.deltaY = clampedDeltaY;

      if (cur.draggedEl) {
        const scale = prefersReducedMotion() ? 1 : 1.012;
        cur.draggedEl.style.transform = `translate3d(0, ${clampedDeltaY}px, 0) scale(${scale})`;
      }

      const initialCenterY = cur.rowTops[cur.fromIndex] + cur.rowHeights[cur.fromIndex] / 2;
      const nextToIndex = computeDragTargetIndex(
        cur.rowTops,
        cur.rowHeights,
        cur.fromIndex,
        initialCenterY + clampedDeltaY
      );

      if (nextToIndex !== cur.toIndex) {
        cur.toIndex = nextToIndex;
        const rowShifts = buildRowShiftMap(cur.visibleIds, cur.rowTops, cur.rowHeights, cur.fromIndex, nextToIndex);
        setDragState({
          draggedId: cur.draggedId,
          fromIndex: cur.fromIndex,
          toIndex: nextToIndex,
          phase: 'dragging',
          settleDeltaY: 0,
          rowShifts,
        });
      }
    },
    [buildRowShiftMap, prefersReducedMotion]
  );

  const handleAccountDragEnd = useCallback(
    (e: React.PointerEvent<HTMLButtonElement>) => {
      const cur = activeDragPointerRef.current;
      if (!cur || cur.pointerId !== e.pointerId) return;
      try {
        if (e.currentTarget.hasPointerCapture(e.pointerId)) {
          e.currentTarget.releasePointerCapture(e.pointerId);
        }
      } catch {
        // ignore release errors
      }
      finishAccountDragWithSettle(cur, true);
    },
    [finishAccountDragWithSettle]
  );

  const handleAccountHandleKeyDown = useCallback(
    (accountId: string, e: React.KeyboardEvent<HTMLButtonElement>) => {
      if (accountSortMode !== 'custom') return;
      if (e.key === 'Escape' && activeDragPointerRef.current) {
        e.preventDefault();
        cancelAccountDrag();
        return;
      }
      if (e.key === 'ArrowUp' || e.key === 'ArrowDown') {
        e.preventDefault();
        flushPendingSettle();
        const delta = e.key === 'ArrowUp' ? -1 : 1;
        const nextIds = moveAccountIdByStep(
          accounts.map((a) => a.id),
          visibleAccounts.map((a) => a.id),
          accountId,
          delta
        );
        if (nextIds.some((id, i) => id !== accounts[i]?.id)) {
          captureAccountFlipSnapshot();
          void commitAccountReorder(nextIds);
        }
      }
    },
    [accountSortMode, accounts, cancelAccountDrag, captureAccountFlipSnapshot, commitAccountReorder, flushPendingSettle, visibleAccounts]
  );

  // Escape cancels an active drag smoothly before closing any modal.
  useEffect(() => {
    const onKey = (e: KeyboardEvent) => {
      if (e.defaultPrevented) return;
      if (e.key === 'Escape') {
        if (activeDragPointerRef.current) {
          e.preventDefault();
          cancelAccountDrag();
          return;
        }
        setAccountModalOpen(false);
        setOAuthAccount(null);
      }
    };
    document.addEventListener('keydown', onKey);
    return () => document.removeEventListener('keydown', onKey);
  }, []);

  const loadAll = useCallback(async (expectedEpoch?: number) => {
    const ep = expectedEpoch ?? epochRef.current;
    let bootSnap: DesktopBootstrap | null = null;
    try {
      const boot = await api.getDesktopBootstrap();
      if (ep !== epochRef.current) return false;
      if (boot) {
        bootSnap = boot;
        setBootstrap(boot);
        if (typeof boot.windowMaximized === 'boolean') {
          setWindowMaximized(boot.windowMaximized);
        }
        setDesktopForm({
          mode: boot.prefs.mode,
          remoteUrl: boot.prefs.remoteUrl,
          newRemoteToken: '',
          startHidden: boot.prefs.startHidden,
          autoStart: boot.prefs.autoStart,
        });
        const loadedDuration = clampNotifyDurationSec(
          boot.prefs.notifyDurationSec ?? NOTIFY_DURATION_DEFAULT_SEC
        );
        setNotifyForm({
          notifyMode: boot.prefs.notifyMode ?? 'custom',
          notifyTrigger: boot.prefs.notifyTrigger ?? 'when_no_otp_input',
          notifyDurationSec: loadedDuration,
          notifySound: boot.prefs.notifySound ?? true,
          notifyHideCodeInNative: boot.prefs.notifyHideCodeInNative ?? true,
        });
        if (loadedDuration > 0) {
          setLastTimedDurationSec(loadedDuration);
        }
      }

      const [otpRes, accRes, setRes, infoRes, oauthRes, devRes] = await Promise.all([
        api.listOTPs(true),
        api.listAccounts(),
        api.getSettings(),
        api.info(),
        api.getOAuthProviders(),
        api.listDevices().catch(() => ({ devices: [] as PairedDevice[] })),
      ]);
      if (ep !== epochRef.current) return false;

      const fetchedSeq = otpRes.seq ?? 0;
      if (fetchedSeq >= lastSeqRef.current) {
        lastSeqRef.current = fetchedSeq;
        setOtps(otpRes.items ?? []);
      }
      setAccounts(accRes.accounts ?? []);
      setDevices(devRes.devices ?? []);
      setSettings(setRes);
      setInfo(infoRes);
      setOAuthCaps(oauthRes.providers ?? []);
      setSettingsForm({
        lanEnabled: setRes.lanEnabled,
        listenAddr: setRes.listenAddr,
        otpTtlSeconds: setRes.otpTtlSeconds,
        globalProxy: setRes.globalProxy,
        monitorSpam: setRes.monitorSpam ?? true,
        allowedHostsText: (setRes.allowedHosts ?? []).join(', '),
        authEnabled: setRes.authEnabled,
        newSharedSecret: '',
      });
      setConnError('');
      return true;
    } catch (err) {
      if (ep !== epochRef.current) return false;
      if (err instanceof APIError && err.status === 401) {
        setConnState('auth_required');
        setConnError('');
        return false;
      }
      setConnState('disconnected');
      setConnError(
        humanizeConnectionError(err, {
          isRemote: bootSnap?.prefs.mode === 'remote',
          remoteUrl: bootSnap?.prefs.remoteUrl,
        })
      );
      return false;
    }
  }, []);

  const connectWSRef = useRef<((ep?: number) => void) | null>(null);

  const scheduleReconnect = useCallback(
    (ep: number) => {
      if (reconnectTimerRef.current !== null) {
        window.clearTimeout(reconnectTimerRef.current);
      }
      const delay = reconnectDelayRef.current;
      reconnectDelayRef.current = Math.min(15000, Math.round(delay * 1.6));
      reconnectTimerRef.current = window.setTimeout(async () => {
        reconnectTimerRef.current = null;
        if (ep !== epochRef.current) return;
        const ok = await loadAll(ep);
        if (ep !== epochRef.current) return;
        if (ok) {
          connectWSRef.current?.(ep);
        } else {
          setConnState((prev) => {
            if (prev === 'auth_required') return prev;
            scheduleReconnect(ep);
            return 'disconnected';
          });
        }
      }, delay);
    },
    [loadAll]
  );

  const connectWS = useCallback(
    (expectedEpoch?: number) => {
      const ep = expectedEpoch ?? epochRef.current;
      stopLiveTransport();
      if (ep !== epochRef.current) return;

      setConnState('connecting');
      const ws = new WebSocket(wsURL());
      wsRef.current = ws;

      ws.onopen = () => {
        if (ep !== epochRef.current) {
          ws.close();
          return;
        }
        reconnectDelayRef.current = 2000;
        setConnState('connected');
        setConnError('');
        pingTimerRef.current = window.setInterval(() => {
          if (ws.readyState === WebSocket.OPEN) {
            ws.send(JSON.stringify({ type: 'ping' }));
          }
        }, 20000);
      };

      ws.onmessage = (evt) => {
        if (ep !== epochRef.current) return;
        try {
          const msg = JSON.parse(evt.data as string) as { type: string; seq?: number; data?: unknown };
          if (msg.type === 'pong') return;

          if (msg.type === 'snapshot') {
            lastSeqRef.current = msg.seq ?? 0;
            const snap = msg.data as
              | { otps?: OTPEntry[]; accounts?: AccountStatus[]; devices?: PairedDevice[] }
              | undefined;
            setOtps(snap?.otps ?? []);
            if (snap?.devices) {
              setDevices(snap.devices);
            }
            if (snap?.accounts) {
              const statusMap = new Map(snap.accounts.map((a) => [a.accountId, a]));
              setAccounts((prev) =>
                prev.map((acc) => {
                  const st = statusMap.get(acc.id);
                  return st ? { ...acc, status: st } : acc;
                })
              );
            }
            return;
          }

          // Enforce strict monotonic seq ordering; resync via fresh snapshot on gap.
          if (typeof msg.seq === 'number' && msg.seq > 0) {
            if (msg.seq <= lastSeqRef.current) {
              return;
            }
            if (lastSeqRef.current > 0 && msg.seq > lastSeqRef.current + 1) {
              void loadAll(ep).then((ok) => {
                if (ok && ep === epochRef.current) connectWSRef.current?.(ep);
              });
              return;
            }
            lastSeqRef.current = msg.seq;
          }

          switch (msg.type) {
            case 'otp.new': {
              const entry = msg.data as OTPEntry;
              setOtps((prev) => [entry, ...prev.filter((x) => x.id !== entry.id)]);
              break;
            }
            case 'otp.used': {
              const d = msg.data as { id: string; usedAt: string };
              setOtps((prev) => prev.map((x) => (x.id === d.id ? { ...x, usedAt: d.usedAt } : x)));
              break;
            }
            case 'otp.deleted': {
              const d = msg.data as { id: string };
              setOtps((prev) => prev.filter((x) => x.id !== d.id));
              break;
            }
            case 'otp.cleared': {
              setOtps([]);
              break;
            }
            case 'account.status': {
              const st = msg.data as AccountStatus;
              setAccounts((prev) =>
                prev.map((acc) => (acc.id === st.accountId ? { ...acc, status: st } : acc))
              );
              break;
            }
            case 'account_sync.claimed': {
              const d = msg.data as AccountSyncClaimedEvent | undefined;
              if (d?.syncId) {
                setAccountSyncClaimed(d);
              }
              break;
            }
            case 'pairing.claimed': {
              const d = msg.data as { pairId?: string; device?: PairedDevice } | undefined;
              if (d?.device) {
                const dev = d.device;
                setDevices((prev) => [dev, ...prev.filter((x) => x.id !== dev.id)]);
                setLastPairedDevice(dev);
                setPairing(null);
                setQrDataUrl('');
                if (tabRef.current !== 'pairing') {
                  flashNotice('success', `已成功配对手机设备: ${dev.name}`);
                }
              }
              break;
            }
            case 'device.updated': {
              const dev = msg.data as PairedDevice | undefined;
              if (dev?.id) {
                setDevices((prev) => [dev, ...prev.filter((x) => x.id !== dev.id)]);
              }
              break;
            }
            case 'device.removed': {
              const d = msg.data as { id?: string } | undefined;
              if (d?.id) {
                setDevices((prev) => prev.filter((x) => x.id !== d.id));
                setLastPairedDevice((prev) => (prev?.id === d.id ? null : prev));
              }
              break;
            }
          }
        } catch {
          // ignore malformed frames
        }
      };

      ws.onclose = () => {
        if (pingTimerRef.current !== null) {
          window.clearInterval(pingTimerRef.current);
          pingTimerRef.current = null;
        }
        if (ep !== epochRef.current) return;
        setConnState((prev) => {
          if (prev === 'auth_required') return prev;
          scheduleReconnect(ep);
          return 'disconnected';
        });
      };
    },
    [loadAll, scheduleReconnect, stopLiveTransport]
  );

  connectWSRef.current = connectWS;

  const reconnectFresh = useCallback(async () => {
    const ep = ++epochRef.current;
    reconnectDelayRef.current = 2000;
    stopLiveTransport();
    clearTargetState();
    const ok = await loadAll(ep);
    if (ep !== epochRef.current) return;
    if (ok) {
      connectWS(ep);
    } else {
      setConnState((prev) => {
        if (prev === 'auth_required') return prev;
        scheduleReconnect(ep);
        return 'disconnected';
      });
    }
  }, [clearTargetState, connectWS, loadAll, scheduleReconnect, stopLiveTransport]);

  useEffect(() => {
    void reconnectFresh();
    return () => {
      epochRef.current++;
      stopLiveTransport();
      if (noticeTimerRef.current !== null) window.clearTimeout(noticeTimerRef.current);
    };
  }, [reconnectFresh, stopLiveTransport]);

  // Poll active OAuth flow status until completed/failed/expired.
  useEffect(() => {
    if (!oauthFlow || oauthFlow.state !== 'pending') return;
    const id = window.setInterval(async () => {
      try {
        const st = await api.oauthStatus(oauthFlow.flowId);
        setOAuthFlow(st);
        if (st.state === 'completed') {
          flashNotice('success', 'OAuth 授权已完成, 邮箱监听器已自动启动.');
          await loadAll();
          window.setTimeout(() => {
            setOAuthAccount(null);
            setOAuthFlow(null);
          }, 900);
        }
      } catch {
        // ignore transient poll error
      }
    }, 2000);
    return () => window.clearInterval(id);
  }, [oauthFlow, flashNotice, loadAll]);

  const activeUnusedCount = useMemo(() => otps.filter((o) => !o.usedAt).length, [otps]);

  async function handleUnlock(e: React.FormEvent) {
    e.preventDefault();
    if (!unlockSecret.trim()) {
      setUnlockError('请输入访问密钥');
      return;
    }
    setUnlockBusy(true);
    setUnlockError('');
    try {
      await api.loginSession(unlockSecret.trim());
      setUnlockSecret('');
      const ok = await loadAll();
      if (ok) connectWS();
    } catch (err) {
      setUnlockError(err instanceof Error ? err.message : '密钥错误');
    } finally {
      setUnlockBusy(false);
    }
  }

  async function copyCode(entry: OTPEntry) {
    try {
      if (bootstrap?.isDesktop) {
        // Route through OS-native privacy clipboard bridge (Windows Win+V/Cloud exclusion, macOS Concealed+CurrentHostOnly).
        await api.copyDesktopSecret(entry.code);
      } else {
        await navigator.clipboard.writeText(entry.code);
      }
      setCopiedId(entry.id);
      window.setTimeout(() => setCopiedId((cur) => (cur === entry.id ? '' : cur)), 1500);
    } catch (err) {
      flashNotice(
        'error',
        err instanceof Error && err.message ? err.message : '复制失败, 请选中验证码手动复制.'
      );
      return;
    }
    if (!entry.usedAt) {
      try {
        await api.markUsed(entry.id);
      } catch {
        flashNotice('info', '验证码已复制, 但自动标记已读失败, 请稍后手动标记.');
      }
    }
  }

  async function handleMarkUsed(id: string) {
    try {
      await api.markUsed(id);
    } catch (err) {
      flashNotice('error', err instanceof Error ? err.message : '操作失败');
    }
  }

  async function handleDeleteOTP(id: string) {
    try {
      await api.deleteOTP(id);
    } catch (err) {
      flashNotice('error', err instanceof Error ? err.message : '删除失败');
    }
  }

  async function handleClearOTPs() {
    try {
      await api.clearOTPs();
      flashNotice('info', '已清空内存中的验证码记录.');
    } catch (err) {
      flashNotice('error', err instanceof Error ? err.message : '清空失败');
    }
  }

  async function handleQuickSimulate() {
    setSimBusy(true);
    try {
      const r = await api.simulateOTP({
        channel: simChannel,
        sender: simSender,
        body: simBody,
      });
      if (!r.accepted) {
        flashNotice('error', `未提取到验证码 (${r.reason ?? 'unknown'})`);
      } else {
        flashNotice('success', '模拟验证码已推送到实时列表.');
      }
    } catch (err) {
      flashNotice('error', err instanceof Error ? err.message : '模拟发送失败');
    } finally {
      setSimBusy(false);
    }
  }

  function openNewAccountModal() {
    setEditingAccount(null);
    setAccountModalOpen(true);
  }

  function openEditAccountModal(acc: EmailAccount) {
    setEditingAccount(acc);
    setAccountModalOpen(true);
  }

  async function handleSubmitAccount(payload: AccountFormPayload, editingId?: string) {
    const savedAcc = editingId
      ? await api.updateAccount(editingId, payload)
      : await api.createAccount(payload);
    setAccountModalOpen(false);
    await loadAll();

    const needsOAuth = savedAcc.authType !== 'password' && !savedAcc.hasOAuthToken;
    if (needsOAuth) {
      const canAutoStart =
        savedAcc.authType === 'oauth_microsoft' ||
        (savedAcc.authType === 'oauth_google' && Boolean(savedAcc.oauthClientId));
      void openOAuthModal(savedAcc, canAutoStart);
    } else {
      flashNotice('success', editingId ? '邮箱账号已更新并重启监听.' : '邮箱账号已添加并开始监听.');
    }
  }

  async function handleTestAccount(acc: EmailAccount) {
    if (testingId === acc.id) return;
    setTestingId(acc.id);
    flashNotice('info', `正在测试 ${acc.name} 连接…`);
    try {
      const res = await api.testAccount(acc.id);
      flashNotice(
        res.ok ? 'success' : 'error',
        `${acc.name} 连接测试${res.ok ? '成功' : '失败'}: ${res.message}`
      );
    } catch (err) {
      flashNotice(
        'error',
        `${acc.name} 连接测试失败: ${err instanceof Error ? err.message : '未知错误'}`
      );
    } finally {
      setTestingId((cur) => (cur === acc.id ? '' : cur));
    }
  }

  async function handleCheckAccountNow(acc: EmailAccount) {
    if (!acc.enabled || checkingId === acc.id) return;
    setCheckingId(acc.id);
    try {
      await api.checkAccountNow(acc.id);
      flashNotice('info', `已触发 ${acc.name} 立即检查最新邮件.`);
    } catch (err) {
      flashNotice('error', err instanceof Error ? err.message : '触发检查失败');
    } finally {
      setCheckingId((cur) => (cur === acc.id ? '' : cur));
    }
  }

  async function handleRefreshAll() {
    if (refreshingAll || connState === 'auth_required') return;
    setRefreshingAll(true);
    try {
      const checkRes = await api.checkAllAccountsNow();
      const loaded = await loadAll();
      if (loaded && connState !== 'connected') {
        connectWS();
      }
      if (checkRes.triggered > 0) {
        flashNotice('info', `已一键刷新, 唤醒 ${checkRes.triggered} 个已启用邮箱检查最新邮件.`);
      } else if (accounts.length > 0) {
        flashNotice('info', '已刷新最新列表 (当前暂无已启用的邮箱监听).');
      } else {
        flashNotice('info', '已刷新最新实时验证码列表.');
      }
    } catch (err) {
      flashNotice('error', err instanceof Error ? err.message : '一键刷新失败');
    } finally {
      setRefreshingAll(false);
    }
  }

  async function handleToggleAccount(acc: EmailAccount) {
    if (togglingId === acc.id) return;
    setTogglingId(acc.id);
    try {
      await api.updateAccount(acc.id, { enabled: !acc.enabled });
      await loadAll();
    } catch (err) {
      flashNotice('error', err instanceof Error ? err.message : '切换失败');
    } finally {
      setTogglingId((cur) => (cur === acc.id ? '' : cur));
    }
  }

  async function handleDeleteAccount(acc: EmailAccount) {
    if (!window.confirm(`确定删除邮箱监听 "${acc.name}" 吗?`)) return;
    try {
      await api.deleteAccount(acc.id);
      await loadAll();
      flashNotice('info', `已删除账号 ${acc.name}.`);
    } catch (err) {
      flashNotice('error', err instanceof Error ? err.message : '删除失败');
    }
  }

  async function launchOAuthFlow(
    acc: EmailAccount,
    mode: 'pkce_loopback' | 'device_code',
    customClientId: string,
    clientSecret: string
  ) {
    const provider = acc.authType === 'oauth_google' ? 'google' : 'microsoft';
    const trimmedCid = customClientId.trim();
    const trimmedSec = clientSecret.trim();
    if (provider === 'google' && !trimmedCid) {
      setOAuthErr('Google OAuth 需要填写或导入桌面应用 Client ID');
      return;
    }
    setOAuthErr('');
    setOAuthBusy(true);
    try {
      const patch: Record<string, unknown> = {};
      if (trimmedCid !== (acc.oauthClientId || '')) {
        patch.oauthClientId = trimmedCid;
      }
      if (trimmedSec !== '') {
        patch.oauthClientSecret = trimmedSec;
      }
      if (Object.keys(patch).length > 0) {
        await api.updateAccount(acc.id, patch);
      }
      const flow = await api.startOAuth({
        provider,
        mode,
        accountId: acc.id,
        clientId: trimmedCid || undefined,
        clientSecret: trimmedSec || undefined,
      });
      setOAuthFlow(flow);
    } catch (err) {
      setOAuthErr(err instanceof Error ? err.message : '启动授权失败');
    } finally {
      setOAuthBusy(false);
    }
  }

  async function openOAuthModal(acc: EmailAccount, autoStart = false) {
    const defaultMode = acc.authType === 'oauth_microsoft' ? 'device_code' : 'pkce_loopback';
    setOAuthAccount(acc);
    setOAuthClientId(acc.oauthClientId || '');
    setOAuthClientSecret('');
    setOAuthMode(defaultMode);
    setOAuthFlow(null);
    setOAuthCopied(false);
    setOAuthLinkCopied(false);
    setOAuthErr('');
    if (autoStart) {
      await launchOAuthFlow(acc, defaultMode, acc.oauthClientId || '', '');
    }
  }

  async function handleStartOAuth(e: React.FormEvent) {
    e.preventDefault();
    if (!oauthAccount) return;
    await launchOAuthFlow(oauthAccount, oauthMode, oauthClientId, oauthClientSecret);
  }

  async function openExternalURL(uri: string) {
    if (bootstrap?.isDesktop) {
      try {
        await api.openDesktopURL(uri);
        return;
      } catch {
        // fall through to window.open
      }
    }
    window.open(uri, '_blank', 'noopener,noreferrer');
  }

  async function copyDeviceCodeAndOpen(code: string, uri: string) {
    try {
      await navigator.clipboard.writeText(code);
      setOAuthCopied(true);
      window.setTimeout(() => setOAuthCopied(false), 2000);
    } catch {
      // ignore clipboard errors; still open login URL
    }
    await openExternalURL(uri);
  }

  async function copyOAuthLink(uri: string) {
    try {
      await navigator.clipboard.writeText(uri);
      setOAuthLinkCopied(true);
      window.setTimeout(() => setOAuthLinkCopied(false), 2000);
    } catch {
      flashNotice('error', '复制链接失败, 请手动复制下方地址.');
    }
  }

  async function handleGeneratePairing() {
    const ep = epochRef.current;
    setPairingBusy(true);
    try {
      const ps = await api.createPairing();
      if (ep !== epochRef.current) return;
      const url = await QRCode.toDataURL(ps.qrPayload, { width: 184, margin: 1 });
      if (ep !== epochRef.current) return;
      setPairing(ps);
      setQrDataUrl(url);
      setLastPairedDevice(null);
    } catch (err) {
      if (ep !== epochRef.current) return;
      flashNotice('error', err instanceof Error ? err.message : '生成配对码失败');
    } finally {
      if (ep === epochRef.current) {
        setPairingBusy(false);
      }
    }
  }

  async function handleQuickEnableLanOnly() {
    const ep = epochRef.current;
    setPairingBusy(true);
    try {
      const updated = await api.updateSettings({ lanEnabled: true });
      if (ep !== epochRef.current) return;
      setSettings(updated);
      setSettingsForm((prev) => ({
        ...prev,
        lanEnabled: updated.lanEnabled,
        listenAddr: updated.listenAddr,
      }));
      const [freshInfo, freshBoot] = await Promise.all([
        api.info(),
        bootstrap?.isDesktop ? api.getDesktopBootstrap() : Promise.resolve(null),
      ]);
      if (ep !== epochRef.current) return;
      setInfo(freshInfo);
      if (freshBoot) setBootstrap(freshBoot);

      if (!freshInfo.lanEnabled) {
        flashNotice('error', '局域网监听尚未就绪, 请检查监听地址或重启服务后重试.');
        return;
      }
      flashNotice('success', '已开启局域网接入, 可直接复制下方地址配置 iPhone 快捷指令.');
    } catch (err) {
      if (ep !== epochRef.current) return;
      flashNotice('error', err instanceof Error ? err.message : '开启局域网监听失败');
    } finally {
      if (ep === epochRef.current) {
        setPairingBusy(false);
      }
    }
  }

  async function handleQuickEnableLanAndPair() {
    const ep = epochRef.current;
    setPairingBusy(true);
    try {
      const updated = await api.updateSettings({ lanEnabled: true });
      if (ep !== epochRef.current) return;
      setSettings(updated);
      setSettingsForm((prev) => ({
        ...prev,
        lanEnabled: updated.lanEnabled,
        listenAddr: updated.listenAddr,
      }));
      const [freshInfo, freshBoot] = await Promise.all([
        api.info(),
        bootstrap?.isDesktop ? api.getDesktopBootstrap() : Promise.resolve(null),
      ]);
      if (ep !== epochRef.current) return;
      setInfo(freshInfo);
      if (freshBoot) setBootstrap(freshBoot);

      if (!freshInfo.lanEnabled) {
        flashNotice('error', '局域网监听尚未就绪, 请检查监听地址或重启服务后重试.');
        return;
      }
      const ps = await api.createPairing();
      if (ep !== epochRef.current) return;
      const url = await QRCode.toDataURL(ps.qrPayload, { width: 184, margin: 1 });
      if (ep !== epochRef.current) return;
      setPairing(ps);
      setQrDataUrl(url);
      setLastPairedDevice(null);
      flashNotice('success', '已开启局域网接入并生成最新 5 分钟配对二维码.');
    } catch (err) {
      if (ep !== epochRef.current) return;
      flashNotice('error', err instanceof Error ? err.message : '开启局域网监听失败');
    } finally {
      if (ep === epochRef.current) {
        setPairingBusy(false);
      }
    }
  }

  async function handleRemoveDevice(dev: PairedDevice) {
    try {
      await api.deleteDevice(dev.id);
      setDevices((prev) => prev.filter((x) => x.id !== dev.id));
      setLastPairedDevice((prev) => (prev?.id === dev.id ? null : prev));
      flashNotice('info', `已移除设备记录: ${dev.name}`);
    } catch (err) {
      flashNotice('error', err instanceof Error ? err.message : '移除设备失败');
    }
  }

  function formatRelativeTime(iso: string): string {
    const ts = Date.parse(iso);
    if (!Number.isFinite(ts)) return '-';
    const diffSec = Math.max(0, Math.floor((nowMs - ts) / 1000));
    if (diffSec < 15) return '刚刚';
    if (diffSec < 60) return `${diffSec} 秒前`;
    const diffMin = Math.floor(diffSec / 60);
    if (diffMin < 60) return `${diffMin} 分钟前`;
    const diffHr = Math.floor(diffMin / 60);
    if (diffHr < 24) return `${diffHr} 小时前`;
    return new Date(ts).toLocaleString('zh-CN', { hour12: false });
  }

  async function handleEnsureDesktopFirewall() {
    if (!bootstrap?.isDesktop) return;
    setFirewallBusy(true);
    try {
      const freshBoot = await api.ensureDesktopFirewall();
      setBootstrap(freshBoot);
      flashNotice('success', 'Windows 防火墙局域网子网放行规则已写入生效.');
    } catch (err) {
      const freshBoot = await api.getDesktopBootstrap();
      if (freshBoot) setBootstrap(freshBoot);
      flashNotice('error', err instanceof Error ? err.message : '配置 Windows 防火墙失败');
    } finally {
      setFirewallBusy(false);
    }
  }

  async function handleSaveSettings(e?: React.FormEvent) {
    e?.preventDefault();
    if (!settings || serverSaveBusy) return;
    setServerSaveBusy(true);
    try {
      const hosts = settingsForm.allowedHostsText
        .split(',')
        .map((s) => s.trim())
        .filter(Boolean);
      const trimmedListen = settingsForm.listenAddr.trim();
      const updated = await api.updateSettings({
        lanEnabled: settingsForm.lanEnabled,
        listenAddr: trimmedListen || undefined,
        otpTtlSeconds: Number(settingsForm.otpTtlSeconds) || 300,
        globalProxy: settingsForm.globalProxy.trim(),
        monitorSpam: settingsForm.monitorSpam,
        allowedHosts: hosts,
        authEnabled: settingsForm.authEnabled,
        newSharedSecret: settingsForm.authEnabled
          ? settingsForm.newSharedSecret.trim() || undefined
          : undefined,
      });
      setSettings(updated);
      setSettingsForm({
        lanEnabled: updated.lanEnabled,
        listenAddr: updated.listenAddr,
        otpTtlSeconds: updated.otpTtlSeconds,
        globalProxy: updated.globalProxy,
        monitorSpam: updated.monitorSpam ?? true,
        allowedHostsText: (updated.allowedHosts ?? []).join(', '),
        authEnabled: updated.authEnabled,
        newSharedSecret: '',
      });
      const [freshInfo, freshBoot] = await Promise.all([
        api.info().catch(() => null),
        bootstrap?.isDesktop ? api.getDesktopBootstrap() : Promise.resolve(null),
      ]);
      if (freshInfo) setInfo(freshInfo);
      if (freshBoot) setBootstrap(freshBoot);

      const isLocalDesktop = Boolean(bootstrap?.isDesktop && bootstrap.prefs.mode === 'local');
      if (isLocalDesktop) {
        flashAutosave('服务配置已保存并生效');
      } else {
        flashAutosave('服务配置已保存');
        flashNotice('success', '服务配置已保存 (无头服务端修改监听地址或端口需重启服务生效).');
      }
    } catch (err) {
      flashNotice('error', err instanceof Error ? err.message : '保存设置失败');
    } finally {
      setServerSaveBusy(false);
    }
  }

  const revertServerSettingsDraft = useCallback(() => {
    if (!settings) return;
    setSettingsForm({
      lanEnabled: settings.lanEnabled,
      listenAddr: settings.listenAddr,
      otpTtlSeconds: settings.otpTtlSeconds,
      globalProxy: settings.globalProxy,
      monitorSpam: settings.monitorSpam ?? true,
      allowedHostsText: (settings.allowedHosts ?? []).join(', '),
      authEnabled: settings.authEnabled,
      newSharedSecret: '',
    });
  }, [settings]);

  const canonicalRemoteOrigin = useCallback((raw: string): string => {
    try {
      const u = new URL(raw.trim());
      if ((u.protocol !== 'http:' && u.protocol !== 'https:') || !u.host) return '';
      return u.origin.toLowerCase();
    } catch {
      return '';
    }
  }, []);

  const updateRemoteUrlDraft = useCallback(
    (nextUrl: string) => {
      setDesktopForm((prev) => {
        const prevOrigin = remoteTokenOriginRef.current || canonicalRemoteOrigin(prev.remoteUrl);
        const nextOrigin = canonicalRemoteOrigin(nextUrl);
        const shouldClearToken =
          prev.newRemoteToken !== '' &&
          ((prevOrigin !== '' && nextOrigin !== '' && prevOrigin !== nextOrigin) ||
            (prevOrigin !== '' && nextUrl.trim() === ''));
        if (shouldClearToken) {
          remoteTokenOriginRef.current = '';
        }
        return {
          ...prev,
          remoteUrl: nextUrl,
          newRemoteToken: shouldClearToken ? '' : prev.newRemoteToken,
        };
      });
    },
    [canonicalRemoteOrigin]
  );

  const cancelDesktopLANScan = useCallback((showCanceledMsg = false) => {
    lanScanSeqRef.current++;
    const hadAbort = lanScanAbortRef.current !== null;
    if (lanScanAbortRef.current) {
      lanScanAbortRef.current.abort();
      lanScanAbortRef.current = null;
    }
    setLanScanBusy(false);
    if (showCanceledMsg && hadAbort) {
      setLanScanStatus('已取消扫描.');
    }
  }, []);

  const selectDiscoveredLAN = useCallback(
    (item: DiscoveredLANServer, autoSelected: boolean) => {
      const nextOrigin = canonicalRemoteOrigin(item.url);
      setDesktopForm((prev) => {
        const keepSameOriginDraft =
          prev.newRemoteToken !== '' &&
          remoteTokenOriginRef.current !== '' &&
          remoteTokenOriginRef.current === nextOrigin;
        if (!keepSameOriginDraft) {
          remoteTokenOriginRef.current = '';
        }
        return {
          ...prev,
          remoteUrl: item.url,
          newRemoteToken: keepSameOriginDraft ? prev.newRemoteToken : '',
        };
      });
      const authLabel = item.authRequired ? '需访问密钥' : '免鉴权';
      setLanScanStatus(
        autoSelected
          ? `已自动选中 ${item.url} (${authLabel}), 点击下方确认按钮即可连接.`
          : `已选中 ${item.url} (${authLabel}), 点击下方确认按钮即可连接.`
      );
    },
    [canonicalRemoteOrigin]
  );

  const runDesktopLANScan = useCallback(
    async (silent: boolean) => {
      if (!bootstrap?.isDesktop) return;
      cancelDesktopLANScan(false);
      const seq = ++lanScanSeqRef.current;
      const ctrl = new AbortController();
      lanScanAbortRef.current = ctrl;
      setLanScanBusy(true);
      setLanScanItems([]);
      setLanScanStatus(silent ? '正在自动搜索局域网内的 Fy1OTP 服务…' : '正在扫描局域网内的 Fy1OTP 服务…');

      try {
        const res = await api.discoverDesktopLAN({
          signal: ctrl.signal,
          includeSubnetFallback: !silent,
        });
        if (seq !== lanScanSeqRef.current) return;
        const items = res.items || [];
        setLanScanItems(items);
        if (items.length === 1) {
          selectDiscoveredLAN(items[0], true);
        } else if (items.length > 1) {
          setLanScanStatus(`发现 ${items.length} 台局域网 Fy1OTP 服务, 请点击选择一台:`);
        } else {
          setLanScanStatus(
            '未发现局域网内的 Fy1OTP 服务 (请确认目标主机已开启局域网接入且防火墙允许 UDP 18493, 也可直接手动输入地址).'
          );
        }
      } catch (err) {
        if (seq !== lanScanSeqRef.current) return;
        if (err instanceof DOMException && err.name === 'AbortError') return;
        setLanScanStatus(err instanceof Error ? `扫描失败: ${err.message}` : '扫描局域网失败');
      } finally {
        if (seq === lanScanSeqRef.current) {
          lanScanAbortRef.current = null;
          setLanScanBusy(false);
        }
      }
    },
    [bootstrap?.isDesktop, cancelDesktopLANScan, selectDiscoveredLAN]
  );

  // One-shot silent LAN auto-discovery ONLY when entering Settings in Remote Mode (or switching to Remote Mode).
  // Never re-triggers when the user manually clears an existing remoteUrl to type a new one.
  const desktopRemoteUrlRef = useRef<string>(desktopForm.remoteUrl);
  desktopRemoteUrlRef.current = desktopForm.remoteUrl;

  useEffect(() => {
    if (!bootstrap?.isDesktop || tab !== 'settings' || desktopForm.mode !== 'remote') {
      lanAutoScannedRef.current = false;
      return;
    }
    if (lanAutoScannedRef.current) return;
    lanAutoScannedRef.current = true;
    if (desktopRemoteUrlRef.current.trim() === '') {
      void runDesktopLANScan(true);
    }
  }, [bootstrap?.isDesktop, tab, desktopForm.mode, runDesktopLANScan]);

  const saveDesktopInstantPatch = useCallback(
    async (
      patch: Partial<{
        notifyMode: DesktopNotifyMode;
        notifyTrigger: DesktopNotifyTrigger;
        notifyDurationSec: number;
        notifySound: boolean;
        autoStart: boolean;
        startHidden: boolean;
      }>,
      successLabel = '已自动保存'
    ) => {
      const seq = ++instantSaveSeqRef.current;
      try {
        const boot = await api.updateDesktopPrefs(patch);
        if (seq !== instantSaveSeqRef.current) return;
        setBootstrap(boot);
        setDesktopForm((prev) => ({
          ...prev,
          autoStart: boot.prefs.autoStart,
          startHidden: boot.prefs.startHidden,
        }));
        const savedDuration = clampNotifyDurationSec(
          boot.prefs.notifyDurationSec ?? NOTIFY_DURATION_DEFAULT_SEC
        );
        setNotifyForm({
          notifyMode: boot.prefs.notifyMode ?? 'custom',
          notifyTrigger: boot.prefs.notifyTrigger ?? 'when_no_otp_input',
          notifyDurationSec: savedDuration,
          notifySound: boot.prefs.notifySound ?? true,
          notifyHideCodeInNative: boot.prefs.notifyHideCodeInNative ?? true,
        });
        if (savedDuration > 0) {
          setLastTimedDurationSec(savedDuration);
        }
        flashAutosave(successLabel);
      } catch (err) {
        if (seq !== instantSaveSeqRef.current) return;
        const saved = bootstrapRef.current?.prefs;
        if (saved) {
          if (patch.autoStart !== undefined || patch.startHidden !== undefined) {
            setDesktopForm((prev) => ({
              ...prev,
              autoStart: saved.autoStart,
              startHidden: saved.startHidden,
            }));
          }
          if (
            patch.notifyMode !== undefined ||
            patch.notifyTrigger !== undefined ||
            patch.notifyDurationSec !== undefined ||
            patch.notifySound !== undefined
          ) {
            const restoredDuration = clampNotifyDurationSec(
              saved.notifyDurationSec ?? NOTIFY_DURATION_DEFAULT_SEC
            );
            setNotifyForm({
              notifyMode: saved.notifyMode ?? 'custom',
              notifyTrigger: saved.notifyTrigger ?? 'when_no_otp_input',
              notifyDurationSec: restoredDuration,
              notifySound: saved.notifySound ?? true,
              notifyHideCodeInNative: saved.notifyHideCodeInNative ?? true,
            });
            if (restoredDuration > 0) {
              setLastTimedDurationSec(restoredDuration);
            }
          }
        }
        flashNotice('error', err instanceof Error ? err.message : '自动保存桌面偏好失败');
      }
    },
    [flashAutosave, flashNotice]
  );

  const commitNotifyDuration = useCallback(
    (sec: number, immediate: boolean) => {
      if (durationCommitTimerRef.current !== null) {
        window.clearTimeout(durationCommitTimerRef.current);
        durationCommitTimerRef.current = null;
      }
      const clamped = clampNotifyDurationSec(sec);
      const label = clamped === 0 ? '已切换为手动关闭' : `停留时长已保存 (${clamped} 秒)`;
      if (immediate) {
        void saveDesktopInstantPatch({ notifyDurationSec: clamped }, label);
        return;
      }
      durationCommitTimerRef.current = window.setTimeout(() => {
        durationCommitTimerRef.current = null;
        void saveDesktopInstantPatch({ notifyDurationSec: clamped }, label);
      }, 320);
    },
    [saveDesktopInstantPatch]
  );

  const revertDesktopRuntimeDraft = useCallback(() => {
    cancelDesktopLANScan(false);
    setLanScanItems([]);
    setLanScanStatus('');
    remoteTokenOriginRef.current = '';
    const saved = bootstrapRef.current?.prefs;
    if (!saved) return;
    setDesktopForm((prev) => ({
      ...prev,
      mode: saved.mode,
      remoteUrl: saved.remoteUrl,
      newRemoteToken: '',
    }));
  }, [cancelDesktopLANScan]);

  async function handleSaveDesktopPrefs(e?: React.FormEvent) {
    e?.preventDefault();
    if (runtimeSaveBusy) return;
    if (desktopForm.mode === 'remote' && !desktopForm.remoteUrl.trim()) {
      flashNotice('error', '远程模式需要填写目标主机地址 (例如 http://192.168.1.10:18492).');
      return;
    }
    setRuntimeSaveBusy(true);
    try {
      // Tear down old target transport & state BEFORE switching so stale remote events cannot leak in.
      epochRef.current++;
      stopLiveTransport();
      clearTargetState();

      const boot = await api.updateDesktopPrefs({
        mode: desktopForm.mode,
        remoteUrl: desktopForm.remoteUrl.trim(),
        newRemoteToken: desktopForm.newRemoteToken.trim() || undefined,
      });
      setBootstrap(boot);
      remoteTokenOriginRef.current = '';
      setLanScanItems([]);
      setLanScanStatus('');
      setDesktopForm((prev) => ({
        ...prev,
        mode: boot.prefs.mode,
        remoteUrl: boot.prefs.remoteUrl,
        newRemoteToken: '',
      }));
      flashAutosave(boot.prefs.mode === 'remote' ? '已切换为远程面板模式' : '已切换为本机独立运行');
      flashNotice(
        'success',
        boot.prefs.mode === 'remote'
          ? `已切换为远程面板模式 (${boot.prefs.remoteUrl}), 本地监听已停止.`
          : '已切换为本机独立运行模式.'
      );
      await reconnectFresh();
    } catch (err) {
      flashNotice('error', err instanceof Error ? err.message : '保存运行模式失败');
      await reconnectFresh();
    } finally {
      setRuntimeSaveBusy(false);
    }
  }

  async function handleTestDesktopNotify() {
    if (notifyForm.notifyMode === 'off') {
      flashNotice('info', '请先开启桌面提醒方式再发送测试提醒.');
      return;
    }
    setNotifyTestBusy(true);
    try {
      await api.testDesktopNotification({
        notifyMode: notifyForm.notifyMode,
        notifyTrigger: notifyForm.notifyTrigger,
        notifyDurationSec: notifyForm.notifyDurationSec,
        notifySound: notifyForm.notifySound,
      });
      flashNotice('success', '已发送测试通知.');
    } catch (err) {
      flashNotice('error', err instanceof Error ? err.message : '发送测试通知失败');
    } finally {
      setNotifyTestBusy(false);
    }
  }

  async function switchBackToLocalQuick() {
    try {
      epochRef.current++;
      stopLiveTransport();
      clearTargetState();
      const boot = await api.updateDesktopPrefs({ mode: 'local' });
      setBootstrap(boot);
      setDesktopForm((prev) => ({ ...prev, mode: 'local' }));
      await reconnectFresh();
      flashNotice('info', '已切回本机独立运行模式.');
    } catch (err) {
      flashNotice('error', err instanceof Error ? err.message : '切换失败');
    }
  }

  // Auth lock screen when server requires sharedSecret
  if (connState === 'auth_required') {
    return (
      <div className="auth-gate">
        {hasCustomTitleBar && (
          <div className="auth-titlebar">
            <div
              className="topbar-drag-zone is-draggable"
              data-nc-region="caption"
              onDoubleClick={handleWindowToggleMaximize}
            >
              {customWindowBadge && (
                <span className="win-test-badge" title={bootstrap?.windowTitle}>
                  {customWindowBadge}
                </span>
              )}
            </div>
            <WindowControls
              maximized={windowMaximized}
              onMinimize={handleWindowMinimize}
              onToggleMaximize={handleWindowToggleMaximize}
              onClose={handleWindowClose}
            />
          </div>
        )}
        <form className="auth-card" onSubmit={handleUnlock}>
          <div className="auth-header">
            <div style={{ display: 'flex', alignItems: 'center', gap: 10 }}>
              <BrandLogo size={28} />
              <h1 className="page-title">解锁 Fy1OTP</h1>
            </div>
          </div>
          <p className="field-hint" style={{ marginBottom: 16 }}>
            当前服务已启用访问密钥保护. 解锁后将通过安全会话连接实时推送.
          </p>
          <div className="field" style={{ marginBottom: 14 }}>
            <label htmlFor="unlock-secret">访问密钥</label>
            <input
              id="unlock-secret"
              type="password"
              value={unlockSecret}
              onChange={(e) => setUnlockSecret(e.target.value)}
              placeholder="输入服务端设置的访问密钥"
              autoFocus
            />
          </div>
          {unlockError && (
            <div className="banner error" style={{ marginBottom: 12 }}>
              <span>{unlockError}</span>
            </div>
          )}
          <button type="submit" className="btn btn-primary" style={{ width: '100%' }} disabled={unlockBusy}>
            {unlockBusy ? '验证中…' : '解锁进入'}
          </button>
        </form>
      </div>
    );
  }

  const wsStatusText =
    connState === 'connected'
      ? '实时连接正常'
      : connState === 'connecting'
        ? '正在连接…'
        : '连接已断开 (自动重连中)';
  const wsDotClass = connState === 'connected' ? 'ok' : connState === 'connecting' ? 'warn' : 'err';

  const hasTopbarActions = tab === 'otps' || tab === 'accounts';
  const isMacDesktop = Boolean(bootstrap?.isDesktop && bootstrap.platform === 'darwin');

  return (
    <div className={`app-shell ${isMacDesktop ? 'is-mac-desktop' : ''}`}>
      <aside className="sidebar">
        <div
          className={`brand-block ${hasCustomTitleBar ? 'is-draggable' : ''}`}
          data-nc-region={hasCustomTitleBar ? 'caption' : undefined}
          onDoubleClick={hasCustomTitleBar ? handleWindowToggleMaximize : undefined}
        >
          <BrandLogo size={32} />
          <div className="brand-copy">
            <h1 className="brand-title" translate="no">
              Fy1OTP
            </h1>
            <p className="brand-sub">
              {bootstrap?.isDesktop
                ? bootstrap.prefs.mode === 'remote'
                  ? '桌面端 · 远程控制模式'
                  : '桌面端 · 本机服务模式'
                : '无头服务 · Web 管理台'}
            </p>
          </div>
        </div>

        <nav className="nav-list" aria-label="主导航">
          <button
            type="button"
            className={`nav-btn ${tab === 'otps' ? 'active' : ''}`}
            onClick={() => switchTab('otps')}
          >
            <KeyRound size={16} aria-hidden="true" />
            <span>实时验证码</span>
            {activeUnusedCount > 0 && <span className="nav-count">{activeUnusedCount}</span>}
          </button>
          <button
            type="button"
            className={`nav-btn ${tab === 'accounts' ? 'active' : ''}`}
            onClick={() => switchTab('accounts')}
          >
            <Mail size={16} aria-hidden="true" />
            <span>邮箱监听</span>
          </button>
          <button
            type="button"
            className={`nav-btn ${tab === 'pairing' ? 'active' : ''}`}
            onClick={() => switchTab('pairing')}
          >
            <Smartphone size={16} aria-hidden="true" />
            <span>手机配对</span>
          </button>
          <button
            type="button"
            className={`nav-btn ${tab === 'settings' ? 'active' : ''}`}
            onClick={() => switchTab('settings')}
          >
            <Settings size={16} aria-hidden="true" />
            <span>设置</span>
          </button>
        </nav>

        {bootstrap?.isDesktop && bootstrap.prefs.mode === 'remote' && (
          <div className="sidebar-footer" aria-live="polite">
            <div className="status-row">
              <span className={`status-dot ${wsDotClass}`} aria-hidden="true" />
              <span className="truncate">{wsStatusText}</span>
            </div>
            <div className="truncate" title={bootstrap.prefs.remoteUrl}>
              目标: {bootstrap.prefs.remoteUrl || '未配置'}
            </div>
          </div>
        )}
      </aside>

      <div className="main-area">
        {hasCustomTitleBar && (
          <div className="window-titlebar">
            <div
              className="topbar-drag-zone is-draggable"
              data-nc-region="caption"
              onDoubleClick={handleWindowToggleMaximize}
            >
              {customWindowBadge && (
                <span className="win-test-badge" title={bootstrap?.windowTitle}>
                  {customWindowBadge}
                </span>
              )}
            </div>
            <WindowControls
              maximized={windowMaximized}
              onMinimize={handleWindowMinimize}
              onToggleMaximize={handleWindowToggleMaximize}
              onClose={handleWindowClose}
            />
          </div>
        )}

        {isMacDesktop && !hasCustomTitleBar && customWindowBadge && (
          <div className="mac-test-badge-bar">
            <span className="win-test-badge" title={bootstrap?.windowTitle}>
              {customWindowBadge}
            </span>
          </div>
        )}

        <header className={`page-header ${hasCustomTitleBar ? 'page-header-below-chrome' : ''}`}>
          <h2 className="page-title">
            {tab === 'otps' && '实时验证码'}
            {tab === 'accounts' && '多邮箱监听'}
            {tab === 'pairing' && '手机配对'}
            {tab === 'settings' && '设置'}
          </h2>
          {hasTopbarActions && (
            <div className="page-header-actions">
              {tab === 'otps' && (
                <>
                  <button
                    type="button"
                    className="btn"
                    onClick={() => void handleRefreshAll()}
                    disabled={refreshingAll}
                    title="拉取最新验证码并唤醒全部已启用邮箱立即检查新邮件"
                  >
                    <RefreshCw
                      size={14}
                      aria-hidden="true"
                      className={refreshingAll ? 'icon-spin' : undefined}
                    />
                    <span>{refreshingAll ? '刷新中…' : '一键刷新'}</span>
                  </button>
                  <button
                    type="button"
                    className="btn"
                    onClick={handleClearOTPs}
                    disabled={otps.length === 0}
                  >
                    <Trash2 size={14} aria-hidden="true" />
                    <span>清空</span>
                  </button>
                </>
              )}
              {tab === 'accounts' && (
                <>
                  {accounts.length > 0 && (
                    <>
                      <button
                        type="button"
                        className="btn"
                        onClick={() => void handleRefreshAll()}
                        disabled={refreshingAll}
                        title="唤醒全部已启用邮箱立即检查最新邮件"
                      >
                        <RefreshCw
                          size={14}
                          aria-hidden="true"
                          className={refreshingAll ? 'icon-spin' : undefined}
                        />
                        <span>{refreshingAll ? '刷新中…' : '一键刷新'}</span>
                      </button>
                      <button
                        type="button"
                        className="btn"
                        onClick={() => {
                          setAccountSyncClaimed(null);
                          setAccountSyncModalOpen(true);
                        }}
                      >
                        <QrCode size={15} aria-hidden="true" />
                        <span>同步到手机</span>
                      </button>
                    </>
                  )}
                  <button type="button" className="btn btn-primary" onClick={openNewAccountModal}>
                    <Plus size={15} aria-hidden="true" />
                    <span>添加邮箱</span>
                  </button>
                </>
              )}
            </div>
          )}
          {tab === 'settings' && (
            <span
              className={`autosave-badge ${autosaveBadge.visible ? 'visible' : ''}`}
              role="status"
              aria-live="polite"
            >
              <Check size={13} aria-hidden="true" />
              <span>{autosaveBadge.text}</span>
            </span>
          )}
        </header>

        <CustomScrollArea as="main" className="content-host" contentClassName="content" resetScrollKey={tab}>
          {connError && (
            <div className="banner error" role="alert">
              <div style={{ display: 'flex', alignItems: 'center', gap: 8 }}>
                <WifiOff size={16} aria-hidden="true" />
                <span>{connError}</span>
              </div>
              <div style={{ display: 'flex', gap: 8 }}>
                <button
                  type="button"
                  className="btn"
                  onClick={async () => {
                    const ok = await loadAll();
                    if (ok) connectWS();
                  }}
                >
                  重试连接
                </button>
                {bootstrap?.isDesktop && bootstrap.prefs.mode === 'remote' && (
                  <button type="button" className="btn btn-primary" onClick={switchBackToLocalQuick}>
                    切回本机模式
                  </button>
                )}
              </div>
            </div>
          )}

          {notice && (
            <div className={`banner ${notice.kind}`} role="status">
              <span>{notice.text}</span>
              <button
                type="button"
                className="btn"
                style={{ minHeight: 26, padding: '2px 8px' }}
                onClick={() => setNotice(null)}
              >
                关闭
              </button>
            </div>
          )}

          {tab === 'otps' && (
            <>
              {otps.length === 0 ? (
                <div className="empty-state">
                  <div className="empty-icon-wrap" aria-hidden="true">
                    <ShieldCheck size={22} />
                  </div>
                  <h3>暂无有效验证码</h3>
                  {(() => {
                    const hasEmail = accounts.length > 0;
                    const hasPhone = devices.length > 0;
                    const ttlText = `验证码仅在内存短时留存 (默认 ${settings?.otpTtlSeconds ?? 300} 秒自动销毁, 绝不落盘).`;
                    const guideText = !hasEmail && !hasPhone
                      ? '可先添加邮箱账号, 或前往「手机配对」绑定安卓手机.'
                      : !hasEmail
                        ? '手机短信监听已就绪, 如需同步接收邮箱验证码可前往配置邮箱.'
                        : !hasPhone
                          ? '邮箱监听已就绪, 如需同步接收短信验证码可前往绑定手机.'
                          : '邮箱与手机监听均已就绪, 新验证码到达后将自动显示.';
                    return (
                      <>
                        <p>
                          {ttlText} {guideText}
                        </p>
                        {(!hasEmail || !hasPhone) && (
                          <div style={{ display: 'inline-flex', gap: 10 }}>
                            {!hasEmail && (
                              <button type="button" className="btn btn-primary" onClick={() => switchTab('accounts')}>
                                去配置邮箱监听
                              </button>
                            )}
                            {!hasPhone && (
                              <button
                                type="button"
                                className={hasEmail ? 'btn btn-primary' : 'btn'}
                                onClick={() => switchTab('pairing')}
                              >
                                去配对手机
                              </button>
                            )}
                          </div>
                        )}
                      </>
                    );
                  })()}
                </div>
              ) : (
                <div className="otp-list">
                  {otps.map((item) => (
                    <article key={item.id} className={`otp-card ${item.usedAt ? 'used' : ''}`}>
                      <div style={{ minWidth: 0 }}>
                        <div className="otp-meta">
                          <span className="otp-issuer">{item.issuer || '未识别来源'}</span>
                          <span className={`pill ${item.channel === 'sms' ? 'blue' : ''}`}>
                            {item.channel === 'sms' ? '短信' : '邮箱'} · {item.sourceLabel}
                          </span>
                          {item.fromSpam && <span className="pill warn">垃圾箱</span>}
                          {item.simulated && <span className="pill warn">模拟测试</span>}
                          {item.redacted && <span className="pill">脱敏模式</span>}
                          {item.usedAt && <span className="pill ok">已使用</span>}
                        </div>
                        <div className="otp-code-row">
                          <span className="otp-code" translate="no">
                            {item.code}
                          </span>
                          <span className="otp-ttl">剩余 {formatRemaining(item.expiresAt, nowMs)}</span>
                        </div>
                        <p className="otp-snippet">
                          {item.redacted ? '手机端脱敏模式: 未传输原始短信正文.' : item.snippet}
                        </p>
                      </div>
                      <div className="otp-actions">
                        <button type="button" className="btn btn-primary" onClick={() => copyCode(item)}>
                          {copiedId === item.id ? (
                            <>
                              <Check size={14} aria-hidden="true" />
                              <span>已复制</span>
                            </>
                          ) : (
                            <>
                              <Copy size={14} aria-hidden="true" />
                              <span>复制</span>
                            </>
                          )}
                        </button>
                        {!item.usedAt && (
                          <button type="button" className="btn" onClick={() => handleMarkUsed(item.id)}>
                            标记已用
                          </button>
                        )}
                        <button
                          type="button"
                          className="btn btn-icon"
                          aria-label="删除此验证码"
                          onClick={() => handleDeleteOTP(item.id)}
                        >
                          <Trash2 size={14} aria-hidden="true" />
                        </button>
                      </div>
                    </article>
                  ))}
                </div>
              )}
            </>
          )}

          {tab === 'accounts' && (
            <>
              <div className="card">
                <div className="card-header">
                  <h3 className="card-title">
                    已配置邮箱 (
                    {accountPlatformFilter !== 'all' || accountSearchQuery.trim()
                      ? `${visibleAccounts.length} / ${accounts.length}`
                      : accounts.length}
                    )
                  </h3>
                  <span className="field-hint">
                    {accountSortMode === 'custom' && accounts.length > 1
                      ? '拖动左侧手柄调整顺序 · 默认只读不改未读状态'
                      : '默认只读监测不改未读状态; 开启自动已读后仅标记含验证码邮件'}
                  </span>
                </div>

                {accounts.length > 0 && (
                  <div className="accounts-controls">
                    <div className="accounts-toolbar">
                      <div className="accounts-search">
                        <Search size={14} className="accounts-search-icon" aria-hidden="true" />
                        <input
                          type="text"
                          aria-label="搜索邮箱"
                          placeholder="搜索邮箱名称、地址或平台…"
                          value={accountSearchQuery}
                          onChange={(e) => setAccountSearchQuery(e.target.value)}
                          onKeyDown={(e) => {
                            if (e.key === 'Escape' && accountSearchQuery) {
                              e.stopPropagation();
                              setAccountSearchQuery('');
                            }
                          }}
                        />
                        {accountSearchQuery && (
                          <button
                            type="button"
                            className="accounts-search-clear"
                            aria-label="清除搜索"
                            onClick={() => setAccountSearchQuery('')}
                          >
                            <X size={13} aria-hidden="true" />
                          </button>
                        )}
                      </div>
                      <div className="accounts-sort">
                        <CustomSelect
                          id="accounts-sort-select"
                          ariaLabel="邮箱排序方式"
                          value={accountSortMode}
                          options={[
                            { value: 'custom', label: '自定义排序 (拖拽)' },
                            { value: 'created_desc', label: '按创建时间 (最新)' },
                            { value: 'created_asc', label: '按创建时间 (最早)' },
                            { value: 'platform', label: '按平台排序' },
                          ]}
                          onChange={handleSortModeChange}
                        />
                      </div>
                    </div>

                    {accountPlatformBuckets.length > 0 && (
                      <div className="platform-filter-row" role="group" aria-label="按平台筛选邮箱">
                        <button
                          type="button"
                          className={`filter-chip ${accountPlatformFilter === 'all' ? 'active' : ''}`}
                          aria-pressed={accountPlatformFilter === 'all'}
                          onClick={() => setAccountPlatformFilter('all')}
                        >
                          <span>全部</span>
                          <span className="filter-chip-count">{accounts.length}</span>
                        </button>
                        {accountPlatformBuckets.map((b) => (
                          <button
                            key={b.id}
                            type="button"
                            className={`filter-chip ${accountPlatformFilter === b.id ? 'active' : ''}`}
                            aria-pressed={accountPlatformFilter === b.id}
                            onClick={() =>
                              setAccountPlatformFilter((prev) => (prev === b.id ? 'all' : b.id))
                            }
                          >
                            <span className="filter-chip-logo" aria-hidden="true">
                              <ProviderLogo provider={b.id} size={14} />
                            </span>
                            <span>{b.label}</span>
                            <span className="filter-chip-count">{b.count}</span>
                          </button>
                        ))}
                      </div>
                    )}
                  </div>
                )}

                {accounts.length === 0 ? (
                  <div className="empty-state">
                    <div className="empty-icon-wrap" aria-hidden="true">
                      <Mail size={21} />
                    </div>
                    <h3>尚未添加任何邮箱</h3>
                    <p>支持 QQ、网易 163、Gmail、Outlook、Microsoft 365 教育版及国内高校自建 IMAP 邮箱.</p>
                    <button type="button" className="btn btn-primary" onClick={openNewAccountModal}>
                      添加第一个邮箱
                    </button>
                  </div>
                ) : visibleAccounts.length === 0 ? (
                  <div className="empty-state">
                    <div className="empty-icon-wrap" aria-hidden="true">
                      <Search size={20} />
                    </div>
                    <h3>没有匹配的邮箱</h3>
                    <p>当前筛选或搜索条件下暂无符合的邮箱账号.</p>
                    <button
                      type="button"
                      className="btn"
                      onClick={() => {
                        setAccountPlatformFilter('all');
                        setAccountSearchQuery('');
                      }}
                    >
                      清除筛选条件
                    </button>
                  </div>
                ) : (
                  <div
                    ref={accountListRef}
                    className={`accounts-list ${dragState ? 'is-reordering' : ''}`}
                  >
                    {visibleAccounts.map((acc) => {
                      const badge = getAccountPrimaryBadge(acc);
                      const showInlineOAuth = needsInlineOAuthAction(acc);
                      const isOAuth = acc.authType !== 'password';
                      const subline = buildAccountSubline(acc);
                      const canDrag = accountSortMode === 'custom' && visibleAccounts.length > 1;
                      const isDraggingSelf = dragState?.draggedId === acc.id && dragState.phase === 'dragging';
                      const isSettlingSelf = dragState?.draggedId === acc.id && dragState.phase === 'settling';
                      const siblingShiftY =
                        dragState && dragState.draggedId !== acc.id
                          ? (dragState.rowShifts[acc.id] ?? 0)
                          : 0;

                      const rowDragStyle: React.CSSProperties | undefined = (() => {
                        if (!dragState) return undefined;
                        if (isDraggingSelf) {
                          const liveDy = activeDragPointerRef.current?.deltaY ?? 0;
                          const scale = prefersReducedMotion() ? 1 : 1.012;
                          return { transform: `translate3d(0, ${liveDy}px, 0) scale(${scale})` };
                        }
                        if (isSettlingSelf) {
                          return { transform: `translate3d(0, ${dragState.settleDeltaY}px, 0) scale(1)` };
                        }
                        return { transform: `translate3d(0, ${siblingShiftY}px, 0)` };
                      })();

                      const triggerOAuth = () =>
                        void openOAuthModal(
                          acc,
                          acc.authType === 'oauth_microsoft' ||
                            (acc.authType === 'oauth_google' && Boolean(acc.oauthClientId))
                        );

                      const menuItems: ActionMenuItem[] = [
                        {
                          id: 'edit',
                          label: '编辑',
                          icon: <Pencil size={14} />,
                          onSelect: () => openEditAccountModal(acc),
                        },
                        {
                          id: 'test',
                          label: testingId === acc.id ? '测试连接中…' : '测试连接',
                          icon: <Wifi size={14} />,
                          disabled: testingId === acc.id,
                          onSelect: () => void handleTestAccount(acc),
                        },
                        ...(isOAuth
                          ? [
                              {
                                id: 'reauth',
                                label: acc.hasOAuthToken ? '重新授权' : 'OAuth 授权',
                                icon: <KeyRound size={14} />,
                                onSelect: triggerOAuth,
                              },
                            ]
                          : []),
                        {
                          id: 'delete',
                          label: '删除邮箱',
                          icon: <Trash2 size={14} />,
                          danger: true,
                          dividerBefore: true,
                          onSelect: () => void handleDeleteAccount(acc),
                        },
                      ];

                      return (
                        <div
                          key={acc.id}
                          data-account-id={acc.id}
                          style={rowDragStyle}
                          className={[
                            'account-row',
                            'account-row-email',
                            isDraggingSelf ? 'is-dragging' : '',
                            isSettlingSelf ? 'is-settling' : '',
                          ]
                            .filter(Boolean)
                            .join(' ')}
                        >
                          <div className="account-row-main">
                            {canDrag && (
                              <button
                                type="button"
                                className="account-drag-handle"
                                aria-label={`拖拽调整 ${acc.name} 排序 (聚焦后可用上下方向键移动)`}
                                title="按住拖拽排序 (聚焦后也可用上下方向键)"
                                onPointerDown={(e) => handleAccountDragStart(acc.id, e)}
                                onPointerMove={handleAccountDragMove}
                                onPointerUp={handleAccountDragEnd}
                                onPointerCancel={cancelAccountDrag}
                                onLostPointerCapture={cancelAccountDrag}
                                onKeyDown={(e) => handleAccountHandleKeyDown(acc.id, e)}
                              >
                                <GripVertical size={15} aria-hidden="true" />
                              </button>
                            )}
                            <div className="account-info">
                              <div className="account-title-line">
                                <span className="account-provider-logo" aria-hidden="true">
                                  <ProviderLogo provider={acc.provider} size={20} />
                                </span>
                                <span
                                  className={`account-name truncate ${!acc.enabled ? 'is-disabled' : ''}`}
                                  title={acc.name}
                                >
                                  {acc.name}
                                </span>
                                <span className={`pill ${badge.cls} account-status-pill`}>{badge.text}</span>
                              </div>
                              <div
                                className="account-sub account-sub-single"
                                translate="no"
                                title={subline}
                              >
                                {subline}
                              </div>
                            </div>
                            <div className="account-actions">
                              {showInlineOAuth && (
                                <button
                                  type="button"
                                  className="btn btn-primary btn-sm"
                                  onClick={triggerOAuth}
                                >
                                  {acc.hasOAuthToken ? '重新授权' : 'OAuth 授权'}
                                </button>
                              )}
                              <button
                                type="button"
                                className="row-icon-btn"
                                disabled={!acc.enabled || checkingId === acc.id}
                                aria-label={`立即检查 ${acc.name} 最新邮件`}
                                title={acc.enabled ? '立即检查最新邮件' : '启用后可立即检查'}
                                onClick={() => void handleCheckAccountNow(acc)}
                              >
                                <RefreshCw
                                  size={15}
                                  aria-hidden="true"
                                  className={checkingId === acc.id ? 'icon-spin' : undefined}
                                />
                              </button>
                              <button
                                type="button"
                                role="switch"
                                aria-checked={acc.enabled}
                                aria-label={`${acc.enabled ? '停用' : '启用'} ${acc.name} 监听`}
                                title={acc.enabled ? '已启用 (点击停用)' : '已停用 (点击启用)'}
                                disabled={togglingId === acc.id}
                                className={`toggle-switch ${acc.enabled ? 'is-on' : ''}`}
                                onClick={() => void handleToggleAccount(acc)}
                              >
                                <span className="toggle-switch-thumb" aria-hidden="true" />
                              </button>
                              <ActionMenu ariaLabel={`${acc.name} 更多操作`} items={menuItems} />
                            </div>
                          </div>
                          {acc.status?.lastError && (
                            <div className={`account-err ${canDrag ? 'account-err-indented' : ''}`}>
                              监听异常: {acc.status.lastError}
                            </div>
                          )}
                        </div>
                      );
                    })}
                  </div>
                )}
              </div>
            </>
          )}

          {tab === 'pairing' && (() => {
            const pairedBanner = lastPairedDevice && !pairing && (
              <div
                className="banner success"
                style={{
                  marginBottom: 12,
                  display: 'flex',
                  alignItems: 'center',
                  justifyContent: 'space-between',
                  gap: 10,
                }}
              >
                <span>
                  已成功配对设备「{lastPairedDevice.name}」, 手机端现在可以实时转发短信验证码.
                </span>
                <button
                  type="button"
                  className="btn"
                  onClick={() => setLastPairedDevice(null)}
                >
                  知道了
                </button>
              </div>
            );

            const pairedDevicesCard = (
              <div key="paired-devices" className="card">
                <div className="card-header">
                  <h3 className="card-title">
                    已配对手机设备 {devices.length > 0 ? `(${devices.length})` : ''}
                  </h3>
                  <span className="field-hint">实时感知手机在线状态, 验证码零落盘</span>
                </div>
                {devices.length > 0 && pairedBanner}
                {devices.length === 0 ? (
                  <p className="field-hint" style={{ margin: 0 }}>
                    暂无已配对手机设备. 使用 Android 客户端扫码配对后将自动显示在此处并实时展示在线状态.
                  </p>
                ) : (
                  <div>
                    {devices.map((dev) => {
                      const presence = deviceStatusMeta(dev, nowMs);
                      const lastActiveIso = dev.lastHeartbeatAt || dev.lastSeenAt || dev.pairedAt;
                      return (
                        <div key={dev.id} className="account-row">
                          <div className="account-info">
                            <div className="account-title">
                              <Smartphone size={15} aria-hidden="true" />
                              <span>{dev.name}</span>
                              <span className={`pill ${presence.cls}`}>
                                <span className={`pill-dot ${presence.dot}`} aria-hidden="true" />
                                <span>{presence.text}</span>
                              </span>
                            </div>
                            <div className="account-sub">
                              最近活跃: {formatRelativeTime(lastActiveIso)} · 配对时间:{' '}
                              {new Date(dev.pairedAt).toLocaleString('zh-CN', { hour12: false })}
                            </div>
                          </div>
                          <button
                            type="button"
                            className="btn"
                            onClick={() => void handleRemoveDevice(dev)}
                            title="仅移除桌面端展示记录, 如需撤销访问请在设置页重置访问密钥"
                          >
                            <Trash2 size={14} aria-hidden="true" />
                            <span>移除记录</span>
                          </button>
                        </div>
                      );
                    })}
                  </div>
                )}
              </div>
            );

            const qrPairingCard = (
              <div key="qr-pairing" className="card">
                <div className="card-header">
                  <h3 className="card-title">Android 手机扫码配对</h3>
                  <button
                    type="button"
                    className="btn btn-primary"
                    disabled={pairingBusy}
                    onClick={handleGeneratePairing}
                  >
                    <QrCode size={15} aria-hidden="true" />
                    <span>{pairingBusy ? '处理中…' : pairing ? '刷新 5 分钟配对码' : '生成配对二维码'}</span>
                  </button>
                </div>

                {!info?.lanEnabled && (
                  <div
                    className="banner info"
                    style={{
                      marginBottom: 12,
                      display: 'flex',
                      alignItems: 'center',
                      justifyContent: 'space-between',
                      gap: 12,
                      flexWrap: 'wrap',
                    }}
                  >
                    <span>
                      当前服务仅监听本机回环地址 ({info?.listenAddr || '127.0.0.1'}), 手机无法通过局域网直接连入.
                    </span>
                    {bootstrap?.isDesktop && bootstrap.prefs.mode === 'local' && (
                      <button
                        type="button"
                        className="btn btn-primary"
                        disabled={pairingBusy}
                        onClick={handleQuickEnableLanAndPair}
                      >
                        {pairingBusy ? '开启中…' : '一键开启局域网接入并生成配对码'}
                      </button>
                    )}
                  </div>
                )}

                {bootstrap?.isDesktop &&
                  bootstrap.prefs.mode === 'local' &&
                  info?.lanEnabled &&
                  (bootstrap.firewallStatus === 'missing' ||
                    bootstrap.firewallStatus === 'declined' ||
                    bootstrap.firewallStatus === 'blocked_by_policy') && (
                    <div
                      className="banner info"
                      style={{
                        marginBottom: 12,
                        display: 'flex',
                        alignItems: 'center',
                        justifyContent: 'space-between',
                        gap: 12,
                        flexWrap: 'wrap',
                      }}
                    >
                      <span>
                        {bootstrap.firewallStatus === 'blocked_by_policy'
                          ? '检测到 Windows 防火墙存在针对当前程序的阻止策略或组策略限制, 请在系统防火墙中手动放行入站连接.'
                          : 'Windows 防火墙尚未放行局域网子网入站规则 (开启 TUN 代理虚拟网卡时可能拦截手机连接).'}
                      </span>
                      {bootstrap.firewallStatus !== 'blocked_by_policy' && (
                        <button
                          type="button"
                          className="btn"
                          disabled={firewallBusy}
                          onClick={handleEnsureDesktopFirewall}
                        >
                          {firewallBusy ? '正在申请授权…' : '一键放行 Windows 防火墙'}
                        </button>
                      )}
                    </div>
                  )}

                {devices.length === 0 && pairedBanner}

                {pairing ? (
                  <div className="qr-grid">
                    <div className="qr-box">
                      {qrDataUrl && <img src={qrDataUrl} alt="Fy1OTP 手机配对二维码" />}
                    </div>
                    <div style={{ minWidth: 0 }}>
                      <p style={{ marginTop: 0 }}>
                        配对码为 5 分钟一次性令牌, 手机扫码认领成功后将自动收起二维码并通知桌面端.
                      </p>
                      <div className="field-hint">当前生效的接入地址:</div>
                      <CustomScrollArea
                        axis="x"
                        className="code-block-host"
                        viewportClassName="code-block-viewport"
                        contentClassName="code-block-inner"
                        trackInset={6}
                        minThumbSize={28}
                        compact
                      >
                        <pre className="code-block" translate="no">
                          {pairing.endpoints.join('\n')}
                        </pre>
                      </CustomScrollArea>
                    </div>
                  </div>
                ) : (
                  <p className="field-hint" style={{ margin: 0 }}>
                    点击右上角按钮生成一次性配对二维码, 供纯原生 Android 端扫码绑定.
                  </p>
                )}
              </div>
            );

            const iosShortcutCard = (
              <IosShortcutGuideCard
                key="ios-shortcut"
                info={info}
                authEnabled={Boolean(settings?.authEnabled && settings?.hasSecret)}
                canQuickEnableLan={Boolean(bootstrap?.isDesktop && bootstrap.prefs.mode === 'local')}
                enableLanBusy={pairingBusy}
                onQuickEnableLan={() => void handleQuickEnableLanOnly()}
                onCopyError={(msg) => flashNotice('error', msg)}
              />
            );

            return devices.length > 0 ? (
              <>
                {pairedDevicesCard}
                {qrPairingCard}
                {iosShortcutCard}
              </>
            ) : (
              <>
                {qrPairingCard}
                {pairedDevicesCard}
                {iosShortcutCard}
              </>
            );
          })()}

          {tab === 'settings' &&
            (() => {
              const isRemoteConnected = Boolean(bootstrap?.isDesktop && bootstrap.prefs.mode === 'remote');
              const customToastSupported = bootstrap?.customToastSupported !== false;
              const notifyModeOptions = getNotifyModeOptionsForPlatform(
                bootstrap?.platform,
                customToastSupported
              );
              const effectiveNotifyMode: DesktopNotifyMode =
                !customToastSupported && notifyForm.notifyMode === 'custom'
                  ? 'native'
                  : notifyForm.notifyMode;
              const activeNotifyIdx = getNotifyModeIndex(effectiveNotifyMode, notifyModeOptions);
              const activeNotifyMeta = getNotifyModeOption(effectiveNotifyMode, notifyModeOptions);
              const isManualClose = notifyForm.notifyDurationSec === 0;
              const sliderDurationSec = isManualClose
                ? lastTimedDurationSec
                : clampNotifyDurationSec(notifyForm.notifyDurationSec);
              const sliderPct = durationSliderPercent(sliderDurationSec);

              const activeRuntimeIdx = getRuntimeModeIndex(desktopForm.mode);
              const activeRuntimeMeta = getRuntimeModeOption(desktopForm.mode);
              const runtimeDirty = isDesktopRuntimeDirty(desktopForm, bootstrap?.prefs);
              const runtimeModeChanging = Boolean(
                bootstrap?.prefs && desktopForm.mode !== bootstrap.prefs.mode
              );
              const runtimeDirtyText = runtimeModeChanging
                ? desktopForm.mode === 'remote'
                  ? '确认后将停止本机监听并连接到上方远程服务'
                  : '确认后将断开远程面板并恢复本机独立服务'
                : '远程服务配置有未保存的更改';
              const runtimeApplyLabel = runtimeSaveBusy
                ? runtimeModeChanging
                  ? '切换中…'
                  : '保存中…'
                : runtimeModeChanging
                  ? desktopForm.mode === 'remote'
                    ? '连接并切换'
                    : '切换回本机运行'
                  : '保存远程配置';

              const serverDirty = isServerSettingsDirty(settingsForm, settings);
              const showFirewallPrompt = Boolean(
                bootstrap?.isDesktop &&
                  bootstrap.prefs.mode === 'local' &&
                  info?.lanEnabled &&
                  (bootstrap.firewallStatus === 'missing' ||
                    bootstrap.firewallStatus === 'declined' ||
                    bootstrap.firewallStatus === 'blocked_by_policy')
              );

              const selectNotifyMode = (nextMode: DesktopNotifyMode) => {
                if (nextMode === notifyForm.notifyMode) return;
                setNotifyForm((prev) => ({ ...prev, notifyMode: nextMode }));
                void saveDesktopInstantPatch({ notifyMode: nextMode }, '提醒方式已自动保存');
              };

              const selectRuntimeMode = (nextMode: RuntimeMode) => {
                cancelDesktopLANScan(false);
                setLanScanItems([]);
                setLanScanStatus('');
                setDesktopForm((prev) => ({ ...prev, mode: nextMode }));
              };

              const serverDirtyBar = serverDirty ? (
                <div className="dirty-bar" role="region" aria-label="未保存的服务配置">
                  <span className="dirty-bar-text">服务配置有未保存的更改</span>
                  <div className="dirty-bar-actions">
                    <button
                      type="button"
                      className="btn btn-sm btn-ghost"
                      disabled={serverSaveBusy}
                      onClick={revertServerSettingsDraft}
                    >
                      还原
                    </button>
                    <button
                      type="button"
                      className="btn btn-sm btn-primary"
                      disabled={!settings || serverSaveBusy}
                      onClick={() => void handleSaveSettings()}
                    >
                      {serverSaveBusy ? '保存中…' : '保存服务配置'}
                    </button>
                  </div>
                </div>
              ) : null;

              return (
                <>
                  {/* Card 1: Desktop Notifications (instant auto-save) */}
                  {bootstrap?.isDesktop && (
                    <section className="card" aria-labelledby="card-notify-title">
                      <div className="card-header">
                        <div className="card-title-wrap">
                          <h3 className="card-title" id="card-notify-title">
                            桌面通知与提醒
                          </h3>
                          {isRemoteConnected && <span className="scope-tag">仅本机生效</span>}
                        </div>
                        {notifyForm.notifyMode !== 'off' && (
                          <button
                            type="button"
                            className="btn btn-sm"
                            disabled={notifyTestBusy}
                            onClick={() => void handleTestDesktopNotify()}
                          >
                            {notifyTestBusy ? '发送中…' : '发送测试通知'}
                          </button>
                        )}
                      </div>

                      <div className="form-grid">
                        <div className="field full">
                          <span id="desk-notify-mode-label" className="field-label">
                            提醒方式
                          </span>
                          <div
                            className="seg-slider"
                            role="radiogroup"
                            aria-labelledby="desk-notify-mode-label"
                            style={
                              {
                                '--seg-count': notifyModeOptions.length,
                                '--seg-index': activeNotifyIdx,
                              } as React.CSSProperties
                            }
                          >
                            <span className="seg-slider-thumb" aria-hidden="true" />
                            {notifyModeOptions.map((opt, idx) => {
                              const selected = effectiveNotifyMode === opt.value;
                              return (
                                <button
                                  key={opt.value}
                                  ref={(el) => {
                                    notifyModeBtnRefs.current[idx] = el;
                                  }}
                                  type="button"
                                  role="radio"
                                  aria-checked={selected}
                                  tabIndex={selected ? 0 : -1}
                                  className={`seg-slider-btn ${selected ? 'active' : ''}`}
                                  onClick={() => selectNotifyMode(opt.value)}
                                  onKeyDown={(e) => {
                                    const nextMode = nextNotifyModeByKey(
                                      effectiveNotifyMode,
                                      e.key,
                                      notifyModeOptions
                                    );
                                    if (!nextMode) return;
                                    e.preventDefault();
                                    selectNotifyMode(nextMode);
                                    notifyModeBtnRefs.current[
                                      getNotifyModeIndex(nextMode, notifyModeOptions)
                                    ]?.focus();
                                  }}
                                >
                                  {opt.label}
                                </button>
                              );
                            })}
                          </div>
                          <span className="field-hint">
                            {activeNotifyMeta.hint}
                            {!customToastSupported &&
                              ' (Linux 桌面端暂不支持不抢焦点独立悬浮窗，已自动采用系统原生通知)'}
                          </span>
                        </div>

                        {notifyForm.notifyMode !== 'off' && (
                          <div className={notifyForm.notifyMode === 'custom' ? 'field' : 'field full'}>
                            <label htmlFor="desk-notify-trigger">触发时机</label>
                            <CustomSelect
                              id="desk-notify-trigger"
                              ariaLabel="触发时机"
                              value={notifyForm.notifyTrigger}
                              options={[
                                { value: 'when_no_otp_input', label: '仅当前页存在验证码输入框时静默 (推荐)' },
                                { value: 'always', label: '始终提醒 (桌面主窗口未在前台时)' },
                              ]}
                              onChange={(val) => {
                                const nextTrigger = val as DesktopNotifyTrigger;
                                setNotifyForm((prev) => ({ ...prev, notifyTrigger: nextTrigger }));
                                void saveDesktopInstantPatch({ notifyTrigger: nextTrigger }, '触发时机已自动保存');
                              }}
                            />
                          </div>
                        )}

                        {effectiveNotifyMode === 'custom' && (
                          <div className="field">
                            <div className="slider-field-head">
                              <label htmlFor="desk-notify-dur">自动停留时长</label>
                              <div className="slider-value-group">
                                <span className="slider-value-text tabular">
                                  {formatNotifyDurationLabel(notifyForm.notifyDurationSec)}
                                </span>
                                <button
                                  type="button"
                                  className={`slider-manual-toggle ${isManualClose ? 'active' : ''}`}
                                  aria-pressed={isManualClose}
                                  onClick={() => {
                                    if (isManualClose) {
                                      const restored = clampNotifyDurationSec(lastTimedDurationSec);
                                      const nextSec = restored > 0 ? restored : NOTIFY_DURATION_DEFAULT_SEC;
                                      setNotifyForm((prev) => ({ ...prev, notifyDurationSec: nextSec }));
                                      commitNotifyDuration(nextSec, true);
                                    } else {
                                      if (notifyForm.notifyDurationSec > 0) {
                                        setLastTimedDurationSec(clampNotifyDurationSec(notifyForm.notifyDurationSec));
                                      }
                                      setNotifyForm((prev) => ({ ...prev, notifyDurationSec: 0 }));
                                      commitNotifyDuration(0, true);
                                    }
                                  }}
                                >
                                  手动关闭
                                </button>
                              </div>
                            </div>
                            <div className="range-slider-wrap">
                              <input
                                id="desk-notify-dur"
                                type="range"
                                className={`range-slider ${isManualClose ? 'is-manual' : ''}`}
                                min={NOTIFY_DURATION_MIN_SEC}
                                max={NOTIFY_DURATION_MAX_SEC}
                                step={1}
                                value={sliderDurationSec}
                                aria-label="自动停留时长"
                                aria-valuetext={formatNotifyDurationLabel(notifyForm.notifyDurationSec)}
                                style={{ '--range-pct': `${sliderPct}%` } as React.CSSProperties}
                                onPointerDown={() => {
                                  if (isManualClose) {
                                    const restored = clampNotifyDurationSec(lastTimedDurationSec);
                                    const nextSec = restored > 0 ? restored : NOTIFY_DURATION_DEFAULT_SEC;
                                    setNotifyForm((prev) => ({ ...prev, notifyDurationSec: nextSec }));
                                  }
                                }}
                                onKeyDown={(e) => {
                                  if (
                                    isManualClose &&
                                    (e.key === 'ArrowLeft' ||
                                      e.key === 'ArrowRight' ||
                                      e.key === 'ArrowUp' ||
                                      e.key === 'ArrowDown' ||
                                      e.key === 'Home' ||
                                      e.key === 'End')
                                  ) {
                                    const restored = clampNotifyDurationSec(lastTimedDurationSec);
                                    const nextSec = restored > 0 ? restored : NOTIFY_DURATION_DEFAULT_SEC;
                                    setNotifyForm((prev) => ({ ...prev, notifyDurationSec: nextSec }));
                                  }
                                }}
                                onChange={(e) => {
                                  const nextSec = clampNotifyDurationSec(Number(e.target.value));
                                  const timedSec = nextSec > 0 ? nextSec : NOTIFY_DURATION_DEFAULT_SEC;
                                  setLastTimedDurationSec(timedSec);
                                  setNotifyForm((prev) => ({ ...prev, notifyDurationSec: timedSec }));
                                  commitNotifyDuration(timedSec, false);
                                }}
                                onPointerUp={(e) => {
                                  const nextSec = clampNotifyDurationSec(Number(e.currentTarget.value));
                                  const timedSec = nextSec > 0 ? nextSec : NOTIFY_DURATION_DEFAULT_SEC;
                                  commitNotifyDuration(timedSec, true);
                                }}
                                onKeyUp={(e) => {
                                  if (
                                    e.key === 'ArrowLeft' ||
                                    e.key === 'ArrowRight' ||
                                    e.key === 'ArrowUp' ||
                                    e.key === 'ArrowDown' ||
                                    e.key === 'Home' ||
                                    e.key === 'End'
                                  ) {
                                    const nextSec = clampNotifyDurationSec(Number(e.currentTarget.value));
                                    const timedSec = nextSec > 0 ? nextSec : NOTIFY_DURATION_DEFAULT_SEC;
                                    commitNotifyDuration(timedSec, true);
                                  }
                                }}
                              />
                              <div className="range-scale">
                                <span className="tabular">{NOTIFY_DURATION_MIN_SEC} 秒</span>
                                <span>{isManualClose ? '验证码过期时仍会自动关闭' : '鼠标悬停时暂停倒计时'}</span>
                                <span className="tabular">{NOTIFY_DURATION_MAX_SEC} 秒</span>
                              </div>
                            </div>
                          </div>
                        )}
                      </div>

                      {notifyForm.notifyMode !== 'off' && (
                        <>
                          <div className="section-divider" />
                          <div className="setting-list">
                            <div className="setting-row">
                              <div className="setting-row-copy">
                                <span className="setting-row-title">弹出提醒时播放轻提示音</span>
                                <span className="setting-row-desc">收到新验证码并展示提醒时播放短促柔和提示音</span>
                              </div>
                              <button
                                type="button"
                                className={`toggle-switch ${notifyForm.notifySound ? 'is-on' : ''}`}
                                role="switch"
                                aria-checked={notifyForm.notifySound}
                                aria-label="弹出提醒时播放轻提示音"
                                onClick={() => {
                                  const next = !notifyForm.notifySound;
                                  setNotifyForm((prev) => ({ ...prev, notifySound: next }));
                                  void saveDesktopInstantPatch({ notifySound: next }, '提示音设置已保存');
                                }}
                              >
                                <span className="toggle-switch-thumb" />
                              </button>
                            </div>
                          </div>
                          {effectiveNotifyMode === 'native' && bootstrap.nativeNotifyAvailable === false && (
                            <div className="notify-status-note">
                              {bootstrap.nativeNotifyError ||
                                (customToastSupported
                                  ? '当前实例未启用系统原生通知，建议改用「自绘制悬浮通知」。'
                                  : '当前实例未启用系统原生通知，请检查桌面通知服务状态。')}
                            </div>
                          )}
                        </>
                      )}
                    </section>
                  )}

                  {/* Card 2: Startup & Runtime Mode (desktop only, Plan A) */}
                  {bootstrap?.isDesktop && (
                    <form className="card" onSubmit={handleSaveDesktopPrefs} aria-labelledby="card-mode-title">
                      <div className="card-header">
                        <div className="card-title-wrap">
                          <h3 className="card-title" id="card-mode-title">
                            启动与运行模式
                          </h3>
                          {isRemoteConnected && <span className="scope-tag">仅本机生效</span>}
                        </div>
                      </div>

                      <div className="setting-list">
                        <div className="setting-row">
                          <div className="setting-row-copy">
                            <span className="setting-row-title">开机静默自启动</span>
                            <span className="setting-row-desc">
                              登录系统后自动在{isMacDesktop ? '菜单栏' : '系统托盘'}后台静默启动
                            </span>
                          </div>
                          <button
                            type="button"
                            className={`toggle-switch ${desktopForm.autoStart ? 'is-on' : ''}`}
                            role="switch"
                            aria-checked={desktopForm.autoStart}
                            aria-label="开机静默自启动"
                            onClick={() => {
                              const next = !desktopForm.autoStart;
                              setDesktopForm((prev) => ({ ...prev, autoStart: next }));
                              void saveDesktopInstantPatch(
                                { autoStart: next },
                                next ? '已开启开机自启动' : '已关闭开机自启动'
                              );
                            }}
                          >
                            <span className="toggle-switch-thumb" />
                          </button>
                        </div>
                        <div className="setting-row">
                          <div className="setting-row-copy">
                            <span className="setting-row-title">手动启动时隐藏主窗口</span>
                            <span className="setting-row-desc">双击桌面图标打开时直接最小化到系统托盘</span>
                          </div>
                          <button
                            type="button"
                            className={`toggle-switch ${desktopForm.startHidden ? 'is-on' : ''}`}
                            role="switch"
                            aria-checked={desktopForm.startHidden}
                            aria-label="手动启动时隐藏主窗口"
                            onClick={() => {
                              const next = !desktopForm.startHidden;
                              setDesktopForm((prev) => ({ ...prev, startHidden: next }));
                              void saveDesktopInstantPatch({ startHidden: next }, '启动窗口偏好已保存');
                            }}
                          >
                            <span className="toggle-switch-thumb" />
                          </button>
                        </div>
                      </div>

                      <div className="section-divider" />

                      <div className="field">
                        <span id="desk-runtime-mode-label" className="field-label">
                          运行模式
                        </span>
                        <div
                          className="seg-slider"
                          role="radiogroup"
                          aria-labelledby="desk-runtime-mode-label"
                          style={
                            {
                              '--seg-count': RUNTIME_MODE_OPTIONS.length,
                              '--seg-index': activeRuntimeIdx,
                            } as React.CSSProperties
                          }
                        >
                          <span className="seg-slider-thumb" aria-hidden="true" />
                          {RUNTIME_MODE_OPTIONS.map((opt, idx) => {
                            const selected = desktopForm.mode === opt.value;
                            return (
                              <button
                                key={opt.value}
                                ref={(el) => {
                                  runtimeModeBtnRefs.current[idx] = el;
                                }}
                                type="button"
                                role="radio"
                                aria-checked={selected}
                                tabIndex={selected ? 0 : -1}
                                className={`seg-slider-btn ${selected ? 'active' : ''}`}
                                onClick={() => selectRuntimeMode(opt.value)}
                                onKeyDown={(e) => {
                                  const nextMode = nextRuntimeModeByKey(desktopForm.mode, e.key);
                                  if (!nextMode) return;
                                  e.preventDefault();
                                  selectRuntimeMode(nextMode);
                                  runtimeModeBtnRefs.current[getRuntimeModeIndex(nextMode)]?.focus();
                                }}
                              >
                                {opt.label}
                              </button>
                            );
                          })}
                        </div>
                        <span className="field-hint">{activeRuntimeMeta.hint}</span>

                        {desktopForm.mode === 'remote' && (
                          <div className="inline-reveal">
                            <div className="field">
                              <label htmlFor="desk-remote-url">远程服务地址</label>
                              <div className="inline-input-row">
                                <input
                                  id="desk-remote-url"
                                  type="text"
                                  placeholder="http://192.168.1.10:18492"
                                  value={desktopForm.remoteUrl}
                                  onChange={(e) => {
                                    lanAutoScannedRef.current = true;
                                    cancelDesktopLANScan(false);
                                    updateRemoteUrlDraft(e.target.value);
                                  }}
                                />
                                <button
                                  type="button"
                                  className="btn btn-sm"
                                  onClick={() => (lanScanBusy ? cancelDesktopLANScan(true) : void runDesktopLANScan(false))}
                                >
                                  {lanScanBusy ? '取消' : '扫描局域网'}
                                </button>
                              </div>
                              {lanScanStatus && <span className="field-hint">{lanScanStatus}</span>}
                              {lanScanItems.length > 1 && (
                                <div className="lan-candidates" role="list" aria-label="局域网发现的 Fy1OTP 服务">
                                  {lanScanItems.map((item) => (
                                    <button
                                      key={item.url}
                                      type="button"
                                      className={`lan-cand-btn ${desktopForm.remoteUrl.trim().replace(/\/+$/, '') === item.url ? 'active' : ''}`}
                                      onClick={() => selectDiscoveredLAN(item, false)}
                                    >
                                      <span className="mono">{item.url}</span>
                                      <span className="pill">{item.authRequired ? '需密钥' : '免鉴权'}</span>
                                    </button>
                                  ))}
                                </div>
                              )}
                            </div>
                            <div className="field">
                              <label htmlFor="desk-remote-tok">
                                远程访问密钥 (选填{bootstrap.prefs.hasRemoteToken ? ', 已加密保存, 留空保持不变' : ''})
                              </label>
                              <input
                                id="desk-remote-tok"
                                type="password"
                                placeholder="若远程主机未开启密钥保护请留空"
                                value={desktopForm.newRemoteToken}
                                onChange={(e) => {
                                  remoteTokenOriginRef.current = canonicalRemoteOrigin(desktopForm.remoteUrl);
                                  setDesktopForm((p) => ({ ...p, newRemoteToken: e.target.value }));
                                }}
                              />
                            </div>
                          </div>
                        )}

                        {runtimeDirty && (
                          <div className="dirty-bar" role="region" aria-label="未保存的运行模式变更">
                            <span className="dirty-bar-text">{runtimeDirtyText}</span>
                            <div className="dirty-bar-actions">
                              <button
                                type="button"
                                className="btn btn-sm btn-ghost"
                                disabled={runtimeSaveBusy}
                                onClick={revertDesktopRuntimeDraft}
                              >
                                取消
                              </button>
                              <button type="submit" className="btn btn-sm btn-primary" disabled={runtimeSaveBusy}>
                                {runtimeApplyLabel}
                              </button>
                            </div>
                          </div>
                        )}
                      </div>
                    </form>
                  )}

                  {/* Card 3: Core Service & Security */}
                  <form className="card" onSubmit={handleSaveSettings} aria-labelledby="card-service-title">
                    <div className="card-header">
                      <div className="card-title-wrap">
                        <h3 className="card-title" id="card-service-title">
                          服务与安全
                        </h3>
                      </div>
                    </div>

                    <div className="setting-list">
                      <div className="setting-row">
                        <div className="setting-row-copy">
                          <span className="setting-row-title">同时监测各邮箱垃圾邮件文件夹</span>
                          <span className="setting-row-desc">自动识别各平台垃圾箱，遵循各邮箱已读策略</span>
                        </div>
                        <button
                          type="button"
                          className={`toggle-switch ${settingsForm.monitorSpam ? 'is-on' : ''}`}
                          role="switch"
                          aria-checked={settingsForm.monitorSpam}
                          aria-label="同时监测各邮箱垃圾邮件文件夹"
                          disabled={!settings}
                          onClick={() => setSettingsForm((p) => ({ ...p, monitorSpam: !p.monitorSpam }))}
                        >
                          <span className="toggle-switch-thumb" />
                        </button>
                      </div>

                      <div className="setting-row">
                        <div className="setting-row-copy">
                          <span className="setting-row-title">允许局域网设备接入</span>
                          <span className="setting-row-desc">
                            {settingsForm.lanEnabled
                              ? `供手机 Wi-Fi 推码与局域网 Web 访问 · 当前监听 ${settingsForm.listenAddr || '0.0.0.0:18492'}`
                              : `仅本机回环访问 (${settingsForm.listenAddr || '127.0.0.1:18492'})，外部设备无法连接`}
                          </span>
                        </div>
                        <button
                          type="button"
                          className={`toggle-switch ${settingsForm.lanEnabled ? 'is-on' : ''}`}
                          role="switch"
                          aria-checked={settingsForm.lanEnabled}
                          aria-label="允许局域网设备接入"
                          disabled={!settings}
                          onClick={() => {
                            setSettingsForm((p) => {
                              const nextLan = !p.lanEnabled;
                              return {
                                ...p,
                                lanEnabled: nextLan,
                                listenAddr: toggleLanListenAddr(p.listenAddr, nextLan),
                              };
                            });
                          }}
                        >
                          <span className="toggle-switch-thumb" />
                        </button>
                      </div>

                      {showFirewallPrompt && (
                        <div className="setting-firewall-alert">
                          <span className="field-hint">
                            {bootstrap?.firewallStatus === 'blocked_by_policy'
                              ? '系统防火墙存在阻止规则或组策略限制, 请在 Windows 防火墙中手动放行.'
                              : 'Windows 防火墙尚未添加局域网子网放行规则.'}
                          </span>
                          {bootstrap?.firewallStatus !== 'blocked_by_policy' && (
                            <button
                              type="button"
                              className="btn btn-sm"
                              disabled={firewallBusy}
                              onClick={handleEnsureDesktopFirewall}
                            >
                              {firewallBusy ? '授权中…' : '一键放行防火墙'}
                            </button>
                          )}
                        </div>
                      )}

                      <div className="setting-row">
                        <div className="setting-row-copy">
                          <span className="setting-row-title">开启访问密钥保护</span>
                          <span className="setting-row-desc">家庭纯内网默认可关闭；若对外网或组网暴露建议开启</span>
                        </div>
                        <button
                          type="button"
                          className={`toggle-switch ${settingsForm.authEnabled ? 'is-on' : ''}`}
                          role="switch"
                          aria-checked={settingsForm.authEnabled}
                          aria-label="开启访问密钥保护"
                          disabled={!settings}
                          onClick={() =>
                            setSettingsForm((p) => {
                              const nextAuth = !p.authEnabled;
                              return {
                                ...p,
                                authEnabled: nextAuth,
                                newSharedSecret: nextAuth ? p.newSharedSecret : '',
                              };
                            })
                          }
                        >
                          <span className="toggle-switch-thumb" />
                        </button>
                      </div>
                    </div>

                    {settingsForm.authEnabled && (
                      <div className="inline-reveal">
                        <div className="field">
                          <label htmlFor="set-shared-secret">访问密钥</label>
                          <input
                            id="set-shared-secret"
                            type="password"
                            disabled={!settings}
                            placeholder={
                              settings?.hasSecret
                                ? '已设置密钥，输入新密钥可轮换 (将使旧会话失效)'
                                : '输入新的访问密钥，保存后所有终端需凭此密钥访问'
                            }
                            value={settingsForm.newSharedSecret}
                            onChange={(e) => setSettingsForm((p) => ({ ...p, newSharedSecret: e.target.value }))}
                          />
                        </div>
                      </div>
                    )}

                    {!settings && (
                      <div className="field-hint" style={{ marginTop: 10 }}>
                        尚未成功连接目标服务，暂不可修改服务配置。
                      </div>
                    )}

                    {serverDirtyBar}
                  </form>

                  {/* Card 4: Advanced Settings (Collapsed by default) */}
                  <details className="card advanced-card">
                    <summary className="advanced-summary">
                      <div className="advanced-summary-copy">
                        <span className="card-title">高级设置</span>
                        <span className="field-hint">监听端口、网络代理、信任域名、默认有效期与联调工具</span>
                      </div>
                      <ChevronDown size={16} className="advanced-chevron" aria-hidden="true" />
                    </summary>
                    <div className="advanced-body">
                      <form className="advanced-section" onSubmit={handleSaveSettings}>
                        <h4 className="advanced-section-title">网络与服务进阶</h4>
                        <div className="form-grid">
                          <div className="field">
                            <label htmlFor="set-listen">监听地址与端口</label>
                            <input
                              id="set-listen"
                              type="text"
                              disabled={!settings}
                              value={settingsForm.listenAddr}
                              onChange={(e) => {
                                const raw = e.target.value;
                                const trimmed = raw.trim();
                                setSettingsForm((p) => {
                                  if (!trimmed) return { ...p, listenAddr: raw };
                                  return {
                                    ...p,
                                    listenAddr: raw,
                                    lanEnabled: !isLoopbackListenAddr(trimmed),
                                  };
                                });
                              }}
                            />
                            <span className="field-hint">
                              {bootstrap?.isDesktop && bootstrap.prefs.mode === 'local'
                                ? '本机模式下保存后即时热切换，无需重启'
                                : '无头服务端修改监听地址或端口需重启服务生效'}
                            </span>
                          </div>
                          <div className="field">
                            <label htmlFor="set-ttl">默认验证码有效期 (60~900 秒)</label>
                            <input
                              id="set-ttl"
                              type="number"
                              min={60}
                              max={900}
                              disabled={!settings}
                              value={settingsForm.otpTtlSeconds}
                              onChange={(e) =>
                                setSettingsForm((p) => ({ ...p, otpTtlSeconds: Number(e.target.value) || 300 }))
                              }
                            />
                            <span className="field-hint">仅短信或邮件正文未注明有效期时生效</span>
                          </div>
                          <div className="field">
                            <label htmlFor="set-proxy">全局网络代理 (可选)</label>
                            <input
                              id="set-proxy"
                              type="text"
                              disabled={!settings}
                              placeholder="留空自动感知系统代理; 或填 http://127.0.0.1:7890"
                              value={settingsForm.globalProxy}
                              onChange={(e) => setSettingsForm((p) => ({ ...p, globalProxy: e.target.value }))}
                            />
                            <span className="field-hint">留空时自动感知系统代理并按国内外邮箱智能回退；填写后严格仅走该代理</span>
                          </div>
                          <div className="field">
                            <label htmlFor="set-hosts">额外信任主机名 (逗号分隔)</label>
                            <input
                              id="set-hosts"
                              type="text"
                              disabled={!settings}
                              placeholder="例如 otp.myhome.ts.net"
                              value={settingsForm.allowedHostsText}
                              onChange={(e) => setSettingsForm((p) => ({ ...p, allowedHostsText: e.target.value }))}
                            />
                            <span className="field-hint">用于 Tailscale 或反向代理域名访问</span>
                          </div>
                        </div>
                        {serverDirtyBar}
                      </form>

                      <section className="advanced-section">
                        <h4 className="advanced-section-title">模拟验证码投递测试</h4>
                        <div className="form-grid">
                          <div className="field">
                            <label htmlFor="sim-channel">来源渠道</label>
                            <CustomSelect
                              id="sim-channel"
                              ariaLabel="来源渠道"
                              value={simChannel}
                              options={[
                                { value: 'sms', label: '手机短信' },
                                { value: 'email', label: '电子邮件' },
                              ]}
                              onChange={(val) => setSimChannel(val as 'sms' | 'email')}
                            />
                          </div>
                          <div className="field">
                            <label htmlFor="sim-sender">发件号码 / 邮箱</label>
                            <input
                              id="sim-sender"
                              type="text"
                              value={simSender}
                              onChange={(e) => setSimSender(e.target.value)}
                            />
                          </div>
                          <div className="field full">
                            <label htmlFor="sim-body">测试文本内容</label>
                            <textarea
                              id="sim-body"
                              rows={3}
                              value={simBody}
                              onChange={(e) => setSimBody(e.target.value)}
                            />
                          </div>
                        </div>
                        <div style={{ marginTop: 4 }}>
                          <button type="button" className="btn btn-primary btn-sm" onClick={handleQuickSimulate} disabled={simBusy}>
                            <Send size={14} aria-hidden="true" />
                            <span>{simBusy ? '发送中…' : '立即投递并实时推送'}</span>
                          </button>
                        </div>
                      </section>

                      <section className="advanced-section">
                        <h4 className="advanced-section-title">
                          Webhook 短信接入协议 (兼容 SmsForwarder / iOS 快捷指令)
                        </h4>
                        <span className="field-hint">
                          无需安装安卓端时，可在 SmsForwarder 或 iOS 快捷指令自动化中配置 HTTP POST 推送到下方接口（开启访问密钥时需附带请求头{' '}
                          <code className="mono" translate="no">Authorization: Bearer &lt;密钥&gt;</code>）。
                        </span>
                        {(() => {
                          const webhookEndpoint = `${info?.lanEndpoints?.[0] ?? 'http://127.0.0.1:18492'}/api/v1/ingest/sms`;
                          const webhookPayload = '{ "body": "短信正文", "sender": "发件号码(可选)" }';
                          return (
                            <>
                              <div className="webhook-endpoint-row">
                                <span className="webhook-method" translate="no">
                                  POST
                                </span>
                                <code className="webhook-url mono" translate="no">
                                  {webhookEndpoint}
                                </code>
                                <button
                                  type="button"
                                  className="btn btn-sm"
                                  onClick={async () => {
                                    try {
                                      await navigator.clipboard.writeText(webhookEndpoint);
                                      setWebhookCopied(true);
                                      if (webhookCopyTimerRef.current !== null) {
                                        window.clearTimeout(webhookCopyTimerRef.current);
                                      }
                                      webhookCopyTimerRef.current = window.setTimeout(() => {
                                        setWebhookCopied(false);
                                        webhookCopyTimerRef.current = null;
                                      }, 1800);
                                    } catch {
                                      flashNotice('error', '复制失败, 请手动选中下方接口地址复制.');
                                    }
                                  }}
                                >
                                  {webhookCopied ? (
                                    <>
                                      <Check size={13} aria-hidden="true" />
                                      <span>已复制</span>
                                    </>
                                  ) : (
                                    <>
                                      <Copy size={13} aria-hidden="true" />
                                      <span>复制地址</span>
                                    </>
                                  )}
                                </button>
                              </div>
                              <div className="webhook-payload-row">
                                <span className="webhook-payload-label">JSON 请求体</span>
                                <code className="webhook-payload-code mono" translate="no">
                                  {webhookPayload}
                                </code>
                                <button
                                  type="button"
                                  className="btn btn-sm"
                                  onClick={async () => {
                                    try {
                                      await navigator.clipboard.writeText(webhookPayload);
                                      setWebhookPayloadCopied(true);
                                      if (webhookPayloadCopyTimerRef.current !== null) {
                                        window.clearTimeout(webhookPayloadCopyTimerRef.current);
                                      }
                                      webhookPayloadCopyTimerRef.current = window.setTimeout(() => {
                                        setWebhookPayloadCopied(false);
                                        webhookPayloadCopyTimerRef.current = null;
                                      }, 1800);
                                    } catch {
                                      flashNotice('error', '复制失败, 请手动选中下方 JSON 模板复制.');
                                    }
                                  }}
                                >
                                  {webhookPayloadCopied ? (
                                    <>
                                      <Check size={13} aria-hidden="true" />
                                      <span>已复制</span>
                                    </>
                                  ) : (
                                    <>
                                      <Copy size={13} aria-hidden="true" />
                                      <span>复制 JSON</span>
                                    </>
                                  )}
                                </button>
                              </div>
                            </>
                          );
                        })()}
                      </section>
                    </div>
                  </details>
                </>
              );
            })()}
        </CustomScrollArea>
      </div>

      {/* Add / Edit Account Modal (2-step provider wizard) */}
      {accountModalOpen && (
        <EmailAccountModal
          editingAccount={editingAccount}
          onClose={() => setAccountModalOpen(false)}
          onSubmitAccount={handleSubmitAccount}
          onOpenExternalURL={openExternalURL}
        />
      )}

      {/* One-time Encrypted Account Sync to Mobile Modal */}
      {accountSyncModalOpen && (
        <AccountSyncModal
          accounts={accounts}
          claimedEvent={accountSyncClaimed}
          onClose={() => {
            setAccountSyncModalOpen(false);
            setAccountSyncClaimed(null);
          }}
        />
      )}

      {/* OAuth2 Authorization Modal */}
      {oauthAccount && (
        <div className="modal-backdrop" onClick={() => setOAuthAccount(null)}>
          <form
            className="modal oauth-modal"
            role="dialog"
            aria-modal="true"
            aria-labelledby="oauth-modal-title"
            onClick={(e) => e.stopPropagation()}
            onSubmit={handleStartOAuth}
          >
            <CustomScrollArea
              className="modal-scroll"
              contentClassName="oauth-modal-inner"
              overscrollContain
            >
            <div className="card-header">
              <h3 id="oauth-modal-title" className="card-title">
                OAuth2 授权 · {oauthAccount.email}
              </h3>
            </div>

            {oauthCaps
              .filter(
                (c) =>
                  c.provider === (oauthAccount.authType === 'oauth_google' ? 'google' : 'microsoft')
              )
              .map((cap) => (
                <div key={cap.provider} className="banner info" style={{ marginBottom: 14 }}>
                  <span>{cap.notice}</span>
                </div>
              ))}

            {oauthAccount.authType === 'oauth_microsoft' ? (
              <details style={{ marginBottom: 12 }}>
                <summary className="field-hint" style={{ cursor: 'pointer' }}>
                  高级选项: 切换授权方式或自定义 Azure Client ID
                </summary>
                <div className="form-grid" style={{ marginTop: 10 }}>
                  <div className="field full">
                    <label htmlFor="oa-mode">授权方式</label>
                    <CustomSelect
                      id="oa-mode"
                      ariaLabel="授权方式"
                      value={oauthMode}
                      options={[
                        { value: 'device_code', label: '设备码授权 (局域网与桌面端通用)' },
                        { value: 'pkce_loopback', label: '本机浏览器回调' },
                      ]}
                      onChange={(val) => setOAuthMode(val as 'pkce_loopback' | 'device_code')}
                    />
                  </div>
                  <div className="field full">
                    <label htmlFor="oa-cid">自定义 Client ID (留空使用内置默认值)</label>
                    <input
                      id="oa-cid"
                      type="text"
                      value={oauthClientId}
                      onChange={(e) => setOAuthClientId(e.target.value)}
                      placeholder="已内置默认应用 ID, 留空即可"
                    />
                  </div>
                </div>
              </details>
            ) : (
              <div className="form-grid">
                <div className="field full">
                  <label htmlFor="oa-cid">Google Client ID</label>
                  <input
                    id="oa-cid"
                    type="text"
                    value={oauthClientId}
                    onChange={(e) => setOAuthClientId(e.target.value)}
                    placeholder="Google Cloud 桌面应用 Client ID"
                  />
                </div>
                <div className="field full">
                  <label htmlFor="oa-csec">
                    Client Secret {oauthAccount.hasOAuthClientSecret ? '(已加密保存, 留空使用已保存密钥)' : '(Google 桌面应用必填)'}
                  </label>
                  <input
                    id="oa-csec"
                    type="password"
                    placeholder={oauthAccount.hasOAuthClientSecret ? '已加密保存, 留空保持不变' : '粘贴桌面应用 Client Secret'}
                    value={oauthClientSecret}
                    onChange={(e) => setOAuthClientSecret(e.target.value)}
                  />
                </div>
              </div>
            )}

            {oauthBusy && !oauthFlow && (
              <div className="card" style={{ marginTop: 12, background: 'var(--surface-subtle)' }}>
                <span className="field-hint">正在向微软请求一次性设备码…</span>
              </div>
            )}

            {oauthFlow && (
              <div className="card" style={{ marginTop: 12, background: 'var(--surface-subtle)' }}>
                {oauthFlow.mode === 'device_code' && oauthFlow.userCode ? (
                  <>
                    <div className="field-hint">点击下方按钮自动复制设备码并打开微软登录页, 粘贴后完成授权:</div>
                    <div className="otp-code" style={{ fontSize: 24, margin: '10px 0 12px' }} translate="no">
                      {oauthFlow.userCode}
                    </div>
                    <div style={{ display: 'flex', flexWrap: 'wrap', gap: 8, alignItems: 'center' }}>
                      <button
                        type="button"
                        className="btn btn-primary"
                        onClick={() =>
                          void copyDeviceCodeAndOpen(
                            oauthFlow.userCode!,
                            oauthFlow.verificationUri || 'https://microsoft.com/devicelogin'
                          )
                        }
                      >
                        {oauthCopied ? (
                          <>
                            <Check size={14} aria-hidden="true" />
                            <span>已复制并打开登录页</span>
                          </>
                        ) : (
                          <>
                            <Copy size={14} aria-hidden="true" />
                            <span>复制设备码并打开微软登录页</span>
                          </>
                        )}
                      </button>
                      <button
                        type="button"
                        className="btn"
                        onClick={() =>
                          void copyOAuthLink(
                            oauthFlow.verificationUri || 'https://microsoft.com/devicelogin'
                          )
                        }
                      >
                        {oauthLinkCopied ? (
                          <>
                            <Check size={14} aria-hidden="true" />
                            <span>已复制链接</span>
                          </>
                        ) : (
                          <>
                            <Copy size={14} aria-hidden="true" />
                            <span>复制登录链接</span>
                          </>
                        )}
                      </button>
                      <span className="field-hint" translate="no">
                        {oauthFlow.verificationUri}
                      </span>
                    </div>
                  </>
                ) : (
                  oauthFlow.authUrl && (
                    <div style={{ display: 'flex', flexWrap: 'wrap', gap: 8, alignItems: 'center' }}>
                      <button
                        type="button"
                        className="btn btn-primary"
                        onClick={() => void openExternalURL(oauthFlow.authUrl!)}
                      >
                        打开浏览器完成授权
                      </button>
                      <button
                        type="button"
                        className="btn"
                        onClick={() => void copyOAuthLink(oauthFlow.authUrl!)}
                      >
                        {oauthLinkCopied ? (
                          <>
                            <Check size={14} aria-hidden="true" />
                            <span>已复制链接</span>
                          </>
                        ) : (
                          <>
                            <Copy size={14} aria-hidden="true" />
                            <span>复制授权链接</span>
                          </>
                        )}
                      </button>
                    </div>
                  )
                )}
                <div className="field-hint" style={{ marginTop: 10 }}>
                  当前状态:{' '}
                  {oauthFlow.state === 'pending'
                    ? '等待你在浏览器中完成确认…'
                    : oauthFlow.state === 'completed'
                      ? '授权成功! 即将自动启动邮箱监听…'
                      : `失败 (${oauthFlow.error || oauthFlow.state})`}
                </div>
              </div>
            )}

            {oauthErr && (
              <div className="banner error" style={{ marginTop: 12 }}>
                <span>{oauthErr}</span>
              </div>
            )}

            <div className="modal-actions">
              <button type="button" className="btn" onClick={() => setOAuthAccount(null)}>
                关闭
              </button>
              <button type="submit" className="btn" disabled={oauthBusy}>
                {oauthBusy ? '请求中…' : oauthFlow ? '重新获取授权码' : '发起授权'}
              </button>
            </div>
            </CustomScrollArea>
          </form>
        </div>
      )}
    </div>
  );
}
