import { parseAndValidateServerUrl } from '../shared/domain';
import type { ConnectionState } from '../shared/types';
import {
  buildSubnetScanOrder,
  extractPortOrDefault,
  extractRFC1918Prefix,
  runTier1SilentDiscovery,
  runTier2SubnetScan,
  type DiscoveredServer,
  type SubnetProgress,
} from './lan-scanner';

export interface LiveConnectionCheck {
  connectionState: ConnectionState;
  serverUrl: string;
}

export interface LanControllerDeps {
  getServerUrlInput: () => string;
  setServerUrlInput: (url: string) => void;
  clearSecretDraft: () => void;
  getLastSavedUrl: () => string;
  getCustomPrefixInput: () => string;
  setBusyUI: (busy: boolean) => void;
  setBoxVisible: (visible: boolean) => void;
  setCustomRowVisible: (visible: boolean) => void;
  setStatusText: (text: string) => void;
  renderCandidates: (items: DiscoveredServer[], onSelect: (item: DiscoveredServer) => void) => void;
  openPermDialog: () => void;
  closePermDialog: () => void;
  showGrantBanner: (origin: string, onGrantClick: () => void) => void;
  hasHostPermission: (url: string) => Promise<{ ok: true; origin: string } | { ok: false; needsGrant: boolean; origin?: string; error: string }>;
  requestHostPermission: (url: string) => Promise<{ ok: true } | { ok: false; error: string }>;
  hasBroadHttpPermission: () => Promise<boolean>;
  requestBroadHttpPermission: () => Promise<boolean>;
  getAllGrantedOrigins: () => Promise<string[]>;
  loadLoopbackSecret: (loopbackOrigin: string) => Promise<string>;
  getLiveState: () => Promise<LiveConnectionCheck | null>;
  saveSelectedUrl: (opts: {
    allowPermissionPrompt: boolean;
    isStillValid: () => boolean;
    silentDiscoveryGuard?: { expectedServerUrl: string };
  }) => Promise<boolean>;
  tier1Fn?: typeof runTier1SilentDiscovery;
  tier2Fn?: typeof runTier2SubnetScan;
}

/**
 * Coordinates two-tier LAN discovery with strict monotonic operation tokens:
 * - Every scan, permission check, dialog confirmation, and candidate apply binds a `seq`
 *   BEFORE any `await` and re-verifies `seq === currentSeq` after EVERY `await`.
 * - Stale operations NEVER mint a new `seq` and NEVER mutate UI or settings.
 * - Silent discovery ONLY runs when confirmed `disconnected` and re-verifies live state
 *   + saved serverUrl before auto-selecting.
 */
export class LanDiscoveryController {
  private deps: LanControllerDeps;
  private currentSeq = 0;
  private busy = false;
  private activeAbort: AbortController | null = null;
  private pendingPermDialog: { seq: number; prefix: string } | null = null;

  constructor(deps: LanControllerDeps) {
    this.deps = deps;
  }

  get isBusy(): boolean {
    return this.busy;
  }

  cancel(showCanceledMsg = false): void {
    const wasBusy = this.busy;
    this.currentSeq++;
    this.pendingPermDialog = null;
    if (this.activeAbort) {
      this.activeAbort.abort();
      this.activeAbort = null;
    }
    this.busy = false;
    this.deps.setBusyUI(false);
    if (wasBusy && showCanceledMsg) {
      this.deps.setBoxVisible(true);
      this.deps.setStatusText('已停止扫描.');
    }
  }

  /**
   * Silent Tier 1 check triggered ONLY when Options opens in confirmed `disconnected` state.
   */
  async runSilentOnOpen(initialState: ConnectionState, initialSavedUrl: string): Promise<void> {
    if (initialState !== 'disconnected') {
      return;
    }
    await this.runManualOrSilent({ silent: true, expectedSavedUrl: initialSavedUrl });
  }

  async onScanButtonClick(): Promise<void> {
    if (this.busy) {
      this.cancel(true);
      return;
    }
    await this.runManualOrSilent({ silent: false });
  }

  async onScanSubnetClick(): Promise<void> {
    if (this.busy) return;
    const raw = this.deps.getCustomPrefixInput().trim();
    let validPrefix = '';
    if (raw !== '') {
      const parsed = extractRFC1918Prefix(raw);
      if (!parsed) {
        this.deps.setBoxVisible(true);
        this.deps.setCustomRowVisible(true);
        this.deps.setStatusText(
          '网段格式无效, 仅允许 RFC1918 私网段前缀 (如 192.168.10、10.0.0、172.16.1).'
        );
        return;
      }
      validPrefix = parsed;
    }

    // Bind seq SYNCHRONOUSLY before awaiting permission check so any cancel/edit invalidates this attempt.
    this.cancel(false);
    const seq = ++this.currentSeq;
    const hasBroad = await this.deps.hasBroadHttpPermission();
    if (seq !== this.currentSeq) return;

    if (hasBroad) {
      await this.runTier2(seq, validPrefix);
    } else {
      this.pendingPermDialog = { seq, prefix: validPrefix };
      this.deps.openPermDialog();
    }
  }

