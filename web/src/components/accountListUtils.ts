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
  'm365_edu',
  'custom',
];

export const PROVIDER_LABELS: Readonly<Record<string, string>> = {
  qq: 'QQ 邮箱',
  '163': '网易邮箱',
  gmail: 'Gmail',
  outlook: 'Outlook 个人版',
  m365_edu: 'Microsoft 365 教育版',
  custom: '高校 / 自建邮箱',
};

export function normalizeProviderId(provider?: string): string {
  const key = (provider ?? '').trim().toLowerCase();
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
 * Clean secondary line for an email account row — strictly omits raw IMAP domain and port.
 */
export function buildAccountSubline(acc: {
  name: string;
  email: string;
  provider: string;
  proxyUrl?: string;
}): string {
  const parts: string[] = [];
  const sameAsEmail = acc.name.trim().toLowerCase() === acc.email.trim().toLowerCase();
  if (sameAsEmail) {
    parts.push(getProviderDisplayName(acc.provider));
  } else {
    parts.push(acc.email);
  }
  const proxy = (acc.proxyUrl ?? '').trim();
  if (proxy) {
    parts.push(`代理: ${proxy}`);
  }
  return parts.join(' · ');
}
