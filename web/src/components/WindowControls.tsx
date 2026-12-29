interface WindowControlsProps {
  maximized: boolean;
  onMinimize: () => void;
  onToggleMaximize: () => void;
  onClose: () => void;
}

/**
 * Windows 11 Fluent-proportioned custom caption controls (46px wide, 1px vector glyphs).
 * Emits `data-nc-region` markers so Wails v3.2.0 routes native HTMINBUTTON / HTMAXBUTTON / HTCLOSE
 * (enabling Win11 hover Snap Layout flyouts on Maximize while forwarding clicks to React handlers).
 */
export function WindowControls({
  maximized,
  onMinimize,
  onToggleMaximize,
  onClose,
}: WindowControlsProps) {
  return (
    <div className="win-controls" role="group" aria-label="窗口控制">
      <button
        type="button"
        className="win-btn win-btn-min"
        data-nc-region="minimize"
        aria-label="最小化"
        title="最小化"
        onClick={onMinimize}
      >
        <svg width="10" height="10" viewBox="0 0 10 10" fill="none" aria-hidden="true">
          <path d="M1 5.5H9" stroke="currentColor" strokeWidth="1.15" strokeLinecap="round" />
        </svg>
      </button>

      <button
        type="button"
        className="win-btn win-btn-max"
        data-nc-region="maximize"
        aria-label={maximized ? '向下还原' : '最大化'}
        title={maximized ? '向下还原' : '最大化'}
        onClick={onToggleMaximize}
      >
        {maximized ? (
          <svg width="10" height="10" viewBox="0 0 10 10" fill="none" aria-hidden="true">
            <rect x="1.2" y="2.8" width="6" height="6" rx="0.9" stroke="currentColor" strokeWidth="1.1" />
            <path
              d="M3.2 2.8V2.1C3.2 1.6 3.6 1.2 4.1 1.2H7.9C8.4 1.2 8.8 1.6 8.8 2.1V5.9C8.8 6.4 8.4 6.8 7.9 6.8H7.2"
              stroke="currentColor"
              strokeWidth="1.1"
              strokeLinecap="round"
            />
          </svg>
        ) : (
          <svg width="10" height="10" viewBox="0 0 10 10" fill="none" aria-hidden="true">
            <rect x="1.2" y="1.2" width="7.6" height="7.6" rx="1" stroke="currentColor" strokeWidth="1.1" />
          </svg>
        )}
      </button>

      <button
        type="button"
        className="win-btn win-btn-close"
        data-nc-region="close"
        aria-label="关闭窗口 (最小化到托盘)"
        title="关闭 (收起到系统托盘)"
        onClick={onClose}
      >
        <svg width="10" height="10" viewBox="0 0 10 10" fill="none" aria-hidden="true">
          <path
            d="M1.6 1.6L8.4 8.4M8.4 1.6L1.6 8.4"
            stroke="currentColor"
            strokeWidth="1.2"
            strokeLinecap="round"
          />
        </svg>
      </button>
    </div>
  );
}