  onPermDialogCancel(): void {
    this.pendingPermDialog = null;
    this.deps.closePermDialog();
  }

  async onPermDialogConfirm(): Promise<void> {
    const pending = this.pendingPermDialog;
    this.pendingPermDialog = null;
    this.deps.closePermDialog();
    if (!pending || pending.seq !== this.currentSeq) {
      return;
    }
    const { seq, prefix } = pending;

    const granted = await this.deps.requestBroadHttpPermission();
    if (seq !== this.currentSeq) return;

    if (!granted) {
      this.deps.setBoxVisible(true);
      this.deps.setCustomRowVisible(true);
      this.deps.setStatusText(
        '未授予通用 HTTP 访问权限, 已取消网段扫描; 你仍可直接手动输入局域网服务地址进行单机授权.'
      );
      return;
    }

    await this.runTier2(seq, prefix);
  }

  private async runManualOrSilent(opts: { silent: boolean; expectedSavedUrl?: string }): Promise<void> {
    this.cancel(false);
    const seq = ++this.currentSeq;
    const ctrl = new AbortController();
    this.activeAbort = ctrl;

    const port = extractPortOrDefault(this.deps.getServerUrlInput());
    if (!opts.silent) {
      this.busy = true;
      this.deps.setBusyUI(true);
      this.deps.setBoxVisible(true);
      this.deps.renderCandidates([], () => undefined);
      this.deps.setStatusText('正在检查本机服务与局域网发现通道…');
    }

    const grantedOrigins = await this.deps.getAllGrantedOrigins();
    if (seq !== this.currentSeq) return;

    const loopbackOrigin = `http://127.0.0.1:${port}`;
    const loopbackSecret = await this.deps.loadLoopbackSecret(loopbackOrigin);
    if (seq !== this.currentSeq) return;

    const tier1 = this.deps.tier1Fn ?? runTier1SilentDiscovery;
    const t1 = await tier1({
      port,
      grantedOrigins,
      loopbackSecret,
      signal: ctrl.signal,
    });
    if (seq !== this.currentSeq || t1.aborted) return;

    this.activeAbort = null;

    if (t1.items.length === 1) {
      this.busy = false;
      this.deps.setBusyUI(false);
      this.deps.setCustomRowVisible(!opts.silent);
      this.deps.renderCandidates([], () => undefined);
      await this.applyCandidate(t1.items[0], {
        seq,
        autoSelected: true,
        silent: opts.silent,
        expectedSavedUrl: opts.expectedSavedUrl,
        hasUserGesture: false,
      });
      return;
    }

    if (t1.items.length > 1) {
      this.busy = false;
      this.deps.setBusyUI(false);
      this.deps.setBoxVisible(true);
      this.deps.setCustomRowVisible(!opts.silent);
      this.deps.setStatusText(`发现 ${t1.items.length} 台可用 Fy1OTP 服务, 请点击选择:`);
      this.deps.renderCandidates(t1.items, (chosen) => {
        const pickSeq = ++this.currentSeq;
        void this.applyCandidate(chosen, {
          seq: pickSeq,
          autoSelected: false,
          silent: false,
          hasUserGesture: true,
        });
      });
      return;
    }

    if (opts.silent) {
      return;
    }

    const hasBroad = await this.deps.hasBroadHttpPermission();
    if (seq !== this.currentSeq) return;

    if (hasBroad) {
      await this.runTier2(seq, '');
    } else {
      this.busy = false;
      this.deps.setBusyUI(false);
      this.deps.setCustomRowVisible(true);
      this.deps.setStatusText('本机与已授权地址均未检测到在线服务, 可授权后扫描局域网私网段或手动输入地址.');
      this.pendingPermDialog = { seq, prefix: '' };
      this.deps.openPermDialog();
    }
  }

