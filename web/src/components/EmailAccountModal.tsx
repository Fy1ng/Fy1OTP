import { useEffect, useMemo, useRef, useState } from 'react';
import { Check, ChevronLeft, ChevronRight, Copy, ExternalLink, ShieldCheck, Upload } from 'lucide-react';
import {
  MORE_EMAIL_PROVIDERS,
  PRIMARY_EMAIL_PROVIDERS,
  assembleEmail,
  getProviderById,
  splitEmailForProvider,
  type AuthModeId,
  type EmailProviderDef,
} from '../providers';
import type { EmailAccount, MarkReadMode } from '../types';
import { CustomScrollArea } from './CustomScrollArea';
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
  oauthClientSecret?: string;
  markReadMode: MarkReadMode;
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

const MARK_READ_OPTIONS: { id: MarkReadMode; label: string; hint: string }[] = [
  {
    id: 'off',
    label: '保持未读 (默认)',
    hint: '仅只读监测新邮件, 绝不改动邮箱内任何邮件的未读状态.',
  },
  {
    id: 'on_extract',
    label: '提取后标已读',
    hint: '仅在明确识别出验证码时将对应邮件标为已读, 普通邮件与促销码保持未读.',
  },
  {
    id: 'on_used',
    label: '使用后标已读',
    hint: '提取时保持未读; 仅在点击「标记已用」或浏览器自动填入后将对应邮件标为已读.',
  },
];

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
  const [oauthClientSecret, setOAuthClientSecret] = useState('');
  const [googleImportStatus, setGoogleImportStatus] = useState('');
  const [markReadMode, setMarkReadMode] = useState<MarkReadMode>(editingAccount?.markReadMode ?? 'off');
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
  const [moreProvidersView, setMoreProvidersView] = useState(false);
  const [formError, setFormError] = useState('');
  const [saving, setSaving] = useState(false);
  const [credLinkCopied, setCredLinkCopied] = useState(false);

  const modalRef = useRef<HTMLDivElement | null>(null);
  const emailInputRef = useRef<HTMLInputElement | null>(null);
  const passwordInputRef = useRef<HTMLInputElement | null>(null);
  const googleCidInputRef = useRef<HTMLInputElement | null>(null);
  const googleJsonInputRef = useRef<HTMLInputElement | null>(null);
  const customHostInputRef = useRef<HTMLInputElement | null>(null);
  const advHostInputRef = useRef<HTMLInputElement | null>(null);
  const isComposingRef = useRef(false);
  const justPastedRef = useRef(false);
  const splitSeqRef = useRef(0);
  const googleImportSeqRef = useRef(0);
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
      googleImportSeqRef.current++;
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
    googleImportSeqRef.current++;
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
    setOAuthClientSecret('');
    setGoogleImportStatus('');
    setMarkReadMode('off');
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
    googleImportSeqRef.current++;
    isComposingRef.current = false;
    justPastedRef.current = false;
    setStep(1);
    setProvider(null);
    setFormError('');
    setGoogleImportStatus('');
    setCredLinkCopied(false);
  }

  async function handleGoogleJsonFile(e: React.ChangeEvent<HTMLInputElement>) {
    const file = e.target.files?.[0];
    e.target.value = '';
    if (!file) return;
    const seq = ++googleImportSeqRef.current;
    if (file.size > 64 * 1024) {
      setGoogleImportStatus('');
      setFormError('凭据文件过大 (超过 64 KB), 请确认选择的是 Google Cloud 下载的 OAuth 桌面客户端 JSON');
      return;
    }
    try {
      const text = await file.text();
      if (seq !== googleImportSeqRef.current) return;
      const parsed = JSON.parse(text) as Record<string, unknown>;
      if (parsed.web && !parsed.installed) {
        setGoogleImportStatus('');
        setFormError('检测到 Web 应用凭据, 请在 Google Cloud 创建「桌面应用 (Desktop app)」凭据后再导入');
        return;
      }
      const inst = parsed.installed as Record<string, unknown> | undefined;
      const cid = typeof inst?.client_id === 'string' ? inst.client_id.trim() : '';
      const csec = typeof inst?.client_secret === 'string' ? inst.client_secret.trim() : '';
      if (!cid || !csec) {
        setGoogleImportStatus('');
        setFormError('JSON 中缺少有效的桌面客户端 client_id 或 client_secret');
        return;
      }
      setOAuthClientId(cid);
      setOAuthClientSecret(csec);
      setFormError('');
      setGoogleImportStatus('已导入 Google 桌面应用凭据 (保存后自动加密存入本机配置)');
    } catch {
      if (seq !== googleImportSeqRef.current) return;
      setGoogleImportStatus('');
      setFormError('无法解析所选文件, 请选择从 Google Cloud 控制台下载的原始 JSON 文件');
    }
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
    const targetDomain = provider.domains[idx];
    const currentRaw = localInputRef.current.trim();
    if (!targetDomain.freeEmail && currentRaw.includes('@')) {
      const beforeAt = currentRaw.slice(0, currentRaw.indexOf('@')).trim();
      if (beforeAt) {
        updateLocalInput(beforeAt);
        return;
      }
    }
    const parsed = splitEmailForProvider(currentRaw, provider);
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

  const activeDomain = provider?.domains[domainIdx];
  const isFreeDomainEntry = Boolean(activeDomain?.freeEmail);
  const showSuffixMode = Boolean(provider && provider.domains.length > 0 && !freeEmailOverride);
  const showAliasDropdown = Boolean(showSuffixMode && provider && provider.domains.length > 1);
  const showStaticSuffix = Boolean(showSuffixMode && provider && provider.domains.length === 1 && !isFreeDomainEntry);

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

  const hasMatchingOAuthToken = Boolean(
    editingAccount?.hasOAuthToken && editingAccount.authType === authType
  );

  const submitLabel = useMemo(() => {
    if (saving) return '保存中…';
    if (authType !== 'password' && !hasMatchingOAuthToken) {
      return '保存并立即授权';
    }
    return isEdit ? '保存修改' : '添加并启动监听';
  }, [saving, authType, hasMatchingOAuthToken, isEdit]);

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

    const finalHost = authType === 'oauth_google' ? 'gmail.googleapis.com' : imapHost.trim();
    if (authType !== 'oauth_google' && !finalHost) {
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

    if (authType === 'oauth_google' && !hasMatchingOAuthToken && !oauthClientId.trim()) {
      setFormError('请导入 Google 桌面应用凭据 JSON 或填写 Client ID');
      googleCidInputRef.current?.focus();
      return;
    }

    setFormError('');
    setSaving(true);
    try {
      let normalizedPassword = password;
      if (
        (provider.id === 'gmail' || provider.id === 'yahoo') &&
        authType === 'password' &&
        /^[a-zA-Z]{4}(?:\s+[a-zA-Z]{4}){3}$/.test(password.trim())
      ) {
        normalizedPassword = password.replace(/\s+/g, '');
      }
      const payload: AccountFormPayload = {
        name: name.trim() || finalEmail,
        provider: provider.id,
        email: finalEmail,
        imapHost: finalHost,
        imapPort: authType === 'oauth_google' ? 443 : Number(imapPort) || 993,
        useTls: authType === 'oauth_google' ? true : useTls,
        authType,
        password: authType === 'password' ? normalizedPassword : '',
        mailbox: mailbox.trim() || 'INBOX',
        sendImapId: authType === 'oauth_google' ? false : sendImapId,
        proxyUrl: proxyUrl.trim(),
        oauthClientId: authType === 'password' ? '' : oauthClientId.trim(),
        markReadMode,
        enabled: editingAccount?.enabled ?? true,
      };
      if (authType === 'oauth_google' && oauthClientSecret.trim()) {
        payload.oauthClientSecret = oauthClientSecret.trim();
      }
      await onSubmitAccount(payload, editingAccount?.id);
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
            {!isEdit && (step === 2 || moreProvidersView) && (
              <button
                type="button"
                className="wizard-back-btn"
                aria-label={step === 2 ? (moreProvidersView ? '返回更多邮箱' : '返回平台选择') : '返回常用邮箱'}
                title={step === 2 ? (moreProvidersView ? '返回更多邮箱' : '返回平台选择') : '返回常用邮箱'}
                onClick={step === 2 ? backToStep1 : () => setMoreProvidersView(false)}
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
                    ? moreProvidersView
                      ? '更多邮箱与高校 / 自建'
                      : '添加邮箱监听'
                    : `连接 ${provider?.name ?? ''}`}
              </h3>
              <p className="wizard-subtitle" translate={step === 2 ? 'no' : undefined}>
                {isEdit
                  ? editingAccount?.email
                  : step === 1
                    ? moreProvidersView
                      ? '选择企业、教育、运营商或任意高校 / 自建 IMAP 邮箱'
                      : '选择你的邮箱服务商, 自动匹配服务器与认证方式'
                    : provider?.subtitle}
              </p>
            </div>
          </div>
          {!isEdit && (
            <span className="wizard-step-badge">{step} / 2</span>
          )}
        </header>

        <CustomScrollArea
          className="wizard-scroll"
          overscrollContain
          resetScrollKey={`${step}-${moreProvidersView ? 'more' : 'primary'}-${provider?.id ?? ''}`}
        >
        {step === 1 ? (
          <section className="wizard-body">
            {!moreProvidersView ? (
              <>
                <div className="provider-grid">
                  {PRIMARY_EMAIL_PROVIDERS.map((p) => (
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

                <button
                  type="button"
                  className="provider-more-entry"
                  onClick={() => setMoreProvidersView(true)}
                >
                  <span className="provider-more-copy">
                    <span className="provider-more-title">更多邮箱与高校 / 自建</span>
                    <span className="provider-more-sub">
                      Microsoft 365 教育版 · 阿里云 · 腾讯企业邮 · 网易企业邮 · 飞书 · 新浪 · 139/189 · 高校自建
                    </span>
                  </span>
                  <ChevronRight size={16} aria-hidden="true" className="provider-card-arrow" />
                </button>

                <p className="wizard-footnote">
                  默认采用只读方式监测新邮件; 如开启「自动标已读」, 仅会标记明确提取出验证码的邮件, 普通邮件保持未读.
                </p>
                <div className="wizard-footer wizard-footer-end">
                  <button type="button" className="btn" onClick={onClose}>
                    取消
                  </button>
                </div>
              </>
            ) : (
              <>
                <div className="provider-grid">
                  {MORE_EMAIL_PROVIDERS.map((p) => (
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
                  支持任意标准 IMAP 邮箱, 自动兼容高校邮局 GBK/GB18030 中文编码与轮询降级.
                </p>
                <div className="wizard-footer">
                  <button type="button" className="btn" onClick={() => setMoreProvidersView(false)}>
                    返回常用邮箱
                  </button>
                  <button type="button" className="btn" onClick={onClose}>
                    取消
                  </button>
                </div>
              </>
            )}
          </section>
        ) : (
          provider && (
            <form className="wizard-body wizard-form" onSubmit={handleSubmit} noValidate>
              <div className="wizard-tip">
                {provider.id === 'gmail' && authType === 'oauth_google'
                  ? '通过 Google Cloud 桌面应用凭据接入 Gmail REST API (gmail.modify 权限, 约 4 秒本机增量轮询), 仅支持本机桌面回调; 无头服务器推荐切回「应用专用密码」.'
                  : provider.tip}
              </div>

              {/* Email input with auto suffix or custom alias dropdown */}
              <div className="field">
                <label htmlFor="acc-email-local">邮箱地址</label>
                <div className="compound-input">
                  <input
                    ref={emailInputRef}
                    id="acc-email-local"
                    type={showSuffixMode && !isFreeDomainEntry ? 'text' : 'email'}
                    autoComplete="off"
                    className="compound-text"
                    placeholder={
                      isFreeDomainEntry
                        ? activeDomain?.emailPlaceholder || '输入完整企业邮箱地址'
                        : !showSuffixMode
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
                {showSuffixMode && !isFreeDomainEntry && (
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

              {/* Selectable regional IMAP server nodes (e.g. NetEase Enterprise Mail HZ vs North China) */}
              {provider.imapNodes && provider.imapNodes.length > 1 && authType !== 'oauth_google' && (
                <div className="field">
                  <span className="field-label">IMAP 服务器节点</span>
                  <div
                    className="seg-wrap"
                    style={{ gridTemplateColumns: `repeat(${provider.imapNodes.length}, minmax(0, 1fr))` }}
                  >
                    {provider.imapNodes.map((node) => {
                      const active = imapHost.trim().toLowerCase() === node.host.toLowerCase();
                      return (
                        <button
                          key={node.host}
                          type="button"
                          className="seg-btn"
                          aria-pressed={active}
                          onClick={() => {
                            setImapHost(node.host);
                            setFormError('');
                          }}
                        >
                          <span className="truncate">{node.label}</span>
                        </button>
                      );
                    })}
                  </div>
                  <span className="field-hint" translate="no">
                    当前服务器: {imapHost.trim() || provider.imapNodes[0].host}:{imapPort} ({useTls ? 'SSL' : '明文'})
                  </span>
                </div>
              )}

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
                        onClick={() => {
                          if (m.id === authType) return;
                          googleImportSeqRef.current++;
                          if (authType === 'oauth_google' && m.id !== 'oauth_google') {
                            if (imapHost === 'gmail.googleapis.com' || imapHost === '') {
                              setImapHost(provider.domains[domainIdx]?.imapHost ?? provider.imapHost ?? '');
                            }
                            if (imapPort === 443) {
                              setImapPort(993);
                            }
                          }
                          setOAuthClientId(
                            editingAccount && editingAccount.authType === m.id
                              ? editingAccount.oauthClientId ?? ''
                              : ''
                          );
                          setOAuthClientSecret('');
                          setGoogleImportStatus('');
                          setFormError('');
                          setAuthType(m.id);
                        }}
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
                      {hasMatchingOAuthToken
                        ? '当前账号已完成 OAuth 授权, 如需更换账号可在保存后点击「重新授权」.'
                        : '点击下方「保存并立即授权」后将自动弹出一次性设备码, 点一下即可拉起系统浏览器登录.'}
                    </div>
                  </div>
                </div>
              )}

              {authType === 'oauth_google' && (
                <div className="field">
                  <div className="google-import-row">
                    <label htmlFor="acc-google-cid">Google 桌面应用凭据 (Gmail REST API)</label>
                    <input
                      ref={googleJsonInputRef}
                      type="file"
                      accept=".json,application/json"
                      style={{ display: 'none' }}
                      onChange={(e) => void handleGoogleJsonFile(e)}
                    />
                    <button
                      type="button"
                      id="acc-import-google-json"
                      className="btn btn-sm"
                      onClick={() => googleJsonInputRef.current?.click()}
                    >
                      <Upload size={13} aria-hidden="true" />
                      <span>导入 Google 凭据 JSON</span>
                    </button>
                  </div>
                  {googleImportStatus && <div className="google-import-ok">{googleImportStatus}</div>}
                  <div className="form-grid">
                    <input
                      ref={googleCidInputRef}
                      id="acc-google-cid"
                      type="text"
                      placeholder="Client ID (xxxx.apps.googleusercontent.com)"
                      value={oauthClientId}
                      onChange={(e) => setOAuthClientId(e.target.value)}
                    />
                    <input
                      id="acc-google-csec"
                      type="password"
                      placeholder={
                        editingAccount?.authType === 'oauth_google' && editingAccount?.hasOAuthClientSecret
                          ? 'Client Secret (已加密保存, 留空保持不变)'
                          : 'Client Secret (导入 JSON 自动填入)'
                      }
                      value={oauthClientSecret}
                      onChange={(e) => setOAuthClientSecret(e.target.value)}
                    />
                  </div>
                </div>
              )}

              {/* Custom provider direct IMAP host/port (hidden when using Gmail REST API) */}
              {provider.id === 'custom' && authType !== 'oauth_google' && (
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

              {/* Per-account OTP email mark-as-read policy (all providers) */}
              <div className="field">
                <span className="field-label">验证码邮件已读处理</span>
                <div className="seg-wrap" style={{ gridTemplateColumns: 'repeat(3, minmax(0, 1fr))' }}>
                  {MARK_READ_OPTIONS.map((opt) => (
                    <button
                      key={opt.id}
                      type="button"
                      className="seg-btn"
                      aria-pressed={markReadMode === opt.id}
                      onClick={() => setMarkReadMode(opt.id)}
                    >
                      <span className="truncate">{opt.label}</span>
                    </button>
                  ))}
                </div>
                <span className="field-hint">
                  {MARK_READ_OPTIONS.find((o) => o.id === markReadMode)?.hint}
                </span>
              </div>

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

              {/* Collapsible Advanced Settings (IMAP options only when not Gmail REST) */}
              {authType !== 'oauth_google' && (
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
              )}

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
        </CustomScrollArea>
      </div>
    </div>
  );
}
