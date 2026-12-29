import assert from 'node:assert/strict';
import test from 'node:test';
import {
  buildAccountSubline,
  collectPlatformCounts,
  filterAndSortAccounts,
  getAccountPrimaryBadge,
  moveAccountIdByStep,
  needsInlineOAuthAction,
  reorderAccountIds,
  type AccountSortableItem,
} from '../src/components/accountListUtils.ts';

const SAMPLE: AccountSortableItem[] = [
  { id: 'a1', name: '主力 Gmail', provider: 'gmail', email: 'me@gmail.com', createdAt: 2000 },
  { id: 'a2', name: '10086@qq.com', provider: 'qq', email: '10086@qq.com', createdAt: 1000 },
  { id: 'a3', name: '学校邮箱', provider: 'm365_edu', email: 'stu@edu.cn', createdAt: 4000 },
  { id: 'a4', name: '备用 Gmail', provider: 'gmail', email: 'backup@gmail.com', createdAt: 3000 },
  { id: 'a5', name: '网易号', provider: '163', email: 'net@163.com', createdAt: 1500 },
];

test('collectPlatformCounts follows canonical provider order with accurate counts', () => {
  const buckets = collectPlatformCounts(SAMPLE);
  assert.deepEqual(buckets, [
    { id: 'qq', label: 'QQ 邮箱', count: 1 },
    { id: '163', label: '网易邮箱', count: 1 },
    { id: 'gmail', label: 'Gmail', count: 2 },
    { id: 'm365_edu', label: 'Microsoft 365 教育版', count: 1 },
  ]);
});

test('filterAndSortAccounts supports platform filter, keyword search, custom/created/platform sorting', () => {
  // 1. Platform filter
  const gmailOnly = filterAndSortAccounts(SAMPLE, {
    platform: 'gmail',
    query: '',
    sortMode: 'custom',
  });
  assert.deepEqual(
    gmailOnly.map((a) => a.id),
    ['a1', 'a4']
  );

  // 2. Search matches display name, email, and Chinese platform name case-insensitively
  assert.deepEqual(
    filterAndSortAccounts(SAMPLE, { platform: 'all', query: 'BACKUP', sortMode: 'custom' }).map((a) => a.id),
    ['a4']
  );
  assert.deepEqual(
    filterAndSortAccounts(SAMPLE, { platform: 'all', query: '网易', sortMode: 'custom' }).map((a) => a.id),
    ['a5']
  );

  // 3. Sort by creation time (newest first & oldest first)
  assert.deepEqual(
    filterAndSortAccounts(SAMPLE, { platform: 'all', query: '', sortMode: 'created_desc' }).map((a) => a.id),
    ['a3', 'a4', 'a1', 'a5', 'a2']
  );
  assert.deepEqual(
    filterAndSortAccounts(SAMPLE, { platform: 'all', query: '', sortMode: 'created_asc' }).map((a) => a.id),
    ['a2', 'a5', 'a1', 'a4', 'a3']
  );

  // 4. Sort by platform (qq -> 163 -> gmail -> m365_edu)
  assert.deepEqual(
    filterAndSortAccounts(SAMPLE, { platform: 'all', query: '', sortMode: 'platform' }).map((a) => a.id),
    ['a2', 'a5', 'a4', 'a1', 'a3']
  );
});

test('reorderAccountIds and moveAccountIdByStep preserve hidden items while reordering filtered views', () => {
  const all = ['a1', 'a2', 'a3', 'a4', 'a5'];

  // Move a4 before a1 (while a2, a3, a5 are filtered out in UI) -> hidden items never dropped!
  assert.deepEqual(reorderAccountIds(all, 'a4', 'a1', 'before'), ['a4', 'a1', 'a2', 'a3', 'a5']);

  // Move a1 after a4
  assert.deepEqual(reorderAccountIds(all, 'a1', 'a4', 'after'), ['a2', 'a3', 'a4', 'a1', 'a5']);

  // Keyboard step up within filtered Gmail subset ['a1', 'a4']
  assert.deepEqual(moveAccountIdByStep(all, ['a1', 'a4'], 'a4', -1), ['a4', 'a1', 'a2', 'a3', 'a5']);
  // Boundary clamp at top
  assert.deepEqual(moveAccountIdByStep(all, ['a1', 'a4'], 'a1', -1), all);
});

