import assert from 'node:assert/strict';
import test from 'node:test';
import { buildIosShortcutConfig, IOS_SHORTCUT_JSON_TEMPLATE } from '../src/components/iosShortcutUtils.ts';

test('buildIosShortcutConfig selects first non-loopback LAN endpoint when LAN is enabled', () => {
  const cfg = buildIosShortcutConfig(
    {
      lanEnabled: true,
      lanEndpoints: ['http://127.0.0.1:18492', 'http://192.168.1.88:18492/', 'http://10.0.0.5:18492'],
    },
    false
  );
  assert.equal(cfg.ready, true);
  assert.equal(cfg.endpoint, 'http://192.168.1.88:18492/api/v1/ingest/sms');
  assert.equal(cfg.authEnabled, false);
});

test('buildIosShortcutConfig never advertises loopback URL as iPhone-reachable when LAN is off or missing', () => {
  const disabled = buildIosShortcutConfig(
    { lanEnabled: false, lanEndpoints: ['http://192.168.1.88:18492'] },
    true
  );
  assert.equal(disabled.ready, false);
  assert.equal(disabled.endpoint.includes('127.0.0.1'), false);
  assert.equal(disabled.authEnabled, true);

  const loopbackOnly = buildIosShortcutConfig(
    { lanEnabled: true, lanEndpoints: ['http://127.0.0.1:18492', 'http://localhost:18492'] },
    false
  );
  assert.equal(loopbackOnly.ready, false);
  assert.equal(loopbackOnly.endpoint.includes('127.0.0.1'), false);
});

test('IOS_SHORTCUT_JSON_TEMPLATE is valid JSON matching server smsIngestPayload fields', () => {
  const parsed = JSON.parse(IOS_SHORTCUT_JSON_TEMPLATE) as Record<string, unknown>;
  assert.equal(typeof parsed.body, 'string');
  assert.equal(typeof parsed.sender, 'string');
  assert.equal(parsed.deviceName, 'iPhone');
});
