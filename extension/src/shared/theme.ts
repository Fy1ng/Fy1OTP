import type { ThemeMode } from './types';

const THEME_CACHE_KEY = 'fy1otp_ext_theme_v1';

export function sanitizeThemeMode(raw: unknown): ThemeMode {
  if (raw === 'light' || raw === 'dark' || raw === 'system') return raw;
  return 'system';
}

export function resolveEffectiveTheme(mode: ThemeMode): 'light' | 'dark' {
  if (mode === 'light' || mode === 'dark') return mode;
  if (typeof window !== 'undefined' && window.matchMedia?.('(prefers-color-scheme: dark)').matches) {
    return 'dark';
  }
  return 'light';
}

export function applyExtensionTheme(mode: ThemeMode): 'light' | 'dark' {
  const clean = sanitizeThemeMode(mode);
  try {
    localStorage.setItem(THEME_CACHE_KEY, clean);
  } catch {
    // ignore storage errors
  }
  const resolved = resolveEffectiveTheme(clean);
  if (typeof document !== 'undefined') {
    document.documentElement.dataset.theme = resolved;
    document.documentElement.style.colorScheme = resolved;
  }
  return resolved;
}

export function bootCachedExtensionTheme(): ThemeMode {
  let cached: ThemeMode = 'system';
  try {
    cached = sanitizeThemeMode(localStorage.getItem(THEME_CACHE_KEY));
  } catch {
    // ignore
  }
  applyExtensionTheme(cached);
  return cached;
}

export function watchSystemThemeChange(getMode: () => ThemeMode): () => void {
  if (typeof window === 'undefined' || !window.matchMedia) return () => {};
  const mq = window.matchMedia('(prefers-color-scheme: dark)');
  const onChange = () => {
    if (getMode() === 'system') {
      applyExtensionTheme('system');
    }
  };
  mq.addEventListener('change', onChange);
  return () => mq.removeEventListener('change', onChange);
}

export function nextThemeMode(cur: ThemeMode): ThemeMode {
  return cur === 'system' ? 'light' : cur === 'light' ? 'dark' : 'system';
}

export function themeModeLabel(mode: ThemeMode): string {
  return mode === 'system' ? '跟随系统' : mode === 'light' ? '浅色' : '深色';
}
