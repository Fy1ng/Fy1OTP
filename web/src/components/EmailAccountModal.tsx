import { useEffect, useMemo, useRef, useState } from 'react';
import { Check, ChevronLeft, ChevronRight, Copy, ExternalLink, ShieldCheck } from 'lucide-react';
import {
  EMAIL_PROVIDERS,
  assembleEmail,
  getProviderById,
  splitEmailForProvider,
  type AuthModeId,
  type EmailProviderDef,
} from '../providers';
import type { EmailAccount } from '../types';
import { CustomSelect } from './CustomSelect';
import { ProviderLogo } from './ProviderLogos';

export type AccountFormPayload = {
  name: string;
  provider: string;
  email: string;
  imapHost: string;
  imapPort: number;
  useTls: boolean;
  authType: AuthModeId;
  password: string;
  mailbox: string;
  sendImapId: boolean;
  proxyUrl: string;
  oauthClientId: string;
  enabled: boolean;
};

interface EmailAccountModalProps {
  editingAccount: EmailAccount | null;
  onClose: () => void;
  onSubmitAccount: (payload: AccountFormPayload, editingId?: string) => Promise<void>;
  onOpenExternalURL: (url: string) => void | Promise<void>;
}

const AUTH_MODE_LABELS: Record<AuthModeId, string> = {
  password: '密码 / 授权码',
  oauth_microsoft: '微软 OAuth2',
  oauth_google: 'Google OAuth2',
};