test('buildAccountSubline omits IMAP host/port and avoids repeating identical email', () => {
  const customNamed = buildAccountSubline({
    name: '主力 Gmail',
    email: 'me@gmail.com',
    provider: 'gmail',
    proxyUrl: '',
  });
  assert.equal(customNamed, 'me@gmail.com');
  assert.equal(customNamed.includes('imap.'), false);
  assert.equal(customNamed.includes('993'), false);

  const emailNamed = buildAccountSubline({
    name: '10086@qq.com',
    email: '10086@qq.com',
    provider: 'qq',
    proxyUrl: 'http://127.0.0.1:7890',
  });
  assert.equal(emailNamed, 'QQ 邮箱 · 代理: http://127.0.0.1:7890');
});

test('buildAccountSubline folds OAuth and mark-read strategy cleanly into one metadata line', () => {
  assert.equal(
    buildAccountSubline({
      name: 'user@outlook.com',
      email: 'user@outlook.com',
      provider: 'outlook',
      authType: 'oauth_microsoft',
      markReadMode: 'off',
    }),
    'Outlook 个人版 · OAuth'
  );

  assert.equal(
    buildAccountSubline({
      name: '主力 Gmail',
      email: 'me@gmail.com',
      provider: 'gmail',
      authType: 'oauth_google',
      markReadMode: 'on_extract',
    }),
    'me@gmail.com · OAuth · 提取后已读'
  );

  assert.equal(
    buildAccountSubline({
      name: 'me@qq.com',
      email: 'me@qq.com',
      provider: 'qq',
      authType: 'password',
      markReadMode: 'on_used',
      proxyUrl: 'http://127.0.0.1:7890',
    }),
    'QQ 邮箱 · 使用后已读 · 代理: http://127.0.0.1:7890'
  );
});

test('getAccountPrimaryBadge and needsInlineOAuthAction keep healthy OAuth rows calm while surfacing auth issues', () => {
  // Healthy authorized OAuth account: single IDLE pill, NO inline re-auth CTA
  const healthyOAuth = {
    enabled: true,
    authType: 'oauth_microsoft',
    hasOAuthToken: true,
    status: { state: 'idle' },
  };
  assert.deepEqual(getAccountPrimaryBadge(healthyOAuth), { text: '实时推送 (IDLE)', cls: 'ok' });
  assert.equal(needsInlineOAuthAction(healthyOAuth), false);

  // Unauthorized OAuth account: warning badge + inline OAuth CTA
  const pendingOAuth = {
    enabled: true,
    authType: 'oauth_google',
    hasOAuthToken: false,
    status: { state: 'stopped' },
  };
  assert.deepEqual(getAccountPrimaryBadge(pendingOAuth), { text: '待授权', cls: 'warn' });
  assert.equal(needsInlineOAuthAction(pendingOAuth), true);

  // Auth error on OAuth account: error badge + inline re-auth CTA
  const brokenOAuth = {
    enabled: true,
    authType: 'oauth_microsoft',
    hasOAuthToken: true,
    status: { state: 'auth_error' },
  };
  assert.deepEqual(getAccountPrimaryBadge(brokenOAuth), { text: '认证失败', cls: 'err' });
  assert.equal(needsInlineOAuthAction(brokenOAuth), true);

  // Auth error on password account: error badge, NO OAuth CTA
  const brokenPwd = {
    enabled: true,
    authType: 'password',
    hasOAuthToken: false,
    status: { state: 'auth_error' },
  };
  assert.deepEqual(getAccountPrimaryBadge(brokenPwd), { text: '认证失败', cls: 'err' });
  assert.equal(needsInlineOAuthAction(brokenPwd), false);

  // Disabled OAuth account without token: calm disabled badge, NO inline CTA
  const disabledOAuth = {
    enabled: false,
    authType: 'oauth_microsoft',
    hasOAuthToken: false,
    status: { state: 'stopped' },
  };
  assert.deepEqual(getAccountPrimaryBadge(disabledOAuth), { text: '已停用', cls: '' });
  assert.equal(needsInlineOAuthAction(disabledOAuth), false);

  // Gmail API polling mode
  assert.deepEqual(
    getAccountPrimaryBadge({
      enabled: true,
      authType: 'oauth_google',
      hasOAuthToken: true,
      status: { state: 'polling', mode: 'gmail_api' },
    }),
    { text: 'Gmail API 轮询', cls: 'ok' }
  );
});
