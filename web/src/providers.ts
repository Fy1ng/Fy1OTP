import type { ProviderId } from './components/ProviderLogos';

export type AuthModeId = 'password' | 'oauth_microsoft' | 'oauth_google';

export interface ProviderDomain {
  suffix: string;
  imapHost: string;
  credentialUrl?: string;
}

export interface ProviderAuthMode {
  id: AuthModeId;
  label: string;
}

export interface CredentialLinkInfo {
  label: string;
  url: string;
}

export interface EmailProviderDef {
  id: ProviderId;
  name: string;
  subtitle: string;
  domains: ProviderDomain[];
  emailPlaceholder?: string;
  imapHost?: string;
  authModes: ProviderAuthMode[];
  passwordLabel?: string;
  passwordPlaceholder?: string;
  credentialLink?: CredentialLinkInfo;
  sendImapId: boolean;
  showImapIdOption: boolean;
  tip: string;
}

export const EMAIL_PROVIDERS: EmailProviderDef[] = [
  {
    id: 'qq',
    name: 'QQ 邮箱',
    subtitle: '@qq.com · @foxmail.com',
    domains: [
      { suffix: '@qq.com', imapHost: 'imap.qq.com' },
      { suffix: '@foxmail.com', imapHost: 'imap.qq.com' },
      { suffix: '@vip.qq.com', imapHost: 'imap.qq.com' },
    ],
    authModes: [{ id: 'password', label: '客户端授权码' }],
    passwordLabel: 'QQ 邮箱 16 位授权码',
    passwordPlaceholder: '在 QQ 邮箱网页版 → 设置 → 账户中生成',
    credentialLink: {
      label: '打开 QQ 邮箱网页版',
      url: 'https://mail.qq.com',
    },
    sendImapId: false,
    showImapIdOption: false,
    tip: 'QQ 邮箱与 Foxmail 别名共用同一套 IMAP 服务, 请填入网页端生成的 16 位授权码 (非 QQ 密码).',
  },
  {
    id: '163',
    name: '网易邮箱',
    subtitle: '163 · 126 · yeah.net',
    domains: [
      { suffix: '@163.com', imapHost: 'imap.163.com', credentialUrl: 'https://mail.163.com' },
      { suffix: '@126.com', imapHost: 'imap.126.com', credentialUrl: 'https://mail.126.com' },
      { suffix: '@yeah.net', imapHost: 'imap.yeah.net', credentialUrl: 'https://mail.yeah.net' },
    ],
    authModes: [{ id: 'password', label: '客户端授权码' }],
    passwordLabel: '网易邮箱客户端授权码',
    passwordPlaceholder: '在网易邮箱网页版开启 IMAP/SMTP 后获取',
    credentialLink: {
      label: '打开网易邮箱网页版',
      url: 'https://mail.163.com',
    },
    sendImapId: true,
    showImapIdOption: true,
    tip: '切换后缀会自动联动对应的网易 IMAP 服务器, 并默认开启 IMAP ID 兼容, 避免 Unsafe Login 拦截.',
  },
  {
    id: 'gmail',
    name: 'Gmail',
    subtitle: '@gmail.com',
    domains: [{ suffix: '@gmail.com', imapHost: 'imap.gmail.com' }],
    authModes: [
      { id: 'password', label: '应用专用密码 (推荐)' },
      { id: 'oauth_google', label: 'Google OAuth2' },
    ],
    passwordLabel: 'Google 16 位应用专用密码',
    passwordPlaceholder: '粘贴 16 位应用专用密码 (含空格会自动清理)',
    credentialLink: {
      label: '前往获取应用专用密码',
      url: 'https://myaccount.google.com/apppasswords',
    },
    sendImapId: false,
    showImapIdOption: false,
    tip: '需先开启 Google 两步验证; Google 近年隐藏了设置页入口, 可直接点下方按钮跳转或复制链接到登录了 Gmail 的浏览器打开.',
  },
  {
    id: 'outlook',
    name: 'Outlook 个人版',
    subtitle: 'outlook · hotmail · live',
    domains: [
      { suffix: '@outlook.com', imapHost: 'outlook.office365.com' },
      { suffix: '@hotmail.com', imapHost: 'outlook.office365.com' },
      { suffix: '@live.com', imapHost: 'outlook.office365.com' },
      { suffix: '@msn.com', imapHost: 'outlook.office365.com' },
    ],
    authModes: [{ id: 'oauth_microsoft', label: '微软 OAuth2' }],
    sendImapId: false,
    showImapIdOption: false,
    tip: '微软个人邮箱仅支持现代 OAuth2 登录, 已内置默认应用 ID, 填完前缀直接一键授权即可.',
  },
  {
    id: 'm365_edu',
    name: 'Microsoft 365 教育版',
    subtitle: '高校微软托管邮箱',
    domains: [],
    emailPlaceholder: '例如 student@university.edu.cn',
    imapHost: 'outlook.office365.com',
    authModes: [{ id: 'oauth_microsoft', label: '微软 OAuth2' }],
    sendImapId: false,
    showImapIdOption: false,
    tip: '适用于学校采用 Microsoft 365 托管的教育邮箱, 使用内置默认应用 ID 走设备码授权.',
  },
  {
    id: 'custom',
    name: '高校 / 自建邮箱',
    subtitle: '任意高校邮局或自定义域名',
    domains: [],
    emailPlaceholder: '例如 student@whpu.edu.cn',
    imapHost: '',
    authModes: [
      { id: 'password', label: '密码 / 授权码' },
      { id: 'oauth_microsoft', label: '微软 OAuth2' },
      { id: 'oauth_google', label: 'Google OAuth2' },
    ],
    passwordLabel: '邮箱密码 / 客户端授权码',
    passwordPlaceholder: '输入学校邮箱密码或专用客户端密码',
    sendImapId: false,
    showImapIdOption: true,
    tip: '支持任意标准 IMAP 邮箱 (自动兼容 GBK/GB18030 中文编码与老旧高校服务器轮询降级).',
  },
];

export function getProviderById(id?: string): EmailProviderDef {
  return EMAIL_PROVIDERS.find((p) => p.id === id) ?? EMAIL_PROVIDERS[EMAIL_PROVIDERS.length - 1];
}

export function splitEmailForProvider(
  email: string,
  provider: EmailProviderDef
): { localPart: string; domainIdx: number; matched: boolean } {
  const trimmed = email.trim();
  if (provider.domains.length === 0) {
    return { localPart: trimmed, domainIdx: 0, matched: false };
  }
  const atIdx = trimmed.indexOf('@');
  if (atIdx > 0) {
    const local = trimmed.slice(0, atIdx);
    const dom = trimmed.slice(atIdx).toLowerCase();
    const idx = provider.domains.findIndex((d) => d.suffix.toLowerCase() === dom);
    if (idx >= 0) {
      return { localPart: local, domainIdx: idx, matched: true };
    }
  }
  return { localPart: trimmed, domainIdx: 0, matched: false };
}

export function assembleEmail(
  localInput: string,
  provider: EmailProviderDef,
  domainIdx: number,
  freeEmailMode = false
): string {
  const raw = localInput.trim();
  if (!raw) return '';
  if (freeEmailMode || provider.domains.length === 0) return raw;
  if (raw.includes('@')) return raw;
  const suffix = provider.domains[domainIdx]?.suffix ?? provider.domains[0].suffix;
  return raw + suffix;
}
