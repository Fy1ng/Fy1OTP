export interface ScrollMetrics {
  scrollPos: number;
  clientSize: number;
  scrollSize: number;
  trackInset: number;
  minThumbSize?: number;
}

export interface ThumbGeometry {
  visible: boolean;
  trackSize: number;
  thumbSize: number;
  thumbOffset: number;
  maxScroll: number;
  maxThumbTravel: number;
}

const OVERFLOW_EPSILON_PX = 1;
const DEFAULT_MIN_THUMB_PX = 32;

/**
 * Pure geometry for a custom overlay scrollbar thumb.
 * Ignores <= 1px sub-pixel DPI rounding overflow common in Windows WebView2 at 125%/150% scaling.
 */
export function computeThumbGeometry(metrics: ScrollMetrics): ThumbGeometry {
  const clientSize = Number.isFinite(metrics.clientSize) ? metrics.clientSize : 0;
  const scrollSize = Number.isFinite(metrics.scrollSize) ? metrics.scrollSize : 0;
  const trackInset = Math.max(0, Number.isFinite(metrics.trackInset) ? metrics.trackInset : 0);
  const maxScroll = Math.max(0, scrollSize - clientSize);

  if (clientSize <= 0 || scrollSize <= 0 || maxScroll <= OVERFLOW_EPSILON_PX) {
    return {
      visible: false,
      trackSize: 0,
      thumbSize: 0,
      thumbOffset: 0,
      maxScroll: 0,
      maxThumbTravel: 0,
    };
  }

  const trackSize = Math.max(0, clientSize - trackInset * 2);
  if (trackSize <= 0) {
    return {
      visible: false,
      trackSize: 0,
      thumbSize: 0,
      thumbOffset: 0,
      maxScroll: 0,
      maxThumbTravel: 0,
    };
  }

  const requestedMin = Math.max(8, metrics.minThumbSize ?? DEFAULT_MIN_THUMB_PX);
  const minThumb = Math.min(requestedMin, trackSize);
  const proportional = (clientSize / scrollSize) * trackSize;
  const thumbSize = Math.max(minThumb, Math.min(trackSize, proportional));
  const maxThumbTravel = Math.max(0, trackSize - thumbSize);
  const scrollPos = Number.isFinite(metrics.scrollPos) ? metrics.scrollPos : 0;
  const clampedScroll = Math.max(0, Math.min(maxScroll, scrollPos));
  const thumbOffset = maxThumbTravel > 0 ? (clampedScroll / maxScroll) * maxThumbTravel : 0;

  return {
    visible: true,
    trackSize,
    thumbSize,
    thumbOffset,
    maxScroll,
    maxThumbTravel,
  };
}

/**
 * Converts pointer drag delta (in CSS pixels) along the track into scroll offset delta.
 */
export function scrollDeltaFromDrag(
  dragDeltaPx: number,
  maxScroll: number,
  maxThumbTravel: number
): number {
  if (!Number.isFinite(dragDeltaPx) || maxScroll <= 0 || maxThumbTravel <= 0) {
    return 0;
  }
  return (dragDeltaPx / maxThumbTravel) * maxScroll;
}

/**
 * Computes the target scroll position when clicking on the scrollbar track,
 * centering the thumb on the clicked point and clamping within [0, maxScroll].
 */
export function scrollPosFromTrackClick(
  clickOffsetInTrackPx: number,
  thumbSize: number,
  maxScroll: number,
  maxThumbTravel: number
): number {
  if (!Number.isFinite(clickOffsetInTrackPx) || maxScroll <= 0 || maxThumbTravel <= 0) {
    return 0;
  }
  const desiredOffset = clickOffsetInTrackPx - thumbSize / 2;
  const clampedOffset = Math.max(0, Math.min(maxThumbTravel, desiredOffset));
  return (clampedOffset / maxThumbTravel) * maxScroll;
}
