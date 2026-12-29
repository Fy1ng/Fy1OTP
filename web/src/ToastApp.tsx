import { useEffect, useState } from 'react';
import { Check, Copy, X } from 'lucide-react';
import { BrandLogo } from './components/BrandLogo';

export interface DesktopToastPayload {
  version: number;
  id: string;
  code: string;
  issuer: string;
  channel: 'sms' | 'email' | string;
  sourceLabel: string;
  expiresAt: string;
  durationSec: number;
  isTest?: boolean;
}

export interface DesktopToastFeedback {
  version: number;
  status: 'ok' | 'error';
  text: string;
}

declare global {
  interface Window {
    _wails?: {
      invoke?: (msg: string) => void;
    };
    chrome?: {
      webview?: {
        postMessage?: (msg: string) => void;
      };
    };
    __fy1otpToastShow?: (payload: DesktopToastPayload) => void;
    __fy1otpToastClear?: () => void;
    __fy1otpToastFeedback?: (fb: DesktopToastFeedback) => void;
  }
}

function sendToastIPC(message: string): boolean {
  try {
    if (typeof window._wails?.invoke === 'function') {
      window._wails.invoke(message);
      return true;
    }
    if (typeof window.chrome?.webview?.postMessage === 'function') {
      window.chrome.webview.postMessage(message);
      return true;
    }
  } catch {
    // ignore outside Wails host
  }
  return false;
}

function formatCodeSpaced(code: string): string {
  const clean = code.trim();
  if (/^\d{6}$/.test(clean)) {
    return `${clean.slice(0, 3)} ${clean.slice(3)}`;
  }
  return clean;
}

function formatRemaining(expiresAtISO: string, nowMs: number): string {
  const expMs = Date.parse(expiresAtISO);
  if (!Number.isFinite(expMs)) return '';
  const diffSec = Math.max(0, Math.floor((expMs - nowMs) / 1000));
  const m = Math.floor(diffSec / 60);
  const s = diffSec % 60;
  return `剩余 ${String(m).padStart(2, '0')}:${String(s).padStart(2, '0')}`;
}

export function ToastApp() {
  const [payload, setPayload] = useState<DesktopToastPayload | null>(null);
  const [feedback, setFeedback] = useState<DesktopToastFeedback | null>(null);
  const [nowMs, setNowMs] = useState(() => Date.now());

  useEffect(() => {
    document.documentElement.classList.add('is-desktop-toast');
    window.__fy1otpToastShow = (next) => {
      setPayload(next);
      setFeedback(null);
      setNowMs(Date.now());
    };
    window.__fy1otpToastClear = () => {
      setPayload(null);
      setFeedback(null);
    };
    window.__fy1otpToastFeedback = (fb) => {
      setFeedback((cur) => {
        if (!fb) return cur;
        return fb;
      });
    };

    let readySent = false;
    let attempts = 0;
    let retryTimer: number | null = null;
    const announceReady = () => {
      if (readySent) return;
      // Signal Wails v3 runtime readiness first so ExecJS queue flushes immediately, then request active toast state.
      if (sendToastIPC('wails:runtime:ready')) {
        sendToastIPC('fy1otp:toast:ready');
        readySent = true;
        return;
      }
      if (++attempts < 200) {
        retryTimer = window.setTimeout(announceReady, 25);
      }
    };
    announceReady();

    return () => {
      if (retryTimer !== null) {
        window.clearTimeout(retryTimer);
      }
      document.documentElement.classList.remove('is-desktop-toast');
      delete window.__fy1otpToastShow;
      delete window.__fy1otpToastClear;
      delete window.__fy1otpToastFeedback;
    };
  }, []);

  useEffect(() => {
    if (!payload) return;
    const id = window.setInterval(() => setNowMs(Date.now()), 1000);
    return () => window.clearInterval(id);
  }, [payload]);

  const sendAction = (action: 'copy' | 'read' | 'close' | 'hover-enter' | 'hover-leave') => {
    if (!payload) return;
    sendToastIPC(
      'fy1otp:toast:action:' +
        JSON.stringify({
          action,
          version: payload.version,
          id: payload.id,
        })
    );
  };

  if (!payload) {
    return <div className="desktop-toast-shell empty" />;
  }

  const channelLabel = payload.channel === 'sms' ? '短信' : '邮箱';
  const issuerText = payload.issuer?.trim() || `${channelLabel}验证码`;
  const activeFeedback = feedback && feedback.version === payload.version ? feedback : null;
  const remainingText = formatRemaining(payload.expiresAt, nowMs);

  return (
    <div
      className="desktop-toast-shell"
      role="status"
      aria-live="polite"
      onMouseEnter={() => sendAction('hover-enter')}
      onMouseLeave={() => sendAction('hover-leave')}
    >
      <div className="desktop-toast-card">
        <div className="desktop-toast-head">
          <div className="desktop-toast-brand">
            <BrandLogo size={20} />
            <span className="desktop-toast-issuer" title={issuerText}>
              {issuerText}
            </span>
            <span className={`desktop-toast-tag ${payload.channel === 'sms' ? 'sms' : 'email'}`}>
              {channelLabel}
            </span>
            {payload.isTest && <span className="desktop-toast-tag test">预览</span>}
          </div>
          <button
            type="button"
            className="desktop-toast-close"
            aria-label="关闭通知"
            title="关闭"
            onClick={() => sendAction('close')}
          >
            <X size={14} aria-hidden="true" />
          </button>
        </div>

        <div className="desktop-toast-body">
          <div className="desktop-toast-code" translate="no">
            {formatCodeSpaced(payload.code)}
          </div>
          <div className="desktop-toast-meta">
            {remainingText && <span className="desktop-toast-ttl">{remainingText}</span>}
            {payload.sourceLabel && (
              <span className="desktop-toast-source" title={payload.sourceLabel}>
                {payload.sourceLabel}
              </span>
            )}
          </div>
        </div>

        <div className="desktop-toast-actions">
          <button
            type="button"
            className={`desktop-toast-btn-primary ${activeFeedback?.status === 'ok' ? 'is-ok' : ''} ${activeFeedback?.status === 'error' ? 'is-err' : ''}`}
            onClick={() => sendAction('copy')}
          >
            {activeFeedback?.status === 'ok' ? (
              <Check size={14} aria-hidden="true" />
            ) : (
              <Copy size={14} aria-hidden="true" />
            )}
            <span>{activeFeedback ? activeFeedback.text : '复制并标已读'}</span>
          </button>
          <button
            type="button"
            className="desktop-toast-btn-secondary"
            onClick={() => sendAction('read')}
          >
            已读
          </button>
        </div>
      </div>
    </div>
  );
}
