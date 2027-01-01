export type AccountSortMode = 'custom' | 'created_desc' | 'created_asc' | 'platform';

export interface AccountSortableItem {
  id: string;
  name: string;
  provider: string;
  email: string;
  proxyUrl?: string;
  createdAt?: number;
}

export interface PlatformBucket {
  id: string;
  label: string;
  count: number;
}

export const PROVIDER_ORDER: readonly string[] = [
  'qq',
  '163',
  'gmail',
  'outlook',
  'icloud',
  'yahoo',
  'm365_edu',
  'aliyun',
  'exmail_qq',
  'qiye_163',
  'feishu',
  'sina',
  'carrier',
  'custom',
];

export const PROVIDER_LABELS: Readonly<Record<string, string>> = {
  qq: 'QQ 邮箱',
  '163': '网易邮箱',
  gmail: 'Gmail',
  outlook: 'Outlook 个人版',
  icloud: 'iCloud 邮箱',
  yahoo: 'Yahoo Mail',
  m365_edu: 'Microsoft 365 教育版',
  aliyun: '阿里云邮箱',
  exmail_qq: '腾讯企业邮',
  qiye_163: '网易企业邮箱',
  feishu: '飞书邮箱',
  sina: '新浪邮箱',
  carrier: '139 / 189 邮箱',
  custom: '高校 / 自建邮箱',
};

