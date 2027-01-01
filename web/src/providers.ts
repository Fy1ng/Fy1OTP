import type { ProviderId } from './components/ProviderLogos';

export type AuthModeId = 'password' | 'oauth_microsoft' | 'oauth_google';

export interface ProviderDomain {
  suffix: string;
  imapHost: string;
  credentialUrl?: string;
  /** When true, selecting this domain entry allows entering a full custom-domain email (e.g. Aliyun Enterprise). */
  freeEmail?: boolean;
  emailPlaceholder?: string;
}

export interface ProviderAuthMode {
  id: AuthModeId;
  label: string;
}

export interface CredentialLinkInfo {
  label: string;
  url: string;
}

export interface ProviderImapNode {
  label: string;
  host: string;
}

export interface EmailProviderDef {
  id: ProviderId;
  name: string;
  subtitle: string;
  /** True for the 6 primary consumer providers shown directly on Step 1 front page. */
  primary?: boolean;
  domains: ProviderDomain[];
  /** Optional selectable regional IMAP endpoints for custom-domain enterprise providers. */
  imapNodes?: ProviderImapNode[];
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
    primary: true,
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
    tip: 'QQ 邮箱与 Foxmail 别名共用同一套 IMAP 服务, 请填入网页端生成的 16 位授权码 (非 QQ 密码). 若个别平台的验证码经常被误判进垃圾箱, 可在 QQ 邮箱中点一次「这不是垃圾邮件」.',
  },
  {
    id: '163',
    name: '网易邮箱',
    subtitle: '163 · 126 · yeah.net',
    primary: true,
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
    primary: true,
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
    primary: true,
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
    id: 'icloud',
    name: 'iCloud 邮箱',
    subtitle: 'icloud · me · mac.com',
    primary: true,
    domains: [
      { suffix: '@icloud.com', imapHost: 'imap.mail.me.com' },
      { suffix: '@me.com', imapHost: 'imap.mail.me.com' },
      { suffix: '@mac.com', imapHost: 'imap.mail.me.com' },
    ],
    authModes: [{ id: 'password', label: 'App 专用密码' }],
    passwordLabel: 'Apple App 专用密码',
    passwordPlaceholder: '在 Apple 账户 → 登录与安全 → App 专用密码生成',
    credentialLink: {
      label: '打开 Apple 账户安全页',
      url: 'https://account.apple.com',
    },
    sendImapId: false,
    showImapIdOption: false,
    tip: 'Apple ID 需先开启双重认证, 然后在 account.apple.com 生成 16 位 App 专用密码 (非 Apple ID 登录密码).',
  },
  {
    id: 'yahoo',
    name: 'Yahoo Mail',
    subtitle: '@yahoo.com · @ymail.com',
    primary: true,
    domains: [
      { suffix: '@yahoo.com', imapHost: 'imap.mail.yahoo.com' },
      { suffix: '@ymail.com', imapHost: 'imap.mail.yahoo.com' },
    ],
    authModes: [{ id: 'password', label: '应用专用密码' }],
    passwordLabel: 'Yahoo 应用专用密码',
    passwordPlaceholder: '在 Yahoo 账号安全设置中生成应用专用密码',
    credentialLink: {
      label: '打开 Yahoo 账号安全页',
      url: 'https://login.yahoo.com/account/security',
    },
    sendImapId: false,
    showImapIdOption: false,
    tip: 'Yahoo 强制要求使用应用专用密码登录 IMAP, 国内网络未填写独立代理时将自动优先感知系统代理.',
  },
  {
    id: 'm365_edu',
    name: 'Microsoft 365 教育版',
    subtitle: '高校 / 企业微软托管邮箱',
    domains: [],
    emailPlaceholder: '例如 student@university.edu.cn',
    imapHost: 'outlook.office365.com',
    authModes: [{ id: 'oauth_microsoft', label: '微软 OAuth2' }],
    sendImapId: false,
    showImapIdOption: false,
    tip: '适用于学校或组织采用 Microsoft 365 托管的邮箱, 使用内置默认应用 ID 走设备码授权.',
  },
  {
    id: 'aliyun',
    name: '阿里云邮箱',
    subtitle: '@aliyun.com · 企业邮箱',
    domains: [
      {
        suffix: '@aliyun.com',
        imapHost: 'imap.aliyun.com',
        credentialUrl: 'https://mail.aliyun.com',
      },
      {
        suffix: '企业自定义域名',
        imapHost: 'imap.qiye.aliyun.com',
        credentialUrl: 'https://qiye.aliyun.com',
        freeEmail: true,
        emailPlaceholder: '例如 name@yourcompany.com',
      },
    ],
    authModes: [{ id: 'password', label: '安全密码 / 邮箱密码' }],
    passwordLabel: '阿里云邮箱三方客户端密码',
    passwordPlaceholder: '若开启了三方客户端安全密码请填安全密码',
    credentialLink: {
      label: '打开阿里云邮箱网页版',
      url: 'https://mail.aliyun.com',
    },
    sendImapId: false,
    showImapIdOption: false,
    tip: '个人邮箱自动连接 imap.aliyun.com; 切换为「企业自定义域名」自动连接 imap.qiye.aliyun.com, 请确认网页版已开启 IMAP 服务.',
  },
  {
    id: 'exmail_qq',
    name: '腾讯企业邮',
    subtitle: '企业微信 / 腾讯企业域名邮箱',
    domains: [],
    emailPlaceholder: '例如 name@company.com',
    imapHost: 'imap.exmail.qq.com',
    authModes: [{ id: 'password', label: '客户端专用密码' }],
    passwordLabel: '腾讯企业邮客户端专用密码',
    passwordPlaceholder: '在设置 → 账户/微信绑定 → 客户端专用密码生成',
    credentialLink: {
      label: '打开腾讯企业邮网页版',
      url: 'https://exmail.qq.com',
    },
    sendImapId: false,
    showImapIdOption: false,
    tip: '使用腾讯企业邮 (企业微信邮箱) 统一 SSL 服务器 imap.exmail.qq.com, 开启安全登录后请填入客户端专用密码.',
  },
  {
    id: 'qiye_163',
    name: '网易企业邮箱',
    subtitle: '高校 / 企业网易托管域名邮箱',
    domains: [],
    imapNodes: [
      { label: '华东 / 杭州节点 (推荐)', host: 'imaphz.qiye.163.com' },
      { label: '华北节点', host: 'imap.qiye.163.com' },
    ],
    emailPlaceholder: '例如 name@whpu.edu.cn 或 name@company.com',
    imapHost: 'imaphz.qiye.163.com',
    authModes: [{ id: 'password', label: '客户端授权密码' }],
    passwordLabel: '网易企业邮箱客户端授权密码',
    passwordPlaceholder: '在设置 → 账号与安全 → 客户端设置中生成',
    credentialLink: {
      label: '前往获取客户端授权密码',
      url: 'https://mail.qiye.163.com/static/commonweb/authcode.html?p=qiye-authcode',
    },
    sendImapId: true,
    showImapIdOption: true,
    tip: '适用于企业或高校采用网易企业邮箱 (灵犀) 托管的域名邮箱, 默认推荐华东/杭州节点 (imaphz.qiye.163.com), 也可切换华北节点. 请先在网页端「设置 → 账号与安全 → 客户端设置」勾选「IMAP / SMTP 协议」并生成客户端授权密码.',
  },
  {
    id: 'feishu',
    name: '飞书邮箱',
    subtitle: '飞书托管企业域名邮箱',
    domains: [],
    emailPlaceholder: '例如 name@company.com',
    imapHost: 'imap.feishu.cn',
    authModes: [{ id: 'password', label: '三方客户端专用密码' }],
    passwordLabel: '飞书邮箱专用密码',
    passwordPlaceholder: '在飞书邮箱设置 → 三方邮箱客户端登录生成',
    credentialLink: {
      label: '打开飞书邮箱网页版',
      url: 'https://mail.feishu.cn',
    },
    sendImapId: false,
    showImapIdOption: false,
    tip: '需先由管理员允许三方客户端接入, 并在飞书邮箱设置中生成三方客户端专用密码.',
  },
  {
    id: 'sina',
    name: '新浪邮箱',
    subtitle: 'sina.com · sina.cn',
    domains: [
      { suffix: '@sina.com', imapHost: 'imap.sina.com' },
      { suffix: '@sina.cn', imapHost: 'imap.sina.com' },
      { suffix: '@vip.sina.com', imapHost: 'imap.vip.sina.com' },
    ],
    authModes: [{ id: 'password', label: '客户端授权码' }],
    passwordLabel: '新浪邮箱授权码',
    passwordPlaceholder: '在新浪邮箱网页版 → 设置 → 客户端 pop/imap 开启获取',
    credentialLink: {
      label: '打开新浪邮箱网页版',
      url: 'https://mail.sina.com.cn',
    },
    sendImapId: false,
    showImapIdOption: false,
    tip: '请先在新浪邮箱网页端开启 IMAP4 服务并获取授权码, 免费版与 VIP 版已自动匹配对应主机.',
  },
  {
    id: 'carrier',
    name: '139 / 189 邮箱',
    subtitle: '中国移动 139 · 电信 189',
    domains: [
      { suffix: '@139.com', imapHost: 'imap.139.com', credentialUrl: 'https://mail.10086.cn' },
      { suffix: '@189.cn', imapHost: 'imap.189.cn', credentialUrl: 'https://webmail30.189.cn' },
    ],
    authModes: [{ id: 'password', label: '客户端授权码 / 密码' }],
    passwordLabel: '客户端授权码 / 专用密码',
    passwordPlaceholder: '在网页版邮箱设置开启 IMAP 并获取授权码',
    credentialLink: {
      label: '打开运营商邮箱网页版',
      url: 'https://mail.10086.cn',
    },
    sendImapId: false,
    showImapIdOption: false,
    tip: '切换 @139.com 与 @189.cn 会自动联动中国移动 / 中国电信官方 SSL IMAP 服务器.',
  },
  {
    id: 'custom',
    name: '高校 / 自建邮箱',
    subtitle: '任意高校或自定义域名 IMAP',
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

export const PRIMARY_EMAIL_PROVIDERS: EmailProviderDef[] = EMAIL_PROVIDERS.filter((p) => p.primary);
export const MORE_EMAIL_PROVIDERS: EmailProviderDef[] = EMAIL_PROVIDERS.filter((p) => !p.primary);

const PROVIDER_ID_ALIASES: Readonly<Record<string, ProviderId>> = {
  '126': '163',
  yeah: '163',
  '139': 'carrier',
  '189': 'carrier',
  tencent_exmail: 'exmail_qq',
  qiye163: 'qiye_163',
  netease_qiye: 'qiye_163',
  '163_qiye': 'qiye_163',
  netease_exmail: 'qiye_163',
};

export function resolveCanonicalProviderId(id?: string): ProviderId {
  const key = (id ?? '').trim().toLowerCase();
  const mapped = PROVIDER_ID_ALIASES[key] ?? key;
  const hit = EMAIL_PROVIDERS.find((p) => p.id === mapped);
  return hit ? hit.id : 'custom';
}

export function getProviderById(id?: string): EmailProviderDef {
  const canonical = resolveCanonicalProviderId(id);
  return EMAIL_PROVIDERS.find((p) => p.id === canonical) ?? EMAIL_PROVIDERS[EMAIL_PROVIDERS.length - 1];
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
    const idx = provider.domains.findIndex((d) => !d.freeEmail && d.suffix.toLowerCase() === dom);
    if (idx >= 0) {
      return { localPart: local, domainIdx: idx, matched: true };
    }
    const freeIdx = provider.domains.findIndex((d) => d.freeEmail);
    if (freeIdx >= 0) {
      const isPrefixOfFixedSuffix = provider.domains.some(
        (d) => !d.freeEmail && d.suffix.toLowerCase().startsWith(dom)
      );
      const hasCompletedCustomDomain =
        dom.length > 3 && dom.includes('.') && !dom.endsWith('.') && !dom.startsWith('@.');
      if (!isPrefixOfFixedSuffix && hasCompletedCustomDomain) {
        return { localPart: trimmed, domainIdx: freeIdx, matched: true };
      }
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
  const activeDomain = provider.domains[domainIdx];
  if (freeEmailMode || provider.domains.length === 0 || activeDomain?.freeEmail) return raw;
  if (raw.includes('@')) return raw;
  const suffix = activeDomain?.suffix ?? provider.domains[0].suffix;
  return raw + suffix;
}
