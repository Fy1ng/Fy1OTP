import assert from 'node:assert/strict';
import test from 'node:test';
import {
  buildNonClientRegions,
  extractCustomWindowBadge,
} from '../src/components/nonClientRegions.ts';

test('extractCustomWindowBadge hides badge for production title and extracts dev/test tags', () => {
  assert.equal(extractCustomWindowBadge(undefined), null);
  assert.equal(extractCustomWindowBadge(''), null);
  assert.equal(extractCustomWindowBadge('Fy1OTP'), null);
  assert.equal(extractCustomWindowBadge('  fy1otp  '), null);
  assert.equal(extractCustomWindowBadge('Fy1OTP [真机联调]'), '真机联调');
  assert.equal(extractCustomWindowBadge('Fy1OTP (UI 验收)'), 'UI 验收');
  assert.equal(extractCustomWindowBadge('Fy1OTP - 开发测试'), '开发测试');
  assert.equal(extractCustomWindowBadge('Custom Test Instance'), 'Custom Test Instance');
});

test('buildNonClientRegions scales to physical pixels, places buttons after caption, and drops invalid rects', () => {
  const regions = buildNonClientRegions(
    [
      { kind: 'close', left: 994, top: 0, right: 1040, bottom: 52 },
      { kind: 'caption', left: 232.3, top: 0, right: 860.2, bottom: 52 },
      { kind: 'maximize', left: 948, top: 0, right: 994, bottom: 52 },
      { kind: 'minimize', left: 902, top: 0, right: 948, bottom: 52 },
      { kind: 'caption', left: 100, top: 0, right: 100, bottom: 52 }, // zero width -> dropped
    ],
    1.5,
    false
  );

  assert.equal(regions.length, 4);
  assert.deepEqual(
    regions.map((r) => r.kind),
    ['caption', 'minimize', 'maximize', 'close']
  );
  // Caption physical bounds: floor(232.3 * 1.5)=348, ceil(860.2 * 1.5)=1291
  assert.deepEqual(regions[0], {
    kind: 'caption',
    left: 348,
    top: 0,
    right: 1291,
    bottom: 78,
  });
  assert.deepEqual(regions[3], {
    kind: 'close',
    left: 1491,
    top: 0,
    right: 1560,
    bottom: 78,
  });
});

test('buildNonClientRegions returns empty list while modal backdrop is active', () => {
  const regions = buildNonClientRegions(
    [
      { kind: 'caption', left: 0, top: 0, right: 900, bottom: 52 },
      { kind: 'close', left: 994, top: 0, right: 1040, bottom: 52 },
    ],
    1,
    true
  );
  assert.deepEqual(regions, []);
});