const PROVIDER_ALIASES: Readonly<Record<string, string>> = {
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

export function normalizeProviderId(provider?: string): string {
  const raw = (provider ?? '').trim().toLowerCase();
  const key = PROVIDER_ALIASES[raw] ?? raw;
  return key && key in PROVIDER_LABELS ? key : 'custom';
}

export function getProviderDisplayName(provider?: string): string {
  return PROVIDER_LABELS[normalizeProviderId(provider)] ?? '高校 / 自建邮箱';
}

export function providerRank(provider?: string): number {
  const idx = PROVIDER_ORDER.indexOf(normalizeProviderId(provider));
  return idx >= 0 ? idx : PROVIDER_ORDER.length;
}

export function collectPlatformCounts<T extends AccountSortableItem>(
  accounts: readonly T[]
): PlatformBucket[] {
  const counts = new Map<string, number>();
  for (const acc of accounts) {
    const key = normalizeProviderId(acc.provider);
    counts.set(key, (counts.get(key) ?? 0) + 1);
  }
  return PROVIDER_ORDER.filter((id) => (counts.get(id) ?? 0) > 0).map((id) => ({
    id,
    label: PROVIDER_LABELS[id],
    count: counts.get(id) ?? 0,
  }));
}

export function filterAndSortAccounts<T extends AccountSortableItem>(
  accounts: readonly T[],
  opts: {
    platform: string;
    query: string;
    sortMode: AccountSortMode;
  }
): T[] {
  const q = opts.query.trim().toLowerCase();
  const targetPlatform = opts.platform === 'all' ? 'all' : normalizeProviderId(opts.platform);

  const indexed = accounts
    .map((acc, index) => ({ acc, index }))
    .filter(({ acc }) => {
      const pid = normalizeProviderId(acc.provider);
      if (targetPlatform !== 'all' && pid !== targetPlatform) {
        return false;
      }
      if (!q) return true;
      const label = getProviderDisplayName(pid).toLowerCase();
      return (
        acc.name.toLowerCase().includes(q) ||
        acc.email.toLowerCase().includes(q) ||
        pid.includes(q) ||
        label.includes(q)
      );
    });

  if (opts.sortMode === 'custom') {
    return indexed.map((entry) => entry.acc);
  }

  indexed.sort((a, b) => {
    if (opts.sortMode === 'created_desc' || opts.sortMode === 'created_asc') {
      const ta = a.acc.createdAt ?? 0;
      const tb = b.acc.createdAt ?? 0;
      if (ta !== tb) {
        return opts.sortMode === 'created_desc' ? tb - ta : ta - tb;
      }
      return opts.sortMode === 'created_desc' ? b.index - a.index : a.index - b.index;
    }

    // sortMode === 'platform'
    const ra = providerRank(a.acc.provider);
    const rb = providerRank(b.acc.provider);
    if (ra !== rb) return ra - rb;
    const nameCmp = a.acc.name.localeCompare(b.acc.name, 'zh-Hans-CN', { sensitivity: 'base' });
    if (nameCmp !== 0) return nameCmp;
    const emailCmp = a.acc.email.localeCompare(b.acc.email, 'en', { sensitivity: 'base' });
    if (emailCmp !== 0) return emailCmp;
    return a.index - b.index;
  });

  return indexed.map((entry) => entry.acc);
}

/**
 * Pure immutable ID reordering supporting drag-and-drop even while filtered.
 * Moves `draggedId` directly before or after `targetId` inside the full ID list without dropping hidden items.
 */
export function reorderAccountIds(
  allIds: readonly string[],
  draggedId: string,
  targetId: string,
  position: 'before' | 'after'
): string[] {
  if (draggedId === targetId) return [...allIds];
  const fromIdx = allIds.indexOf(draggedId);
  const rawTargetIdx = allIds.indexOf(targetId);
  if (fromIdx < 0 || rawTargetIdx < 0) return [...allIds];

  const next = allIds.filter((id) => id !== draggedId);
  const targetIdxInNext = next.indexOf(targetId);
  if (targetIdxInNext < 0) return [...allIds];

  const insertAt = position === 'after' ? targetIdxInNext + 1 : targetIdxInNext;
  next.splice(insertAt, 0, draggedId);
  return next;
}

/**
 * Moves a single account up (-1) or down (+1) within the currently visible subset while
 * preserving the relative order of filtered-out accounts in the full list.
 */
export function moveAccountIdByStep(
  allIds: readonly string[],
  visibleIds: readonly string[],
  id: string,
  delta: -1 | 1
): string[] {
  const visIdx = visibleIds.indexOf(id);
  const neighborIdx = visIdx + delta;
  if (visIdx < 0 || neighborIdx < 0 || neighborIdx >= visibleIds.length) {
    return [...allIds];
  }
  const neighborId = visibleIds[neighborIdx];
  return reorderAccountIds(allIds, id, neighborId, delta < 0 ? 'before' : 'after');
}

/**
 * Reorders `allIds` by moving the visible item at `fromIndex` to `toIndex` within `visibleIds`,
 * preserving the relative position of filtered-out accounts.
 */
export function reorderVisibleAccountsByIndex(
  allIds: readonly string[],
  visibleIds: readonly string[],
  fromIndex: number,
  toIndex: number
): string[] {
  if (
    fromIndex === toIndex ||
    fromIndex < 0 ||
    toIndex < 0 ||
    fromIndex >= visibleIds.length ||
    toIndex >= visibleIds.length
  ) {
    return [...allIds];
  }
  const draggedId = visibleIds[fromIndex];
  const targetId = visibleIds[toIndex];
  return reorderAccountIds(allIds, draggedId, targetId, toIndex > fromIndex ? 'after' : 'before');
}

/**
 * Computes the live insertion slot index for a dragged row using initial snapshotted geometry
 * (immune to feedback oscillation while sibling rows animate out of the way).
 */
export function computeDragTargetIndex(
  rowTops: readonly number[],
  rowHeights: readonly number[],
  fromIndex: number,
  draggedCenterY: number
): number {
  const count = Math.min(rowTops.length, rowHeights.length);
  if (count <= 1 || fromIndex < 0 || fromIndex >= count) {
    return Math.max(0, Math.min(fromIndex, Math.max(0, count - 1)));
  }

  let targetIndex = fromIndex;
  if (draggedCenterY > rowTops[fromIndex] + rowHeights[fromIndex] / 2) {
    for (let i = fromIndex + 1; i < count; i++) {
      const midY = rowTops[i] + rowHeights[i] / 2;
      if (draggedCenterY > midY) {
        targetIndex = i;
      } else {
        break;
      }
    }
  } else {
    for (let i = fromIndex - 1; i >= 0; i--) {
      const midY = rowTops[i] + rowHeights[i] / 2;
      if (draggedCenterY < midY) {
        targetIndex = i;
      } else {
        break;
      }
    }
  }
  return targetIndex;
}

/**
 * Returns the exact vertical displacement (px) each row should animate to while dragging `fromIndex`
 * toward `toIndex`. Handles both uniform and variable row heights (including flex gaps).
 */
export function computeDragRowShifts(
  rowTops: readonly number[],
  rowHeights: readonly number[],
  fromIndex: number,
  toIndex: number
): number[] {
  const count = Math.min(rowTops.length, rowHeights.length);
  const shifts = new Array<number>(count).fill(0);
  if (count <= 1 || fromIndex < 0 || fromIndex >= count || toIndex < 0 || toIndex >= count || fromIndex === toIndex) {
    return shifts;
  }

  const stepDistance =
    fromIndex < count - 1
      ? rowTops[fromIndex + 1] - rowTops[fromIndex]
      : rowTops[fromIndex] + rowHeights[fromIndex] - (rowTops[fromIndex - 1] + rowHeights[fromIndex - 1]);

  if (toIndex > fromIndex) {
    for (let i = fromIndex + 1; i <= toIndex; i++) {
      shifts[i] = -stepDistance;
    }
  } else {
    for (let i = toIndex; i < fromIndex; i++) {
      shifts[i] = stepDistance;
    }
  }
  return shifts;
}

/**
 * Computes the exact resting translateY offset (px) for the dragged row when settling into `toIndex`.
 */
export function computeDragSettleDeltaY(
  rowTops: readonly number[],
  rowHeights: readonly number[],
  fromIndex: number,
  toIndex: number
): number {
  const count = Math.min(rowTops.length, rowHeights.length);
  if (count <= 1 || fromIndex < 0 || fromIndex >= count || toIndex < 0 || toIndex >= count || fromIndex === toIndex) {
    return 0;
  }
  if (toIndex > fromIndex) {
    return rowTops[toIndex] + rowHeights[toIndex] - (rowTops[fromIndex] + rowHeights[fromIndex]);
  }
  return rowTops[toIndex] - rowTops[fromIndex];
}

export interface AccountPrimaryBadge {
  text: string;
  cls: '' | 'ok' | 'blue' | 'warn' | 'err';
}

export interface AccountRowStatusInput {
  enabled: boolean;
  authType?: string;
  hasOAuthToken?: boolean;
  status?: {
    state?: string;
    mode?: string;
  };
}

/**
 * Resolves the single primary status badge displayed on an email account row.
 * Keeps healthy rows to one calm badge while surfacing auth issues immediately.
 */
export function getAccountPrimaryBadge(acc: AccountRowStatusInput): AccountPrimaryBadge {
  if (!acc.enabled) {
    return { text: '已停用', cls: '' };
  }
  const isOAuth = Boolean(acc.authType && acc.authType !== 'password');
  if (isOAuth && !acc.hasOAuthToken) {
    return { text: '待授权', cls: 'warn' };
  }
  switch (acc.status?.state) {
    case 'idle':
      return { text: '实时推送 (IDLE)', cls: 'ok' };
    case 'polling':
      return { text: acc.status?.mode === 'gmail_api' ? 'Gmail API 轮询' : '轮询监听', cls: 'ok' };
    case 'connecting':
      return { text: '连接中…', cls: 'blue' };
    case 'reconnecting':
      return { text: '断线重连中', cls: 'warn' };
    case 'auth_error':
      return { text: '认证失败', cls: 'err' };
    default:
      return { text: '连接中…', cls: 'blue' };
  }
}

/**
 * Returns whether an inline OAuth authorization button should be surfaced directly on the row.
 * Healthy authorized OAuth accounts tuck "重新授权" inside the overflow menu to keep rows compact.
 */
export function needsInlineOAuthAction(acc: AccountRowStatusInput): boolean {
  if (!acc.enabled) return false;
  const isOAuth = Boolean(acc.authType && acc.authType !== 'password');
  if (!isOAuth) return false;
  return !acc.hasOAuthToken || acc.status?.state === 'auth_error';
}

/**
 * Clean secondary line for an email account row — strictly omits raw IMAP domain and port.
 */
export function buildAccountSubline(acc: {
  name: string;
  email: string;
  provider: string;
  proxyUrl?: string;
  authType?: string;
  markReadMode?: string;
}): string {
  const parts: string[] = [];
  const sameAsEmail = acc.name.trim().toLowerCase() === acc.email.trim().toLowerCase();
  if (sameAsEmail) {
    parts.push(getProviderDisplayName(acc.provider));
  } else {
    parts.push(acc.email);
  }
  if (acc.authType && acc.authType !== 'password') {
    parts.push('OAuth');
  }
  if (acc.markReadMode === 'on_extract') {
    parts.push('提取后已读');
  } else if (acc.markReadMode === 'on_used') {
    parts.push('使用后已读');
  }
  const proxy = (acc.proxyUrl ?? '').trim();
  if (proxy) {
    parts.push(`代理: ${proxy}`);
  }
  return parts.join(' · ');
}
