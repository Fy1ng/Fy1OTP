import type { DesktopNotifyMode } from '../types';

export const NOTIFY_DURATION_MIN_SEC = 3;
export const NOTIFY_DURATION_MAX_SEC = 60;
export const NOTIFY_DURATION_DEFAULT_SEC = 12;

export interface NotifyModeOption {
  value: DesktopNotifyMode;
  label: string;
  badgeLabel: string;
  hint: string;
}

export const NOTIFY_MODE_OPTIONS: readonly NotifyModeOption[] = [
  {
    value: 'custom',
    label: '自绘制悬浮通知',
    badgeLabel: '自绘制悬浮通知',
    hint: '推荐 · 桌面右下角悬浮显示，不抢焦点，验证码仅存内存不落盘。',
  },
  {
    value: 'native',
    label: 'Windows 原生通知',
    badgeLabel: 'Windows 原生通知',
    hint: '通过系统通知中心提醒；为保证零落盘，通知正文隐藏明文，点击「复制」直接写入剪贴板并标已读。',
  },
  {
    value: 'off',
    label: '关闭通知',
    badgeLabel: '已关闭',
    hint: '已关闭桌面弹窗与提示音，仍可在主窗口或浏览器扩展中查看验证码。',
  },
];

export function getNotifyModeOptionsForPlatform(
  platform?: string,
  customToastSupported = true
): readonly NotifyModeOption[] {
  const os = (platform || '').toLowerCase();
  const nativeLabel =
    os === 'darwin' ? 'macOS 原生通知' : os === 'linux' ? '系统原生通知' : 'Windows 原生通知';
  const nativeOption: NotifyModeOption = {
    value: 'native',
    label: nativeLabel,
    badgeLabel: nativeLabel,
    hint: '通过系统通知中心提醒；为保证零落盘，通知正文隐藏明文，点击「复制」直接写入剪贴板并标已读。',
  };
  if (!customToastSupported) {
    return [nativeOption, NOTIFY_MODE_OPTIONS[2]];
  }
  return [NOTIFY_MODE_OPTIONS[0], nativeOption, NOTIFY_MODE_OPTIONS[2]];
}

export function getNotifyModeIndex(
  mode: DesktopNotifyMode,
  options: readonly NotifyModeOption[] = NOTIFY_MODE_OPTIONS
): number {
  const idx = options.findIndex((opt) => opt.value === mode);
  return idx >= 0 ? idx : 0;
}

export function getNotifyModeOption(
  mode: DesktopNotifyMode,
  options: readonly NotifyModeOption[] = NOTIFY_MODE_OPTIONS
): NotifyModeOption {
  return options[getNotifyModeIndex(mode, options)];
}

export function nextNotifyModeByKey(
  current: DesktopNotifyMode,
  key: string,
  options: readonly NotifyModeOption[] = NOTIFY_MODE_OPTIONS
): DesktopNotifyMode | null {
  const len = options.length;
  if (len === 0) return null;
  const idx = getNotifyModeIndex(current, options);
  switch (key) {
    case 'ArrowRight':
    case 'ArrowDown':
      return options[(idx + 1) % len].value;
    case 'ArrowLeft':
    case 'ArrowUp':
      return options[(idx - 1 + len) % len].value;
    case 'Home':
      return options[0].value;
    case 'End':
      return options[len - 1].value;
    default:
      return null;
  }
}

export function clampNotifyDurationSec(raw: number): number {
  if (!Number.isFinite(raw)) {
    return NOTIFY_DURATION_DEFAULT_SEC;
  }
  const rounded = Math.round(raw);
  if (rounded === 0) {
    return 0;
  }
  if (rounded < 0) {
    return NOTIFY_DURATION_DEFAULT_SEC;
  }
  if (rounded < NOTIFY_DURATION_MIN_SEC) {
    return NOTIFY_DURATION_MIN_SEC;
  }
  if (rounded > NOTIFY_DURATION_MAX_SEC) {
    return NOTIFY_DURATION_MAX_SEC;
  }
  return rounded;
}

export function durationSliderPercent(sec: number): number {
  const span = NOTIFY_DURATION_MAX_SEC - NOTIFY_DURATION_MIN_SEC;
  if (span <= 0 || !Number.isFinite(sec)) {
    return 0;
  }
  const clamped = Math.min(NOTIFY_DURATION_MAX_SEC, Math.max(NOTIFY_DURATION_MIN_SEC, Math.round(sec)));
  return ((clamped - NOTIFY_DURATION_MIN_SEC) / span) * 100;
}

export function formatNotifyDurationLabel(sec: number): string {
  const normalized = clampNotifyDurationSec(sec);
  return normalized === 0 ? '手动关闭' : `${normalized} 秒`;
}
