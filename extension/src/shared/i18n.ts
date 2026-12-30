import enMessages from '../../_locales/en/messages.json';
import zhCnMessages from '../../_locales/zh_CN/messages.json';

export type ExtensionLanguage = 'auto' | 'zh_CN' | 'en';
export type ResolvedLocale = 'zh_CN' | 'en';
export type MessageKey = keyof typeof enMessages;

interface MessageEntry {
  message: string;
}

const CATALOGS: Record<ResolvedLocale, Record<string, MessageEntry>> = {
  en: enMessages,
  zh_CN: zhCnMessages,
};

let activeLanguagePref: ExtensionLanguage = 'auto';

export function normalizeLanguagePref(raw: unknown): ExtensionLanguage {
  if (raw === 'zh_CN' || raw === 'en' || raw === 'auto') {
    return raw;
  }
  return 'auto';
}

export function detectBrowserLocale(explicitTag?: string): ResolvedLocale {
  let raw = (explicitTag || '').trim();
  if (!raw) {
    try {
      if (typeof chrome !== 'undefined' && typeof chrome.i18n?.getUILanguage === 'function') {
        raw = chrome.i18n.getUILanguage() || '';
      }
    } catch {
      // Ignore outside browser extension contexts
    }
  }
  if (!raw && typeof navigator !== 'undefined' && typeof navigator.language === 'string') {
    raw = navigator.language;
  }
  return /^zh(?:$|[-_])/i.test(raw) ? 'zh_CN' : 'en';
}

export function resolveLocale(pref: ExtensionLanguage = activeLanguagePref, browserTag?: string): ResolvedLocale {
  if (pref === 'zh_CN' || pref === 'en') {
    return pref;
  }
  return detectBrowserLocale(browserTag);
}

export function setActiveLanguage(pref: ExtensionLanguage): ResolvedLocale {
  activeLanguagePref = normalizeLanguagePref(pref);
  return resolveLocale(activeLanguagePref);
}

export function getActiveLanguage(): ExtensionLanguage {
  return activeLanguagePref;
}

export function getResolvedLocale(): ResolvedLocale {
  return resolveLocale(activeLanguagePref);
}

export function formatMessageTemplate(
  template: string,
  substitutions?: string | number | ReadonlyArray<string | number>
): string {
  const subs =
    substitutions === undefined
      ? []
      : Array.isArray(substitutions)
        ? substitutions.map((v) => String(v))
        : [String(substitutions)];

  return template.replace(/\$(\$|([1-9]))/g, (_match, token: string, digit?: string) => {
    if (token === '$') return '$';
    const idx = Number(digit) - 1;
    return idx >= 0 && idx < subs.length ? subs[idx] : '';
  });
}

export function t(
  key: MessageKey,
  substitutions?: string | number | ReadonlyArray<string | number>,
  overrideLocale?: ResolvedLocale
): string {
  const locale = overrideLocale ?? resolveLocale(activeLanguagePref);
  const template = CATALOGS[locale]?.[key]?.message ?? CATALOGS.en[key]?.message ?? key;
  return formatMessageTemplate(template, substitutions);
}

export function formatLocaleListSeparator(overrideLocale?: ResolvedLocale): string {
  const locale = overrideLocale ?? resolveLocale(activeLanguagePref);
  return locale === 'zh_CN' ? '、' : ', ';
}

export function applyStaticI18n(root: Document | ParentNode = document): void {
  const locale = resolveLocale(activeLanguagePref);
  const doc =
    'documentElement' in root && root.documentElement
      ? (root as Document)
      : root.ownerDocument;
  if (doc?.documentElement) {
    doc.documentElement.lang = locale === 'zh_CN' ? 'zh-CN' : 'en';
  }

  root.querySelectorAll<HTMLElement>('[data-i18n]').forEach((el) => {
    const key = el.getAttribute('data-i18n') as MessageKey | null;
    if (key) {
      el.textContent = t(key, undefined, locale);
    }
  });

  root.querySelectorAll<HTMLElement>('[data-i18n-placeholder]').forEach((el) => {
    const key = el.getAttribute('data-i18n-placeholder') as MessageKey | null;
    if (key && ('placeholder' in el)) {
      (el as HTMLInputElement | HTMLTextAreaElement).placeholder = t(key, undefined, locale);
    }
  });

  root.querySelectorAll<HTMLElement>('[data-i18n-title]').forEach((el) => {
    const key = el.getAttribute('data-i18n-title') as MessageKey | null;
    if (key) {
      el.title = t(key, undefined, locale);
    }
  });

  root.querySelectorAll<HTMLElement>('[data-i18n-aria-label]').forEach((el) => {
    const key = el.getAttribute('data-i18n-aria-label') as MessageKey | null;
    if (key) {
      el.setAttribute('aria-label', t(key, undefined, locale));
    }
  });
}
