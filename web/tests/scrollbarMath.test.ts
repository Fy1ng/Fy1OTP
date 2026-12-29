import assert from 'node:assert/strict';
import test from 'node:test';
import {
  computeThumbGeometry,
  scrollDeltaFromDrag,
  scrollPosFromTrackClick,
} from '../src/components/scrollbarMath.ts';

test('hides thumb when content fits or differs only by <= 1px HiDPI rounding', () => {
  const exactFit = computeThumbGeometry({
    scrollPos: 0,
    clientSize: 600,
    scrollSize: 600,
    trackInset: 6,
  });
  assert.equal(exactFit.visible, false);
  assert.equal(exactFit.thumbSize, 0);

  const subPixelRounding = computeThumbGeometry({
    scrollPos: 0,
    clientSize: 600,
    scrollSize: 600.75,
    trackInset: 6,
  });
  assert.equal(subPixelRounding.visible, false);

  const invalidZero = computeThumbGeometry({
    scrollPos: 0,
    clientSize: 0,
    scrollSize: 400,
    trackInset: 6,
  });
  assert.equal(invalidZero.visible, false);
});

test('computes proportional thumb height, clamps minimum size, and maps scroll ends accurately', () => {
  const normal = computeThumbGeometry({
    scrollPos: 0,
    clientSize: 500,
    scrollSize: 1000,
    trackInset: 10,
    minThumbSize: 32,
  });
  assert.equal(normal.visible, true);
  assert.equal(normal.trackSize, 480);
  assert.equal(normal.thumbSize, 240);
  assert.equal(normal.maxScroll, 500);
  assert.equal(normal.maxThumbTravel, 240);
  assert.equal(normal.thumbOffset, 0);

  const atBottom = computeThumbGeometry({
    scrollPos: 500,
    clientSize: 500,
    scrollSize: 1000,
    trackInset: 10,
    minThumbSize: 32,
  });
  assert.equal(atBottom.thumbOffset, 240);

  // Overscrolled / out-of-range scrollPos clamps cleanly inside track bounds.
  const overscrolled = computeThumbGeometry({
    scrollPos: 9999,
    clientSize: 500,
    scrollSize: 1000,
    trackInset: 10,
    minThumbSize: 32,
  });
  assert.equal(overscrolled.thumbOffset, 240);

  // Very long content respects minThumbSize floor.
  const veryLong = computeThumbGeometry({
    scrollPos: 5000,
    clientSize: 400,
    scrollSize: 20000,
    trackInset: 6,
    minThumbSize: 32,
  });
  assert.equal(veryLong.visible, true);
  assert.equal(veryLong.thumbSize, 32);
  assert.equal(veryLong.maxThumbTravel, 400 - 12 - 32);
});

test('maps drag delta and track clicks linearly with proper clamping', () => {
  assert.equal(scrollDeltaFromDrag(120, 500, 240), 250);
  assert.equal(scrollDeltaFromDrag(-60, 500, 240), -125);
  assert.equal(scrollDeltaFromDrag(50, 500, 0), 0);

  // Clicking center of track scrolls to exact midpoint.
  const mid = scrollPosFromTrackClick(240, 80, 1000, 400);
  assert.equal(mid, 500);

  // Clicking near top/bottom clamps to [0, maxScroll].
  assert.equal(scrollPosFromTrackClick(5, 80, 1000, 400), 0);
  assert.equal(scrollPosFromTrackClick(475, 80, 1000, 400), 1000);
  assert.equal(scrollPosFromTrackClick(100, 80, 0, 0), 0);
});