export function EmailAccountModal({
  editingAccount,
  onClose,
  onSubmitAccount,
  onOpenExternalURL,
}: EmailAccountModalProps) {
  const isEdit = Boolean(editingAccount);

  const initialProvider = useMemo<EmailProviderDef | null>(
    () => (editingAccount ? getProviderById(editingAccount.provider) : null),
    [editingAccount]
  );

  const [step, setStep] = useState<1 | 2>(isEdit ? 2 : 1);
  const [provider, setProvider] = useState<EmailProviderDef | null>(initialProvider);

  const initialSplit = useMemo(() => {
    if (!editingAccount || !initialProvider) {
      return { localPart: '', domainIdx: 0, matched: false };
    }
    return splitEmailForProvider(editingAccount.email, initialProvider);
  }, [editingAccount, initialProvider]);

  const [localInput, setLocalInput] = useState(initialSplit.localPart);
  const [domainIdx, setDomainIdx] = useState(initialSplit.domainIdx);
  const [freeEmailOverride, setFreeEmailOverride] = useState(
    Boolean(isEdit && initialProvider && initialProvider.domains.length > 0 && !initialSplit.matched)
  );
  const [authType, setAuthType] = useState<AuthModeId>(
    editingAccount?.authType ?? initialProvider?.authModes[0].id ?? 'password'
  );
  const [password, setPassword] = useState('');
  const [oauthClientId, setOAuthClientId] = useState(editingAccount?.oauthClientId ?? '');
  const [name, setName] = useState(editingAccount?.name ?? '');
  const [proxyUrl, setProxyUrl] = useState(editingAccount?.proxyUrl ?? '');
  const [imapHost, setImapHost] = useState(editingAccount?.imapHost ?? initialProvider?.imapHost ?? '');
  const [imapPort, setImapPort] = useState(editingAccount?.imapPort ?? 993);
  const [mailbox, setMailbox] = useState(editingAccount?.mailbox || 'INBOX');
  const [useTls, setUseTls] = useState(editingAccount?.useTls ?? true);
  const [sendImapId, setSendImapId] = useState(
    editingAccount?.sendImapId ?? initialProvider?.sendImapId ?? false
  );
  const [advancedOpen, setAdvancedOpen] = useState(false);
  const [formError, setFormError] = useState('');
  const [saving, setSaving] = useState(false);
  const [credLinkCopied, setCredLinkCopied] = useState(false);

  const modalRef = useRef<HTMLDivElement | null>(null);
  const emailInputRef = useRef<HTMLInputElement | null>(null);
  const passwordInputRef = useRef<HTMLInputElement | null>(null);
  const googleCidInputRef = useRef<HTMLInputElement | null>(null);
  const customHostInputRef = useRef<HTMLInputElement | null>(null);
  const advHostInputRef = useRef<HTMLInputElement | null>(null);
  const isComposingRef = useRef(false);
  const justPastedRef = useRef(false);
  const splitSeqRef = useRef(0);
  const copyTimerRef = useRef<number | null>(null);
  const localInputRef = useRef(initialSplit.localPart);

  function updateLocalInput(next: string) {
    localInputRef.current = next;
    setLocalInput(next);
  }

  function cancelPendingSplit() {
    splitSeqRef.current++;
  }

  useEffect(() => {
    const opener = document.activeElement instanceof HTMLElement ? document.activeElement : null;
    return () => {
      cancelPendingSplit();
      if (copyTimerRef.current !== null) {
        window.clearTimeout(copyTimerRef.current);
      }
      if (opener && opener.isConnected) {
        opener.focus();
      }
    };
  }, []);

  useEffect(() => {
    if (step === 1) {
      window.setTimeout(() => {
        modalRef.current?.focus();
      }, 0);
    } else if (step === 2) {
      window.setTimeout(() => {
        emailInputRef.current?.focus();
      }, 0);
    }
  }, [step, provider]);

  function selectProvider(p: EmailProviderDef) {
    cancelPendingSplit();
    isComposingRef.current = false;
    justPastedRef.current = false;
    setProvider(p);
    setStep(2);
    updateLocalInput('');
    setDomainIdx(0);
    setFreeEmailOverride(false);
    setAuthType(p.authModes[0].id);
    setPassword('');
    setOAuthClientId('');
    setName('');
    setProxyUrl('');
    setImapHost(p.domains[0]?.imapHost ?? p.imapHost ?? '');
    setImapPort(993);
    setMailbox('INBOX');
    setUseTls(true);
    setSendImapId(p.sendImapId);
    setAdvancedOpen(false);
    setFormError('');
    setCredLinkCopied(false);
  }

  function backToStep1() {
    if (isEdit) return;
    cancelPendingSplit();
    isComposingRef.current = false;
    justPastedRef.current = false;
    setStep(1);
    setProvider(null);
    setFormError('');
    setCredLinkCopied(false);
  }

  function syncDomainFromValue(rawValue: string) {
    if (!provider || freeEmailOverride || provider.domains.length === 0) return;
    const parsed = splitEmailForProvider(rawValue, provider);
    if (parsed.matched) {
      setDomainIdx(parsed.domainIdx);
      setImapHost(provider.domains[parsed.domainIdx].imapHost);
    }
  }

  function applyDomainSplit(rawValue: string): boolean {
    if (!provider || freeEmailOverride || provider.domains.length === 0) return false;
    const parsed = splitEmailForProvider(rawValue, provider);
    if (parsed.matched) {
      updateLocalInput(parsed.localPart);
      setDomainIdx(parsed.domainIdx);
      setImapHost(provider.domains[parsed.domainIdx].imapHost);
      return true;
    }
    return false;
  }

  function scheduleSameFrameSplit(fallbackValue: string) {
    const seq = ++splitSeqRef.current;
    queueMicrotask(() => {
      if (seq !== splitSeqRef.current || isComposingRef.current) return;
      const current = localInputRef.current || fallbackValue;
      applyDomainSplit(current);
    });
  }

  function handleLocalEmailChange(e: React.ChangeEvent<HTMLInputElement>) {
    const rawValue = e.target.value;
    const native = e.nativeEvent as InputEvent;
    const composing = isComposingRef.current || Boolean(native?.isComposing);
    const inputType = native?.inputType ?? '';
    const isPaste = justPastedRef.current || inputType === 'insertFromPaste';
    justPastedRef.current = false;
    cancelPendingSplit();

    if (!provider || freeEmailOverride || provider.domains.length === 0) {
      updateLocalInput(rawValue);
      return;
    }

    // Never mutate input value while IME composition is active (prevents TSF/Blink duplicate commits).
    if (composing) {
      updateLocalInput(rawValue);
      syncDomainFromValue(rawValue);
      return;
    }

    // Explicit clipboard paste: split immediately so pasted full email separates cleanly.
    if (isPaste) {
      if (applyDomainSplit(rawValue)) {
        return;
      }
      updateLocalInput(rawValue);
      return;
    }

    // Normal typing or non-composing phrase completion: never rewrite input synchronously.
    const delta = rawValue.length - localInputRef.current.length;
    updateLocalInput(rawValue);
    syncDomainFromValue(rawValue);

    if (
      (delta >= 2 || inputType === 'insertReplacementText') &&
      splitEmailForProvider(rawValue, provider).matched
    ) {
      scheduleSameFrameSplit(rawValue);
    }
  }

  function handleDomainSelect(suffix: string) {
    if (!provider) return;
    const idx = provider.domains.findIndex((d) => d.suffix === suffix);
    if (idx < 0) return;
    cancelPendingSplit();
    setDomainIdx(idx);
    setImapHost(provider.domains[idx].imapHost);
    setCredLinkCopied(false);
    const parsed = splitEmailForProvider(localInputRef.current, provider);
    if (parsed.matched) {
      updateLocalInput(parsed.localPart);
    }
  }

  const effectiveAuthModes = useMemo(() => {
    if (!provider) return [];
    const list = [...provider.authModes];
    if (!list.some((m) => m.id === authType)) {
      list.push({ id: authType, label: AUTH_MODE_LABELS[authType] });
    }
    return list;
  }, [provider, authType]);

  const assembledEmail = provider
    ? assembleEmail(localInput, provider, domainIdx, freeEmailOverride)
    : '';

  const showSuffixMode = Boolean(provider && provider.domains.length > 0 && !freeEmailOverride);
  const showAliasDropdown = Boolean(showSuffixMode && provider && provider.domains.length > 1);
  const showStaticSuffix = Boolean(showSuffixMode && provider && provider.domains.length === 1);

  const activeCredentialLink = useMemo(() => {
    if (!provider || authType !== 'password' || !provider.credentialLink) return null;
    const domainUrl = provider.domains[domainIdx]?.credentialUrl;
    const url = domainUrl || provider.credentialLink.url;
    return {
      label: provider.credentialLink.label,
      url,
      displayUrl: url.replace(/^https?:\/\//, ''),
    };
  }, [provider, authType, domainIdx]);

  async function copyCredentialLink(url: string) {
    try {
      await navigator.clipboard.writeText(url);
    } catch {
      const ta = document.createElement('textarea');
      ta.value = url;
      ta.setAttribute('readonly', 'true');
      ta.style.position = 'fixed';
      ta.style.opacity = '0';
      document.body.appendChild(ta);
      ta.select();
      document.execCommand('copy');
      document.body.removeChild(ta);
    }
    setCredLinkCopied(true);
    if (copyTimerRef.current !== null) {
      window.clearTimeout(copyTimerRef.current);
    }
    copyTimerRef.current = window.setTimeout(() => {
      setCredLinkCopied(false);
      copyTimerRef.current = null;
    }, 2000);
  }

  const submitLabel = useMemo(() => {
    if (saving) return '保存中…';
    if (authType !== 'password' && (!editingAccount || !editingAccount.hasOAuthToken)) {
      return '保存并立即授权';
    }
    return isEdit ? '保存修改' : '添加并启动监听';
  }, [saving, authType, editingAccount, isEdit]);

  async function handleSubmit(e: React.FormEvent) {
    e.preventDefault();
    if (!provider || saving) return;

    const finalEmail = assembleEmail(localInput, provider, domainIdx, freeEmailOverride);
    const atPos = finalEmail.indexOf('@');
    if (!finalEmail || atPos <= 0 || atPos === finalEmail.length - 1) {
      setFormError('请输入有效的邮箱地址或前缀');
      emailInputRef.current?.focus();
      return;
    }

    const finalHost = imapHost.trim();
    if (!finalHost) {
      setFormError('请填写 IMAP 服务器地址');
      if (provider.id === 'custom') {
        customHostInputRef.current?.focus();
      } else {
        setAdvancedOpen(true);
        window.setTimeout(() => advHostInputRef.current?.focus(), 0);
      }
      return;
    }

    if (!isEdit && authType === 'password' && !password.trim()) {
      setFormError(`请填写${provider.passwordLabel || '密码或客户端授权码'}`);
      passwordInputRef.current?.focus();
      return;
    }

    if (authType === 'oauth_google' && !editingAccount?.hasOAuthToken && !oauthClientId.trim()) {
      setFormError('请填写 Google 桌面应用 Client ID');
      googleCidInputRef.current?.focus();
      return;
    }

    setFormError('');
    setSaving(true);
    try {
      let normalizedPassword = password;
      if (
        provider.id === 'gmail' &&
        authType === 'password' &&
        /^[a-zA-Z]{4}(?:\s+[a-zA-Z]{4}){3}$/.test(password.trim())
      ) {
        normalizedPassword = password.replace(/\s+/g, '');
      }
      await onSubmitAccount(
        {
          name: name.trim() || finalEmail,
          provider: provider.id,
          email: finalEmail,
          imapHost: finalHost,
          imapPort: Number(imapPort) || 993,
          useTls,
          authType,
          password: normalizedPassword,
          mailbox: mailbox.trim() || 'INBOX',
          sendImapId,
          proxyUrl: proxyUrl.trim(),
          oauthClientId: oauthClientId.trim(),
          enabled: editingAccount?.enabled ?? true,
        },
        editingAccount?.id
      );
    } catch (err) {
      setFormError(err instanceof Error ? err.message : '保存失败');
    } finally {
      setSaving(false);
    }
  }

  return (
    <div className="modal-backdrop" onClick={onClose}>
      <div
        ref={modalRef}
        tabIndex={-1}
        className="modal wizard-modal"
        role="dialog"
        aria-modal="true"
        aria-labelledby="wizard-modal-title"
        onClick={(e) => e.stopPropagation()}
      >
        <header className="wizard-header">
          <div className="wizard-header-left">
            {!isEdit && step === 2 && (
              <button
                type="button"
                className="wizard-back-btn"
                aria-label="返回平台选择"
                title="返回平台选择"
                onClick={backToStep1}
              >
                <ChevronLeft size={16} aria-hidden="true" />
              </button>
            )}
            {step === 2 && provider && (
              <div className="wizard-header-logo">
                <ProviderLogo provider={provider.id} size={32} />
              </div>
            )}
            <div className="wizard-header-titles">
              <h3 id="wizard-modal-title" className="wizard-title">
                {isEdit
                  ? `编辑 ${provider?.name ?? '邮箱账号'}`
                  : step === 1
                    ? '添加邮箱监听'
                    : `连接 ${provider?.name ?? ''}`}
              </h3>
              <p className="wizard-subtitle" translate={step === 2 ? 'no' : undefined}>
                {isEdit
                  ? editingAccount?.email
                  : step === 1
                    ? '选择你的邮箱服务商, 自动匹配服务器与认证方式'
                    : provider?.subtitle}
              </p>
            </div>
          </div>
          {!isEdit && (
            <span className="wizard-step-badge">{step} / 2</span>
          )}
        </header>

        {step === 1 ? (
          <section className="wizard-body">
            <div className="provider-grid">
              {EMAIL_PROVIDERS.map((p) => (
                <button
                  key={p.id}
                  type="button"
                  className="provider-card"
                  onClick={() => selectProvider(p)}
                >
                  <div className="provider-logo-slot">
                    <ProviderLogo provider={p.id} size={34} />
                  </div>
                  <div className="provider-card-text">
                    <div className="provider-card-name">{p.name}</div>
                    <div className="provider-card-sub" translate="no">
                      {p.subtitle}
                    </div>
                  </div>
                  <ChevronRight size={16} className="provider-card-arrow" aria-hidden="true" />
                </button>
              ))}
            </div>
            <p className="wizard-footnote">
              所有邮箱均采用协议级只读方式拉取新邮件, 绝不会改动原邮箱里的未读状态.
            </p>
            <div className="wizard-footer wizard-footer-end">
              <button type="button" className="btn" onClick={onClose}>
                取消
              </button>
            </div>
          </section>
        ) : (
          provider && (
            <form className="wizard-body wizard-form" onSubmit={handleSubmit} noValidate>
              <div className="wizard-tip">{provider.tip}</div>

              {/* Email input with auto suffix or custom alias dropdown */}
              <div className="field">
                <label htmlFor="acc-email-local">邮箱地址</label>
                <div className="compound-input">
                  <input
                    ref={emailInputRef}
                    id="acc-email-local"
                    type={showSuffixMode ? 'text' : 'email'}
                    autoComplete="off"
                    className="compound-text"
                    placeholder={
                      !showSuffixMode
                        ? provider.emailPlaceholder || '输入完整邮箱地址'
                        : provider.id === 'qq'
                          ? '输入 QQ 号或别名前缀'
                          : provider.id === 'gmail'
                            ? '输入邮箱前缀 (例如 fyingwork)'
                            : '输入邮箱前缀'
                    }
                    value={localInput}
                    onCompositionStart={() => {
                      isComposingRef.current = true;
                      justPastedRef.current = false;
                      cancelPendingSplit();
                    }}
                    onCompositionEnd={(e) => {
                      isComposingRef.current = false;
                      const val = e.currentTarget.value;
                      localInputRef.current = val;
                      syncDomainFromValue(val);
                      scheduleSameFrameSplit(val);
                    }}
                    onPaste={() => {
                      justPastedRef.current = true;
                      cancelPendingSplit();
                    }}
                    onChange={handleLocalEmailChange}
                    onBlur={() => {
                      cancelPendingSplit();
                      if (!isComposingRef.current) {
                        applyDomainSplit(localInputRef.current);
                      }
                    }}
                  />
                  {showStaticSuffix && (
                    <span className="compound-static-suffix" translate="no">
                      {provider.domains[0].suffix}
                    </span>
                  )}
                  {showAliasDropdown && (
                    <div className="compound-dropdown-wrap">
                      <CustomSelect
                        id="acc-email-suffix"
                        variant="inline-suffix"
                        align="right"
                        ariaLabel="选择邮箱后缀"
                        translateNo
                        value={provider.domains[domainIdx]?.suffix ?? provider.domains[0].suffix}
                        options={provider.domains.map((d) => ({ value: d.suffix, label: d.suffix }))}
                        onChange={handleDomainSelect}
                      />
                    </div>
                  )}
                </div>
                {showSuffixMode && (
                  <div className="compound-meta">
                    <span className="truncate" translate="no">
                      {assembledEmail
                        ? `完整地址: ${assembledEmail}`
                        : `将自动补全后缀 ${provider.domains[domainIdx]?.suffix ?? ''}`}
                    </span>
                    <span className="compound-paste-hint">支持直接粘贴完整邮箱</span>
                  </div>
                )}
              </div>

              {/* Segmented auth toggle when provider offers >1 valid method */}
              {effectiveAuthModes.length > 1 && (
                <div className="field">
                  <span className="field-label">认证方式</span>
                  <div
                    className="seg-wrap"
                    style={{ gridTemplateColumns: `repeat(${effectiveAuthModes.length}, minmax(0, 1fr))` }}
                  >
                    {effectiveAuthModes.map((m) => (
                      <button
                        key={m.id}
                        type="button"
                        className="seg-btn"
                        aria-pressed={authType === m.id}
                        onClick={() => setAuthType(m.id)}
                      >
                        <span className="truncate">{m.label}</span>
                      </button>
                    ))}
                  </div>
                </div>
              )}

              {/* Credential block by auth mode */}
              {authType === 'password' && (
                <div className="field">
                  <label htmlFor="acc-password">
                    {provider.passwordLabel || '密码 / 客户端授权码'}
                    {editingAccount?.hasPassword ? ' (留空保持原密钥)' : ''}
                  </label>
                  <input
                    ref={passwordInputRef}
                    id="acc-password"
                    type="password"
                    placeholder={
                      editingAccount?.hasPassword
                        ? '已加密保存, 留空则保持不变'
                        : provider.passwordPlaceholder || '填写邮箱授权码或应用专用密码'
                    }
                    value={password}
                    onChange={(e) => setPassword(e.target.value)}
                  />
                  {activeCredentialLink && (
                    <div className="cred-link-row">
                      <button
                        type="button"
                        id="acc-open-cred-url"
                        className="btn btn-sm"
                        onClick={() => void onOpenExternalURL(activeCredentialLink.url)}
                      >
                        <ExternalLink size={13} aria-hidden="true" />
                        <span>{activeCredentialLink.label}</span>
                      </button>
                      <button
                        type="button"
                        id="acc-copy-cred-url"
                        className="btn btn-sm"
                        onClick={() => void copyCredentialLink(activeCredentialLink.url)}
                      >
                        {credLinkCopied ? (
                          <>
                            <Check size={13} aria-hidden="true" />
                            <span>已复制链接</span>
                          </>
                        ) : (
                          <>
                            <Copy size={13} aria-hidden="true" />
                            <span>复制链接</span>
                          </>
                        )}
                      </button>
                      <span
                        className="cred-link-url"
                        translate="no"
                        title={activeCredentialLink.url}
                      >
                        {activeCredentialLink.displayUrl}
                      </span>
                    </div>
                  )}
                </div>
              )}

              {authType === 'oauth_microsoft' && (
                <div className="wizard-oauth-card">
                  <ShieldCheck size={16} aria-hidden="true" className="wizard-oauth-icon" />
                  <div className="wizard-oauth-copy">
                    <div className="wizard-oauth-title">已内置微软默认应用 ID, 免填密钥</div>
                    <div className="wizard-oauth-desc">
                      {editingAccount?.hasOAuthToken
                        ? '当前账号已完成 OAuth 授权, 如需更换账号可在保存后点击「重新授权」.'
                        : '点击下方「保存并立即授权」后将自动弹出一次性设备码, 点一下即可拉起系统浏览器登录.'}
                    </div>
                  </div>
                </div>
              )}

              {authType === 'oauth_google' && (
                <div className="field">
                  <label htmlFor="acc-google-cid">Google 桌面应用 Client ID</label>
                  <input
                    ref={googleCidInputRef}
                    id="acc-google-cid"
                    type="text"
                    placeholder="粘贴 Google Cloud 桌面应用 Client ID"
                    value={oauthClientId}
                    onChange={(e) => setOAuthClientId(e.target.value)}
                  />
                  <span className="field-hint">
                    Google OAuth 仅支持本机桌面回调; 无头服务器推荐切回「应用专用密码」.
                  </span>
                </div>
              )}

              {/* Custom provider direct IMAP host/port */}
              {provider.id === 'custom' && (
                <div className="wizard-imap-grid">
                  <div className="field">
                    <label htmlFor="acc-custom-host">IMAP 服务器地址</label>
                    <input
                      ref={customHostInputRef}
                      id="acc-custom-host"
                      type="text"
                      placeholder="例如 imap.whpu.edu.cn"
                      value={imapHost}
                      onChange={(e) => setImapHost(e.target.value)}
                    />
                  </div>
                  <div className="field">
                    <label htmlFor="acc-custom-port">端口</label>
                    <input
                      id="acc-custom-port"
                      type="number"
                      className="tabular"
                      value={imapPort}
                      onChange={(e) => setImapPort(Number(e.target.value) || 993)}
                    />
                  </div>
                </div>
              )}

              {/* Display name + Proxy */}
              <div className="form-grid">
                <div className="field">
                  <label htmlFor="acc-display-name">显示名称 (可选)</label>
                  <input
                    id="acc-display-name"
                    type="text"
                    placeholder="留空则默认显示邮箱地址"
                    value={name}
                    onChange={(e) => setName(e.target.value)}
                  />
                </div>
                <div className="field">
                  <label htmlFor="acc-proxy">单独代理 (可选)</label>
                  <input
                    id="acc-proxy"
                    type="text"
                    placeholder="留空继承全局代理"
                    value={proxyUrl}
                    onChange={(e) => setProxyUrl(e.target.value)}
                  />
                </div>
              </div>

              {/* Collapsible Advanced Settings */}
              <details
                className="wizard-advanced"
                open={advancedOpen}
                onToggle={(e) => setAdvancedOpen((e.currentTarget as HTMLDetailsElement).open)}
              >
                <summary className="wizard-advanced-summary">
                  高级设置 (服务器地址 · 监听文件夹 · 自定义选项)
                </summary>
                <div className="wizard-advanced-grid">
                  <div className="field wizard-span-2">
                    <label htmlFor="acc-adv-host">IMAP 服务器</label>
                    <input
                      ref={advHostInputRef}
                      id="acc-adv-host"
                      type="text"
                      translate="no"
                      value={imapHost}
                      onChange={(e) => setImapHost(e.target.value)}
                    />
                  </div>
                  <div className="field">
                    <label htmlFor="acc-adv-port">端口</label>
                    <input
                      id="acc-adv-port"
                      type="number"
                      className="tabular"
                      value={imapPort}
                      onChange={(e) => setImapPort(Number(e.target.value) || 993)}
                    />
                  </div>
                  <div className="field">
                    <label htmlFor="acc-adv-mailbox">监听文件夹</label>
                    <input
                      id="acc-adv-mailbox"
                      type="text"
                      translate="no"
                      value={mailbox}
                      onChange={(e) => setMailbox(e.target.value)}
                    />
                  </div>
                  {authType === 'oauth_microsoft' && (
                    <div className="field wizard-span-2">
                      <label htmlFor="acc-adv-ms-cid">自定义微软 Client ID (可选)</label>
                      <input
                        id="acc-adv-ms-cid"
                        type="text"
                        placeholder="留空使用内置默认值"
                        value={oauthClientId}
                        onChange={(e) => setOAuthClientId(e.target.value)}
                      />
                    </div>
                  )}
                  <div className="wizard-advanced-checks">
                    <label className="checkbox-row">
                      <input
                        type="checkbox"
                        checked={useTls}
                        onChange={(e) => setUseTls(e.target.checked)}
                      />
                      <span>使用 TLS 加密连接</span>
                    </label>
                    {(provider.showImapIdOption || sendImapId) && (
                      <label className="checkbox-row">
                        <input
                          type="checkbox"
                          checked={sendImapId}
                          onChange={(e) => setSendImapId(e.target.checked)}
                        />
                        <span>发送 IMAP ID (网易 163/126 必需)</span>
                      </label>
                    )}
                  </div>
                </div>
              </details>

              {formError && (
                <div className="banner error" role="alert">
                  <span>{formError}</span>
                </div>
              )}

              <div className="wizard-footer">
                {!isEdit ? (
                  <button type="button" className="btn" onClick={backToStep1}>
                    上一步
                  </button>
                ) : (
                  <button type="button" className="btn" onClick={onClose}>
                    取消
                  </button>
                )}
                <div className="wizard-footer-right">
                  {!isEdit && (
                    <button type="button" className="btn" onClick={onClose}>
                      取消
                    </button>
                  )}
                  <button type="submit" className="btn btn-primary" disabled={saving}>
                    {submitLabel}
                  </button>
                </div>
              </div>
            </form>
          )
        )}
      </div>
    </div>
  );
}