  private async runTier2(seq: number, customPrefix: string): Promise<void> {
    if (seq !== this.currentSeq) return;
    const ctrl = new AbortController();
    this.activeAbort = ctrl;
    this.busy = true;
    this.deps.setBusyUI(true);
    this.deps.setBoxVisible(true);
    this.deps.renderCandidates([], () => undefined);
    this.deps.setCustomRowVisible(true);

    const port = extractPortOrDefault(this.deps.getServerUrlInput());
    const prefixes = buildSubnetScanOrder(customPrefix, this.deps.getServerUrlInput());
    if (prefixes.length === 0) {
      if (seq === this.currentSeq) {
        this.busy = false;
        this.deps.setBusyUI(false);
        this.deps.setStatusText('网段格式无效, 仅支持局域网私网段前缀 (例如 192.168.1 或 10.0.0).');
      }
      return;
    }

    this.deps.setStatusText(`正在扫描局域网 ${prefixes[0]}.x:${port}…`);

    const tier2 = this.deps.tier2Fn ?? runTier2SubnetScan;
    const res = await tier2({
      port,
      prefixes,
      signal: ctrl.signal,
      onProgress: (p: SubnetProgress) => {
        if (seq !== this.currentSeq) return;
        const foundNote = p.foundCount > 0 ? ` · 已发现 ${p.foundCount} 台` : '';
        this.deps.setStatusText(`正在扫描 ${p.prefix}.x:${port} (${p.done}/${p.total}${foundNote})…`);
      },
    });
    if (seq !== this.currentSeq || res.aborted) return;

    this.activeAbort = null;
    this.busy = false;
    this.deps.setBusyUI(false);

    if (res.items.length === 1) {
      this.deps.renderCandidates([], () => undefined);
      await this.applyCandidate(res.items[0], {
        seq,
        autoSelected: true,
        silent: false,
        hasUserGesture: false,
      });
    } else if (res.items.length > 1) {
      this.deps.setStatusText(`发现 ${res.items.length} 台局域网 Fy1OTP 服务, 请点击选择:`);
      this.deps.renderCandidates(res.items, (chosen) => {
        const pickSeq = ++this.currentSeq;
        void this.applyCandidate(chosen, {
          seq: pickSeq,
          autoSelected: false,
          silent: false,
          hasUserGesture: true,
        });
      });
    } else {
      this.deps.renderCandidates([], () => undefined);
      this.deps.setStatusText(
        `已扫描 ${res.scannedPrefixes.map((p) => `${p}.x`).join('、')} (端口 ${port}), 未发现开启局域网接入的 Fy1OTP 服务. 可在下方指定其他私网段或直接手动输入地址.`
      );
    }
  }

  private async applyCandidate(
    cand: DiscoveredServer,
    ctx: {
      seq: number;
      autoSelected: boolean;
      silent: boolean;
      expectedSavedUrl?: string;
      hasUserGesture: boolean;
    }
  ): Promise<void> {
    if (ctx.seq !== this.currentSeq) return;

    const nextParsed = parseAndValidateServerUrl(cand.url);
    if (!nextParsed.ok) return;

    // For silent discovery on page open, re-verify live SW state right before committing so we NEVER
    // overwrite a config that recovered to connected / auth_required / permission_required / connecting
    // or was edited from another extension surface while scanning.
    if (ctx.silent) {
      const live = await this.deps.getLiveState();
      if (ctx.seq !== this.currentSeq) return;
      if (!live || live.connectionState !== 'disconnected') {
        return;
      }
      if (ctx.expectedSavedUrl && live.serverUrl !== ctx.expectedSavedUrl) {
        return;
      }
    }

    const permCheck = await this.deps.hasHostPermission(cand.url);
    if (ctx.seq !== this.currentSeq) return;

    let permitted = permCheck.ok;
    if (!permitted && ctx.hasUserGesture) {
      const granted = await this.deps.requestHostPermission(cand.url);
      if (ctx.seq !== this.currentSeq) return;
      permitted = granted.ok;
    }

    const prevParsed = parseAndValidateServerUrl(this.deps.getLastSavedUrl());
    if (!prevParsed.ok || prevParsed.origin !== nextParsed.origin) {
      this.deps.clearSecretDraft();
    }
    this.deps.setServerUrlInput(cand.url);

    const authLabel = cand.authRequired ? '需密钥' : '免鉴权';
    this.deps.setBoxVisible(true);

    if (permitted) {
      const saved = await this.deps.saveSelectedUrl({
        allowPermissionPrompt: false,
        isStillValid: () => ctx.seq === this.currentSeq,
        silentDiscoveryGuard:
          ctx.silent && ctx.expectedSavedUrl
            ? { expectedServerUrl: ctx.expectedSavedUrl }
            : undefined,
      });
      if (!saved || ctx.seq !== this.currentSeq) return;
      this.deps.setStatusText(
        ctx.autoSelected
          ? `已自动选中 ${cand.url} (${authLabel})`
          : `已选中 ${cand.url} (${authLabel})`
      );
      return;
    }

    this.deps.setStatusText(
      ctx.autoSelected
        ? `已自动填入 ${cand.url} (${authLabel}), 请点击下方按钮完成单机授权连接.`
        : `已填入 ${cand.url} (${authLabel}), 请点击下方按钮完成单机授权连接.`
    );
    this.deps.showGrantBanner(nextParsed.origin, () => {
      void this.deps.saveSelectedUrl({
        allowPermissionPrompt: true,
        isStillValid: () => ctx.seq === this.currentSeq,
      });
    });
  }
}
