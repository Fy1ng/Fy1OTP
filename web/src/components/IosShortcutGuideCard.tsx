import { useEffect, useRef, useState } from 'react';
import { Check, ChevronDown, Copy } from 'lucide-react';
import { buildIosShortcutConfig, type IosShortcutServerInfo } from './iosShortcutUtils';

interface IosShortcutGuideCardProps {
  info: IosShortcutServerInfo | null;
  authEnabled: boolean;
  canQuickEnableLan: boolean;
  enableLanBusy: boolean;
  onQuickEnableLan: () => void;
  onCopyError: (msg: string) => void;
}

export function IosShortcutGuideCard({
  info,
  authEnabled,
  canQuickEnableLan,
  enableLanBusy,
  onQuickEnableLan,
  onCopyError,
}: IosShortcutGuideCardProps) {
  const config = buildIosShortcutConfig(info, authEnabled);
  const [urlCopied, setUrlCopied] = useState(false);
  const [jsonCopied, setJsonCopied] = useState(false);
  const [authCopied, setAuthCopied] = useState(false);

  const urlTimerRef = useRef<number | null>(null);
  const jsonTimerRef = useRef<number | null>(null);
  const authTimerRef = useRef<number | null>(null);

  useEffect(() => {
    return () => {
      if (urlTimerRef.current !== null) window.clearTimeout(urlTimerRef.current);
      if (jsonTimerRef.current !== null) window.clearTimeout(jsonTimerRef.current);
      if (authTimerRef.current !== null) window.clearTimeout(authTimerRef.current);
    };
  }, []);

  async function copyWithFeedback(
    text: string,
    setFlag: (v: boolean) => void,
    timerRef: React.MutableRefObject<number | null>,
    fallbackHint: string
  ) {
    try {
      await navigator.clipboard.writeText(text);
      setFlag(true);
      if (timerRef.current !== null) {
        window.clearTimeout(timerRef.current);
      }
      timerRef.current = window.setTimeout(() => {
        setFlag(false);
        timerRef.current = null;
      }, 1800);
    } catch {
      onCopyError(fallbackHint);
    }
  }

  return (
    <details className="card advanced-card ios-shortcut-card">
      <summary className="advanced-summary">
        <div className="advanced-summary-copy">
          <div className="ios-shortcut-title-row">
            <span className="card-title">iPhone 快捷指令接入</span>
            <span className="pill neutral">无需安装 App</span>
          </div>
          <span className="field-hint">
            使用 iOS 系统「快捷指令」自动化, 收到短信验证码后自动静默推送到本机 (纯本地局域网 / Tailscale)
          </span>
        </div>
        <ChevronDown size={16} className="advanced-chevron" aria-hidden="true" />
      </summary>

      <div className="advanced-body ios-shortcut-body">
        {!config.ready && (
          <div className="banner info ios-shortcut-lan-banner">
            <span>
              当前服务仅监听本机回环地址, iPhone 无法直接连入; 请先开启局域网接入以获取实际局域网地址.
            </span>
            {canQuickEnableLan && (
              <button
                type="button"
                className="btn btn-primary btn-sm"
                disabled={enableLanBusy}
                onClick={onQuickEnableLan}
              >
                {enableLanBusy ? '开启中…' : '一键开启局域网接入'}
              </button>
            )}
          </div>
        )}

        <div className="ios-shortcut-snippets">
          <div className="webhook-endpoint-row">
            <span className="webhook-method" translate="no">
              POST
            </span>
            <code className="webhook-url mono" translate="no">
              {config.endpoint}
            </code>
            <button
              type="button"
              className="btn btn-sm"
              disabled={!config.ready}
              title={config.ready ? '复制接口地址' : '开启局域网接入后可复制实际地址'}
              onClick={() =>
                void copyWithFeedback(
                  config.endpoint,
                  setUrlCopied,
                  urlTimerRef,
                  '复制失败, 请手动选中接入地址复制.'
                )
              }
            >
              {urlCopied ? (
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
              {config.jsonTemplate}
            </code>
            <button
              type="button"
              className="btn btn-sm"
              onClick={() =>
                void copyWithFeedback(
                  config.jsonTemplate,
                  setJsonCopied,
                  jsonTimerRef,
                  '复制失败, 请手动选中 JSON 模板复制.'
                )
              }
            >
              {jsonCopied ? (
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

          {config.authEnabled ? (
            <div className="webhook-payload-row">
              <span className="webhook-payload-label">鉴权请求头</span>
              <code className="webhook-payload-code mono" translate="no">
                {config.authHeaderName}: {config.authHeaderExample}
              </code>
              <button
                type="button"
                className="btn btn-sm"
                onClick={() =>
                  void copyWithFeedback(
                    config.authHeaderName,
                    setAuthCopied,
                    authTimerRef,
                    '复制失败, 请手动填写 Authorization 请求头.'
                  )
                }
              >
                {authCopied ? (
                  <>
                    <Check size={13} aria-hidden="true" />
                    <span>已复制</span>
                  </>
                ) : (
                  <>
                    <Copy size={13} aria-hidden="true" />
                    <span>复制头部名</span>
                  </>
                )}
              </button>
            </div>
          ) : (
            <span className="field-hint">
              当前为局域网免鉴权模式, 无需配置请求头; 若后续开启访问密钥, 请在「头部」添加{' '}
              <code className="mono" translate="no">
                Authorization: Bearer &lt;密钥&gt;
              </code>
              .
            </span>
          )}
        </div>

        <ol className="ios-shortcut-steps">
          <li className="ios-shortcut-step">
            <span className="ios-shortcut-num tabular" aria-hidden="true">
              1
            </span>
            <span className="ios-shortcut-step-text">
              打开 iPhone 自带「快捷指令」App, 切换到底部「自动化」, 点右上角「+」新建个人自动化并选择「信息」.
            </span>
          </li>
          <li className="ios-shortcut-step">
            <span className="ios-shortcut-num tabular" aria-hidden="true">
              2
            </span>
            <span className="ios-shortcut-step-text">
              在「信息包含」填入 <strong>验证码</strong>, 触发方式选「立即运行」(可关闭「运行时通知」).
            </span>
          </li>
          <li className="ios-shortcut-step">
            <span className="ios-shortcut-num tabular" aria-hidden="true">
              3
            </span>
            <span className="ios-shortcut-step-text">
              点「下一步 → 新建空白自动化」, 搜索添加「获取 URL 内容」并粘贴上方接入地址; 展开详情, 将方法改为{' '}
              <code className="mono" translate="no">POST</code>, 请求体选 <code className="mono" translate="no">JSON</code>.
            </span>
          </li>
          <li className="ios-shortcut-step">
            <span className="ios-shortcut-num tabular" aria-hidden="true">
              4
            </span>
            <span className="ios-shortcut-step-text">
              在 JSON 字段添加 <code className="mono" translate="no">body</code> = 快捷指令输入 (短信内容), 可选添加{' '}
              <code className="mono" translate="no">sender</code> = 发件人 与{' '}
              <code className="mono" translate="no">deviceName</code> = <code className="mono" translate="no">iPhone</code>.
              如需同步英文短信, 按相同步骤再建一条包含 <code className="mono" translate="no">code</code> 或{' '}
              <code className="mono" translate="no">OTP</code> 的自动化即可.
            </span>
          </li>
        </ol>

        <span className="field-hint">
          提示: iPhone 与本机需处于同一 Wi-Fi 局域网或同一 Tailscale 组网下; 若本机开启了 Windows 防火墙拦截, 请先在上方一键放行.
        </span>
      </div>
    </details>
  );
}
