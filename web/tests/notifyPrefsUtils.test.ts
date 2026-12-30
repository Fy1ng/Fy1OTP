import assert from 'node:assert/strict';
import test from 'node:test';
import {
  NOTIFY_DURATION_DEFAULT_SEC,
  NOTIFY_DURATION_MAX_SEC,
  NOTIFY_DURATION_MIN_SEC,
  NOTIFY_MODE_OPTIONS,
  clampNotifyDurationSec,
  durationSliderPercent,
  formatNotifyDurationLabel,
  getNotifyModeIndex,
  getNotifyModeOption,
  getNotifyModeOptionsForPlatform,
  nextNotifyModeByKey,
} from '../src/components/notifyPrefsUtils.ts';

test('clampNotifyDurationSec preserves 0, clamps bounds, and falls back on invalid values', () => {
  assert.equal(clampNotifyDurationSec(0), 0);
  assert.equal(clampNotifyDurationSec(NOTIFY_DURATION_MIN_SEC), 3);
  assert.equal(clampNotifyDurationSec(12), 12);
  assert.equal(clampNotifyDurationSec(37), 37);
  assert.equal(clampNotifyDurationSec(NOTIFY_DURATION_MAX_SEC), 60);

  // Boundary clamping & rounding
  assert.equal(clampNotifyDurationSec(1), 3);
  assert.equal(clampNotifyDurationSec(2), 3);
  assert.equal(clampNotifyDurationSec(61), 60);
  assert.equal(clampNotifyDurationSec(999), 60);
  assert.equal(clampNotifyDurationSec(15.6), 16);

  // Invalid / negative fallback
  assert.equal(clampNotifyDurationSec(-1), NOTIFY_DURATION_DEFAULT_SEC);
  assert.equal(clampNotifyDurationSec(-99), NOTIFY_DURATION_DEFAULT_SEC);
  assert.equal(clampNotifyDurationSec(Number.NaN), NOTIFY_DURATION_DEFAULT_SEC);
  assert.equal(clampNotifyDurationSec(Number.POSITIVE_INFINITY), NOTIFY_DURATION_DEFAULT_SEC);
});

test('durationSliderPercent maps range endpoints and midpoint cleanly', () => {
  assert.equal(durationSliderPercent(3), 0);
  assert.equal(durationSliderPercent(60), 100);
  assert.equal(durationSliderPercent(1), 0);
  assert.equal(durationSliderPercent(120), 100);
  assert.equal(durationSliderPercent(Number.NaN), 0);
  const pct12 = durationSliderPercent(12);
  assert.ok(pct12 > 15 && pct12 < 16.5, `expected ~15.79% for 12s, got ${pct12}`);
});

test('formatNotifyDurationLabel formats timed seconds and manual close', () => {
  assert.equal(formatNotifyDurationLabel(0), '手动关闭');
  assert.equal(formatNotifyDurationLabel(3), '3 秒');
  assert.equal(formatNotifyDurationLabel(12), '12 秒');
  assert.equal(formatNotifyDurationLabel(45), '45 秒');
});

test('nextNotifyModeByKey supports arrow wrapping, Home/End, and ignores unrelated keys', () => {
  assert.equal(nextNotifyModeByKey('custom', 'ArrowRight'), 'native');
  assert.equal(nextNotifyModeByKey('native', 'ArrowRight'), 'off');
  assert.equal(nextNotifyModeByKey('off', 'ArrowRight'), 'custom');
  assert.equal(nextNotifyModeByKey('custom', 'ArrowLeft'), 'off');
  assert.equal(nextNotifyModeByKey('off', 'ArrowUp'), 'native');
  assert.equal(nextNotifyModeByKey('native', 'ArrowDown'), 'off');
  assert.equal(nextNotifyModeByKey('off', 'Home'), 'custom');
  assert.equal(nextNotifyModeByKey('custom', 'End'), 'off');
  assert.equal(nextNotifyModeByKey('custom', 'Enter'), null);
  assert.equal(nextNotifyModeByKey('custom', 'Tab'), null);
});

test('notify mode options have deterministic indices and leak zero internal codenames', () => {
  assert.equal(getNotifyModeIndex('custom'), 0);
  assert.equal(getNotifyModeIndex('native'), 1);
  assert.equal(getNotifyModeIndex('off'), 2);
  assert.equal(getNotifyModeOption('off').badgeLabel, '已关闭');

  for (const opt of NOTIFY_MODE_OPTIONS) {
    const combined = `${opt.label} ${opt.badgeLabel} ${opt.hint}`;
    assert.doesNotMatch(combined, /zulip|chime|\bo3\b|wails|webview|wpndatabase/i);
  }
});

test('getNotifyModeOptionsForPlatform adapts labels for macOS and omits unsupported custom toast on Linux', () => {
  const macOpts = getNotifyModeOptionsForPlatform('darwin', true);
  assert.equal(macOpts.length, 3);
  assert.equal(macOpts[1].label, 'macOS 原生通知');

  const linuxOpts = getNotifyModeOptionsForPlatform('linux', false);
  assert.equal(linuxOpts.length, 2);
  assert.equal(linuxOpts[0].value, 'native');
  assert.equal(linuxOpts[0].label, '系统原生通知');
  assert.equal(linuxOpts[1].value, 'off');
  assert.equal(nextNotifyModeByKey('native', 'ArrowRight', linuxOpts), 'off');
  assert.equal(nextNotifyModeByKey('off', 'ArrowRight', linuxOpts), 'native');
});
