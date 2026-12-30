import assert from 'node:assert/strict';
import test from 'node:test';
import {
  RUNTIME_MODE_OPTIONS,
  getRuntimeModeIndex,
  getRuntimeModeOption,
  isDesktopRuntimeDirty,
  isLoopbackListenAddr,
  isServerSettingsDirty,
  nextRuntimeModeByKey,
  normalizeAllowedHosts,
  normalizeRemoteUrl,
  toggleLanListenAddr,
  type ServerSettingsDraft,
  type ServerSettingsSaved,
} from '../src/components/settingsUtils.ts';

test('runtime mode keyboard navigation wraps across local and remote options', () => {
  assert.equal(RUNTIME_MODE_OPTIONS.length, 2);
  assert.equal(getRuntimeModeIndex('local'), 0);
  assert.equal(getRuntimeModeIndex('remote'), 1);
  assert.equal(getRuntimeModeOption('remote').label, '远程控制面板');

  assert.equal(nextRuntimeModeByKey('local', 'ArrowRight'), 'remote');
  assert.equal(nextRuntimeModeByKey('remote', 'ArrowRight'), 'local');
  assert.equal(nextRuntimeModeByKey('local', 'ArrowLeft'), 'remote');
  assert.equal(nextRuntimeModeByKey('remote', 'ArrowUp'), 'local');
  assert.equal(nextRuntimeModeByKey('local', 'ArrowDown'), 'remote');
  assert.equal(nextRuntimeModeByKey('remote', 'Home'), 'local');
  assert.equal(nextRuntimeModeByKey('local', 'End'), 'remote');
  assert.equal(nextRuntimeModeByKey('local', 'Enter'), null);
});

test('isDesktopRuntimeDirty detects mode switch, remote URL change, and new token', () => {
  const savedLocal = { mode: 'local' as const, remoteUrl: 'http://192.168.1.10:18492' };
  const savedRemote = { mode: 'remote' as const, remoteUrl: 'http://192.168.1.10:18492/' };

  assert.equal(
    isDesktopRuntimeDirty({ mode: 'local', remoteUrl: '', newRemoteToken: '' }, null),
    false
  );
  // Staying local ignores stale remoteUrl or token drafts
  assert.equal(
    isDesktopRuntimeDirty(
      { mode: 'local', remoteUrl: 'http://10.0.0.1:18492', newRemoteToken: 'abc' },
      savedLocal
    ),
    false
  );
  // Switching local -> remote is dirty
  assert.equal(
    isDesktopRuntimeDirty(
      { mode: 'remote', remoteUrl: 'http://192.168.1.10:18492', newRemoteToken: '' },
      savedLocal
    ),
    true
  );
  // Trailing slash and surrounding whitespace normalize equally in remote mode
  assert.equal(normalizeRemoteUrl('  http://192.168.1.10:18492///  '), 'http://192.168.1.10:18492');
  assert.equal(
    isDesktopRuntimeDirty(
      { mode: 'remote', remoteUrl: '  http://192.168.1.10:18492  ', newRemoteToken: '' },
      savedRemote
    ),
    false
  );
  // Changing URL or entering a new token marks remote mode dirty
  assert.equal(
    isDesktopRuntimeDirty(
      { mode: 'remote', remoteUrl: 'http://192.168.1.20:18492', newRemoteToken: '' },
      savedRemote
    ),
    true
  );
  assert.equal(
    isDesktopRuntimeDirty(
      { mode: 'remote', remoteUrl: 'http://192.168.1.10:18492', newRemoteToken: 'secret-1' },
      savedRemote
    ),
    true
  );
  // Whitespace-only token does not mark dirty
  assert.equal(
    isDesktopRuntimeDirty(
      { mode: 'remote', remoteUrl: 'http://192.168.1.10:18492', newRemoteToken: '   ' },
      savedRemote
    ),
    false
  );
});

test('isServerSettingsDirty detects each field cleanly and ignores whitespace-only diffs', () => {
  const saved: ServerSettingsSaved = {
    lanEnabled: true,
    listenAddr: '0.0.0.0:18492',
    otpTtlSeconds: 300,
    globalProxy: '',
    monitorSpam: true,
    allowedHosts: ['otp.home.ts.net', 'my.nas.local'],
    authEnabled: false,
  };
  const baseDraft: ServerSettingsDraft = {
    lanEnabled: true,
    listenAddr: ' 0.0.0.0:18492 ',
    otpTtlSeconds: 300,
    globalProxy: '   ',
    monitorSpam: true,
    allowedHostsText: 'otp.home.ts.net,  my.nas.local , ',
    authEnabled: false,
    newSharedSecret: '',
  };

  assert.equal(isServerSettingsDirty(baseDraft, null), false);
  assert.equal(isServerSettingsDirty(baseDraft, saved), false);
  assert.deepEqual(normalizeAllowedHosts(' a.local, , b.local '), ['a.local', 'b.local']);

  // Each individual field triggers dirty state
  assert.equal(isServerSettingsDirty({ ...baseDraft, lanEnabled: false }, saved), true);
  assert.equal(isServerSettingsDirty({ ...baseDraft, listenAddr: '0.0.0.0:19999' }, saved), true);
  assert.equal(isServerSettingsDirty({ ...baseDraft, otpTtlSeconds: 180 }, saved), true);
  assert.equal(isServerSettingsDirty({ ...baseDraft, globalProxy: 'http://127.0.0.1:7890' }, saved), true);
  assert.equal(isServerSettingsDirty({ ...baseDraft, monitorSpam: false }, saved), true);
  assert.equal(isServerSettingsDirty({ ...baseDraft, allowedHostsText: 'otp.home.ts.net' }, saved), true);
  assert.equal(isServerSettingsDirty({ ...baseDraft, authEnabled: true }, saved), true);

  // Hidden secret text while authEnabled is false must not trigger a phantom dirty bar
  assert.equal(isServerSettingsDirty({ ...baseDraft, newSharedSecret: 'stale-hidden' }, saved), false);

  // Rotating secret while authEnabled is already true MUST trigger dirty state
  const savedAuth = { ...saved, authEnabled: true };
  assert.equal(
    isServerSettingsDirty({ ...baseDraft, authEnabled: true, newSharedSecret: '' }, savedAuth),
    false
  );
  assert.equal(
    isServerSettingsDirty({ ...baseDraft, authEnabled: true, newSharedSecret: 'new-pass' }, savedAuth),
    true
  );
});

test('loopback detection and LAN listen address toggling preserve custom ports', () => {
  assert.equal(isLoopbackListenAddr('127.0.0.1:18492'), true);
  assert.equal(isLoopbackListenAddr('localhost:18492'), true);
  assert.equal(isLoopbackListenAddr('[::1]:18492'), true);
  assert.equal(isLoopbackListenAddr('0.0.0.0:18492'), false);
  assert.equal(isLoopbackListenAddr('[::]:18492'), false);
  assert.equal(isLoopbackListenAddr('192.168.1.99:18492'), false);

  assert.equal(toggleLanListenAddr('127.0.0.1:19000', true), '0.0.0.0:19000');
  assert.equal(toggleLanListenAddr('0.0.0.0:19000', false), '127.0.0.1:19000');
  assert.equal(toggleLanListenAddr('invalid', true), '0.0.0.0:18492');
  assert.equal(toggleLanListenAddr('0.0.0.0:99999', false), '127.0.0.1:18492');
});
