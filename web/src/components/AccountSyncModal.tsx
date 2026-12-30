import { useEffect, useMemo, useRef, useState } from 'react';
import QRCode from 'qrcode';
import { Check, ChevronLeft, Copy, QrCode, RefreshCw, ShieldCheck } from 'lucide-react';
import { api, humanizeConnectionError } from '../api';
import type { AccountSyncClaimedEvent, AccountSyncSession, EmailAccount } from '../types';
import { CustomScrollArea } from './CustomScrollArea';
import { ProviderLogo } from './ProviderLogos';
import { PROVIDER_LABELS, normalizeProviderId } from './accountListUtils';
import { runGuardedAccountSyncGeneration } from './accountSyncUtils';

interface AccountSyncModalProps {
  accounts: EmailAccount[];
  claimedEvent: AccountSyncClaimedEvent | null;
  onClose: () => void;
}

export function AccountSyncModal({
  accounts,
  claimedEvent,
  onClose,
}: AccountSyncModalProps) {
  const defaultSelected = useMemo(
    () =>
      accounts
        .filter((a) => a.authType !== 'oauth_google')
        .map((a) => a.id),
    [accounts]
  );

  const [selectedIds, setSelectedIds] = useState<string[]>(defaultSelected);
  const [session, setSession] = useState<AccountSyncSession | null>(null);
  const [qrDataUrl, setQrDataUrl] = useState('');
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState('');
  const [nowMs, setNowMs] = useState(() => Date.now());
  const [copiedPayload, setCopiedPayload] = useState(false);

  const activeSessionIdRef = useRef<string | null>(null);
  const claimedRef = useRef(false);
  const copyTimerRef = useRef<number | null>(null);
  const genSeqRef = useRef(0);
  const mountedRef = useRef(true);

  const isClaimed = Boolean(
    session && claimedEvent && claimedEvent.syncId === session.syncId
  );
  claimedRef.current = isClaimed;

  const remainingSec = useMemo(() => {
    if (!session) return 0;
    const ms = new Date(session.expiresAt).getTime() - nowMs;
    return Math.max(0, Math.ceil(ms / 1000));
  }, [session, nowMs]);

  const isExpired = Boolean(session && !isClaimed && remainingSec <= 0);

  useEffect(() => {
    if (!session || isClaimed) return;
    const timer = window.setInterval(() => setNowMs(Date.now()), 500);
    return () => window.clearInterval(timer);
  }, [session, isClaimed]);

  useEffect(() => {
    mountedRef.current = true;
    return () => {
      mountedRef.current = false;
      genSeqRef.current += 1;
      if (copyTimerRef.current !== null) {
        window.clearTimeout(copyTimerRef.current);
      }
      const sid = activeSessionIdRef.current;
      if (sid && !claimedRef.current) {
        activeSessionIdRef.current = null;
        void api.cancelAccountSyncSession(sid).catch(() => {});
      }
    };
  }, []);

  useEffect(() => {
    const onKeyDown = (e: KeyboardEvent) => {
      if (e.key === 'Escape') {
        e.stopPropagation();
        handleClose();
      }
    };
    window.addEventListener('keydown', onKeyDown);
    return () => window.removeEventListener('keydown', onKeyDown);
  });

  function cancelActiveSessionIfUnclaimed() {
    const sid = activeSessionIdRef.current;
    if (sid && !claimedRef.current) {
      activeSessionIdRef.current = null;
      void api.cancelAccountSyncSession(sid).catch(() => {});
    }
  }

  function handleClose() {
    genSeqRef.current += 1;
    cancelActiveSessionIfUnclaimed();
    onClose();
  }

  function toggleAccount(id: string) {
    genSeqRef.current += 1;
    setBusy(false);
    setSelectedIds((prev) =>
      prev.includes(id) ? prev.filter((x) => x !== id) : [...prev, id]
    );
    setError('');
  }

  function selectAllSupported() {
    genSeqRef.current += 1;
    setBusy(false);
    setSelectedIds(accounts.filter((a) => a.authType !== 'oauth_google').map((a) => a.id));
    setError('');
  }

  function clearSelection() {
    genSeqRef.current += 1;
    setBusy(false);
    setSelectedIds([]);
  }

  async function generateSession() {
    if (selectedIds.length === 0) {
      setError('请至少勾选 1 个要同步到手机的邮箱账号');
      return;
    }
    const seq = ++genSeqRef.current;
    const requestedIds = [...selectedIds];
    const prevSyncId = activeSessionIdRef.current;
    setBusy(true);
    setError('');
    setCopiedPayload(false);
    try {
      const result = await runGuardedAccountSyncGeneration(requestedIds, {
        createSession: (ids) => api.createAccountSyncSession(ids),
        renderQr: (payload) => QRCode.toDataURL(payload, { width: 204, margin: 1 }),
        cancelSession: (syncId) => api.cancelAccountSyncSession(syncId),
        isActive: () => mountedRef.current && genSeqRef.current === seq,
      });
      if (result.status === 'stale_cancelled') {
        return;
      }
      if (result.status === 'qr_failed_cancelled') {
        if (prevSyncId && !claimedRef.current) {
          void api.cancelAccountSyncSession(prevSyncId).catch(() => {});
        }
        activeSessionIdRef.current = null;
        setSession(null);
        setQrDataUrl('');
        throw result.error;
      }
      if (prevSyncId && prevSyncId !== result.session.syncId && !claimedRef.current) {
        void api.cancelAccountSyncSession(prevSyncId).catch(() => {});
      }
      activeSessionIdRef.current = result.session.syncId;
      setNowMs(Date.now());
      setSession(result.session);
      setQrDataUrl(result.qrDataUrl);
    } catch (err) {
      if (mountedRef.current && genSeqRef.current === seq) {
        setError(humanizeConnectionError(err));
      }
    } finally {
      if (mountedRef.current && genSeqRef.current === seq) {
        setBusy(false);
      }
    }
  }

  function backToSelection() {
    genSeqRef.current += 1;
    cancelActiveSessionIfUnclaimed();
    setBusy(false);
    setSession(null);
    setQrDataUrl('');
    setError('');
    setCopiedPayload(false);
  }

  async function copySyncText() {
    if (!session || isClaimed || isExpired) return;
    try {
      await navigator.clipboard.writeText(session.qrPayload);
      setCopiedPayload(true);
      if (copyTimerRef.current !== null) {
        window.clearTimeout(copyTimerRef.current);
      }
      copyTimerRef.current = window.setTimeout(() => {
        setCopiedPayload(false);
        copyTimerRef.current = null;
      }, 1800);
    } catch {
      setError('复制失败，请直接使用手机扫码');
    }
  }

  const step = session ? 2 : 1;

  return (
    <div className="modal-backdrop" onClick={handleClose}>
      <div
        className="modal wizard-modal sync-modal"
        role="dialog"
        aria-modal="true"
        aria-labelledby="sync-modal-title"
        onClick={(e) => e.stopPropagation()}
      >
        <header className="wizard-header">
          <div className="wizard-header-left">
            {step === 2 && (
              <button
                type="button"
                className="wizard-back-btn"
                aria-label="返回重新选择邮箱"
                title="返回重新选择邮箱"
                onClick={backToSelection}
              >
                <ChevronLeft size={16} aria-hidden="true" />
              </button>
            )}
            <div className="wizard-header-titles">
              <h3 id="sync-modal-title" className="wizard-title">
                {step === 1 ? '同步邮箱到手机' : '手机扫码导入邮箱'}
              </h3>
              <p className="wizard-subtitle">
                {step === 1
                  ? '勾选要同步到安卓直连邮箱的账号，手机端导入前可自定义冲突处理'
                  : '在安卓端「邮箱监听 -> 从电脑扫码同步」扫描下方一次性加密码'}
              </p>
            </div>
          </div>
          <span className="wizard-step-badge">{step} / 2</span>
        </header>

        <CustomScrollArea
          className="wizard-scroll"
          overscrollContain
          resetScrollKey={`sync-${step}`}
        >
          {step === 1 ? (
            <section className="wizard-body sync-body">
              <div className="sync-toolbar">
                <span className="sync-count">
                  已选 <strong>{selectedIds.length}</strong> / {accounts.length} 个邮箱
                </span>
                <div className="sync-toolbar-actions">
                  <button
                    type="button"
                    className="btn btn-sm"
                    onClick={selectAllSupported}
                  >
                    全选推荐项
                  </button>
                  <button
                    type="button"
                    className="btn btn-sm"
                    onClick={clearSelection}
                    disabled={selectedIds.length === 0}
                  >
                    清空
                  </button>
                </div>
              </div>

              <div className="sync-account-list">
                {accounts.map((acc) => {
                  const checked = selectedIds.includes(acc.id);
                  const isMsOAuth = acc.authType === 'oauth_microsoft';
                  const isGoogleOAuth = acc.authType === 'oauth_google';
                  return (
                    <label
                      key={acc.id}
                      className={`sync-account-item ${checked ? 'is-checked' : ''}`}
                    >
                      <input
                        type="checkbox"
                        checked={checked}
                        onChange={() => toggleAccount(acc.id)}
                      />
                      <span className="sync-account-logo">
                        <ProviderLogo provider={acc.provider} size={24} />
                      </span>
                      <span className="sync-account-meta">
                        <span className="sync-account-name-row">
                          <span className="sync-account-name">{acc.name || acc.email}</span>
                          {isMsOAuth ? (
                            <span className="pill warn">手机需独立授权</span>
                          ) : isGoogleOAuth ? (
                            <span className="pill muted">需改用应用密码</span>
                          ) : (
                            <span className="pill ok">含授权码直连</span>
                          )}
                        </span>
                        <span className="sync-account-email" translate="no">
                          {acc.name && acc.name !== acc.email
                            ? acc.email
                            : PROVIDER_LABELS[normalizeProviderId(acc.provider)] ?? acc.provider}
                        </span>
                      </span>
                    </label>
                  );
                })}
              </div>

              <div className="sync-security-note">
                <ShieldCheck size={15} aria-hidden="true" />
                <span>
                  一次性端到端加密传输（90 秒有效，领取一次立即销毁，不落盘、不经云端）。微软邮箱仅同步配置，在手机单独完成设备码授权可防两端互踢；电脑本机代理不会同步，电脑已读策略将按开关映射至手机端。
                </span>
              </div>

              {error && (
                <div className="banner error" role="alert">
                  <span>{error}</span>
                </div>
              )}

              <div className="wizard-footer wizard-footer-end">
                <button type="button" className="btn" onClick={handleClose}>
                  取消
                </button>
                <button
                  type="button"
                  className="btn btn-primary"
                  disabled={busy || selectedIds.length === 0}
                  onClick={generateSession}
                >
                  <QrCode size={15} aria-hidden="true" />
                  <span>{busy ? '生成加密码中…' : `生成同步二维码 (${selectedIds.length})`}</span>
                </button>
              </div>
            </section>
          ) : (
            session && (
              <section className="wizard-body sync-body">
                {isClaimed ? (
                  <div className="sync-claimed-card" role="status">
                    <div className="sync-claimed-icon">
                      <Check size={22} aria-hidden="true" />
                    </div>
                    <h4>同步码已使用，请在手机端检查接收结果</h4>
                    <p>
                      设备「{claimedEvent?.deviceName || 'Android 手机'}」已消耗本次一次性同步码，本机密文会话已自动销毁。请在手机上确认导入与冲突策略；若手机提示超时未收到，请重新生成同步码。
                    </p>
                  </div>
                ) : isExpired ? (
                  <div className="sync-claimed-card sync-expired-card" role="status">
                    <h4>同步二维码已过期</h4>
                    <p>一次性加密会话已自动失效并清除，请点击下方按钮重新生成。</p>
                    <button
                      type="button"
                      className="btn btn-primary"
                      disabled={busy}
                      onClick={generateSession}
                    >
                      <RefreshCw size={14} aria-hidden="true" />
                      <span>{busy ? '重新生成中…' : '重新生成同步码'}</span>
                    </button>
                  </div>
                ) : (
                  <div className="sync-qr-stage">
                    <div className="sync-qr-box">
                      {qrDataUrl && (
                        <img
                          src={qrDataUrl}
                          alt="同步邮箱到手机的一次性加密二维码"
                          width={204}
                          height={204}
                        />
                      )}
                    </div>
                    <div className="sync-qr-info">
                      <div className="sync-qr-countdown">
                        剩余有效时间 <strong className="mono">{remainingSec}s</strong> · 领取一次即焚毁
                      </div>
                      <ul className="sync-qr-summary">
                        <li>本次打包 <strong>{session.accountCount}</strong> 个邮箱（密码直连 {session.passwordCount} 个{session.oauthMicrosoftCount > 0 ? ` · 微软独立授权 ${session.oauthMicrosoftCount} 个` : ''}{session.oauthGoogleCount > 0 ? ` · Google OAuth 提示 ${session.oauthGoogleCount} 个` : ''}）</li>
                        <li>局域网入口: <code className="mono" translate="no">{session.endpoints[0]}</code></li>
                        <li>请确保手机与电脑处于同一局域网（或 Tailscale 节点可达）。</li>
                      </ul>
                      <div className="sync-qr-actions">
                        <button
                          type="button"
                          className="btn btn-sm"
                          disabled={busy}
                          onClick={generateSession}
                        >
                          <RefreshCw size={13} aria-hidden="true" />
                          <span>刷新二维码</span>
                        </button>
                        <button
                          type="button"
                          className="btn btn-sm"
                          onClick={copySyncText}
                        >
                          {copiedPayload ? (
                            <>
                              <Check size={13} aria-hidden="true" />
                              <span>已复制同步文本</span>
                            </>
                          ) : (
                            <>
                              <Copy size={13} aria-hidden="true" />
                              <span>复制同步文本</span>
                            </>
                          )}
                        </button>
                      </div>
                    </div>
                  </div>
                )}

                {error && (
                  <div className="banner error" role="alert">
                    <span>{error}</span>
                  </div>
                )}

                <div className="wizard-footer">
                  <button type="button" className="btn" onClick={backToSelection}>
                    重新选择邮箱
                  </button>
                  <button type="button" className="btn btn-primary" onClick={handleClose}>
                    {isClaimed ? '完成' : '关闭'}
                  </button>
                </div>
              </section>
            )
          )}
        </CustomScrollArea>
      </div>
    </div>
  );
}
