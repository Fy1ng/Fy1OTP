import { useCallback, useEffect, useRef, type ReactNode } from 'react';
import {
  computeThumbGeometry,
  scrollDeltaFromDrag,
  scrollPosFromTrackClick,
  type ThumbGeometry,
} from './scrollbarMath';

export interface CustomScrollAreaProps {
  as?: 'div' | 'main' | 'section';
  axis?: 'y' | 'x' | 'both';
  className?: string;
  viewportClassName?: string;
  contentClassName?: string;
  trackInset?: number;
  minThumbSize?: number;
  compact?: boolean;
  overscrollContain?: boolean;
  resetScrollKey?: string | number;
  children: ReactNode;
}

interface ActiveDrag {
  axis: 'y' | 'x';
  pointerId: number;
  startClient: number;
  startScroll: number;
  maxScroll: number;
  maxThumbTravel: number;
}

const IDLE_HIDE_DELAY_MS = 900;

const EMPTY_GEOM: ThumbGeometry = {
  visible: false,
  trackSize: 0,
  thumbSize: 0,
  thumbOffset: 0,
  maxScroll: 0,
  maxThumbTravel: 0,
};

/**
 * Zero-layout-shift custom-rendered overlay scrollbar container.
 * - Keeps 100% native wheel, precision trackpad, touch, and keyboard scrolling on the inner viewport.
 * - Hides native browser/WebView2 scrollbars and renders crisp floating overlay thumbs.
 * - Observes both viewport and inner content via ResizeObserver so dynamic expansions stay in sync.
 * - Updates thumb position directly via GPU transform (zero React re-renders during scroll or drag).
 */
export function CustomScrollArea({
  as = 'div',
  axis = 'y',
  className = '',
  viewportClassName = '',
  contentClassName = '',
  trackInset = 6,
  minThumbSize = 32,
  compact = false,
  overscrollContain = false,
  resetScrollKey,
  children,
}: CustomScrollAreaProps) {
  const enableY = axis === 'y' || axis === 'both';
  const enableX = axis === 'x' || axis === 'both';

  const hostRef = useRef<HTMLDivElement | null>(null);
  const viewportRef = useRef<HTMLDivElement | null>(null);
  const measureRef = useRef<HTMLDivElement | null>(null);
  const trackYRef = useRef<HTMLDivElement | null>(null);
  const thumbYRef = useRef<HTMLDivElement | null>(null);
  const trackXRef = useRef<HTMLDivElement | null>(null);
  const thumbXRef = useRef<HTMLDivElement | null>(null);

  const geomYRef = useRef<ThumbGeometry>(EMPTY_GEOM);
  const geomXRef = useRef<ThumbGeometry>(EMPTY_GEOM);
  const dragRef = useRef<ActiveDrag | null>(null);
  const rafRef = useRef<number | null>(null);
  const idleTimerRef = useRef<number | null>(null);

  const syncGeometryNow = useCallback(() => {
    const vp = viewportRef.current;
    if (!vp) return;

    if (enableY) {
      const g = computeThumbGeometry({
        scrollPos: vp.scrollTop,
        clientSize: vp.clientHeight,
        scrollSize: vp.scrollHeight,
        trackInset,
        minThumbSize,
      });
      geomYRef.current = g;
      const track = trackYRef.current;
      const thumb = thumbYRef.current;
      if (track && thumb) {
        track.dataset.visible = g.visible ? 'true' : 'false';
        if (g.visible) {
          thumb.style.height = `${g.thumbSize.toFixed(1)}px`;
          thumb.style.transform = `translate3d(0, ${(trackInset + g.thumbOffset).toFixed(1)}px, 0)`;
        }
      }
    }

    if (enableX) {
      const g = computeThumbGeometry({
        scrollPos: vp.scrollLeft,
        clientSize: vp.clientWidth,
        scrollSize: vp.scrollWidth,
        trackInset,
        minThumbSize,
      });
      geomXRef.current = g;
      const track = trackXRef.current;
      const thumb = thumbXRef.current;
      if (track && thumb) {
        track.dataset.visible = g.visible ? 'true' : 'false';
        if (g.visible) {
          thumb.style.width = `${g.thumbSize.toFixed(1)}px`;
          thumb.style.transform = `translate3d(${(trackInset + g.thumbOffset).toFixed(1)}px, 0, 0)`;
        }
      }
    }
  }, [enableX, enableY, minThumbSize, trackInset]);

  const scheduleSync = useCallback(() => {
    if (rafRef.current !== null) return;
    rafRef.current = window.requestAnimationFrame(() => {
      rafRef.current = null;
      syncGeometryNow();
    });
  }, [syncGeometryNow]);

  const markScrollingActivity = useCallback(() => {
    const host = hostRef.current;
    if (host) {
      host.dataset.scrolling = 'true';
    }
    if (idleTimerRef.current !== null) {
      window.clearTimeout(idleTimerRef.current);
    }
    idleTimerRef.current = window.setTimeout(() => {
      idleTimerRef.current = null;
      if (!dragRef.current && hostRef.current) {
        hostRef.current.dataset.scrolling = 'false';
      }
    }, IDLE_HIDE_DELAY_MS);
  }, []);

  const stopDrag = useCallback(() => {
    if (!dragRef.current) return;
    dragRef.current = null;
    document.body.classList.remove('cscroll-dragging');
    if (hostRef.current) {
      hostRef.current.dataset.dragging = 'false';
    }
    if (trackYRef.current) {
      trackYRef.current.dataset.dragging = 'false';
    }
    if (trackXRef.current) {
      trackXRef.current.dataset.dragging = 'false';
    }
    markScrollingActivity();
  }, [markScrollingActivity]);

  // Reset scroll offset cleanly when view key changes (e.g., tab or wizard step switch).
  useEffect(() => {
    if (resetScrollKey === undefined) return;
    const vp = viewportRef.current;
    if (vp) {
      vp.scrollTop = 0;
      vp.scrollLeft = 0;
    }
    syncGeometryNow();
  }, [resetScrollKey, syncGeometryNow]);

  // Observe both viewport and inner content size changes + scroll events.
  useEffect(() => {
    const vp = viewportRef.current;
    const measure = measureRef.current;
    if (!vp) return;

    const onScroll = () => {
      markScrollingActivity();
      scheduleSync();
    };

    vp.addEventListener('scroll', onScroll, { passive: true });
    window.addEventListener('resize', scheduleSync, { passive: true });

    let ro: ResizeObserver | null = null;
    if (typeof ResizeObserver !== 'undefined') {
      ro = new ResizeObserver(() => {
        scheduleSync();
      });
      ro.observe(vp);
      if (measure) {
        ro.observe(measure);
      }
    }

    syncGeometryNow();

    return () => {
      vp.removeEventListener('scroll', onScroll);
      window.removeEventListener('resize', scheduleSync);
      ro?.disconnect();
      if (rafRef.current !== null) {
        window.cancelAnimationFrame(rafRef.current);
        rafRef.current = null;
      }
      if (idleTimerRef.current !== null) {
        window.clearTimeout(idleTimerRef.current);
        idleTimerRef.current = null;
      }
      if (dragRef.current) {
        dragRef.current = null;
        document.body.classList.remove('cscroll-dragging');
      }
    };
  }, [markScrollingActivity, scheduleSync, syncGeometryNow]);

  const handleTrackPointerDown = useCallback(
    (targetAxis: 'y' | 'x', e: React.PointerEvent<HTMLDivElement>) => {
      if (e.button !== 0) return;
      const vp = viewportRef.current;
      const track = targetAxis === 'y' ? trackYRef.current : trackXRef.current;
      const thumb = targetAxis === 'y' ? thumbYRef.current : thumbXRef.current;
      if (!vp || !track || !thumb) return;

      syncGeometryNow();
      const geom = targetAxis === 'y' ? geomYRef.current : geomXRef.current;
      if (!geom.visible || geom.maxScroll <= 0 || geom.maxThumbTravel <= 0) return;

      e.preventDefault();
      e.stopPropagation();

      const clientCoord = targetAxis === 'y' ? e.clientY : e.clientX;
      const hitThumb = e.target === thumb || thumb.contains(e.target as Node);
      let startScroll = targetAxis === 'y' ? vp.scrollTop : vp.scrollLeft;

      if (!hitThumb) {
        const rect = track.getBoundingClientRect();
        const clickOffset =
          targetAxis === 'y'
            ? e.clientY - rect.top - trackInset
            : e.clientX - rect.left - trackInset;
        startScroll = scrollPosFromTrackClick(
          clickOffset,
          geom.thumbSize,
          geom.maxScroll,
          geom.maxThumbTravel
        );
        if (targetAxis === 'y') {
          vp.scrollTop = startScroll;
        } else {
          vp.scrollLeft = startScroll;
        }
        syncGeometryNow();
      }

      dragRef.current = {
        axis: targetAxis,
        pointerId: e.pointerId,
        startClient: clientCoord,
        startScroll,
        maxScroll: geom.maxScroll,
        maxThumbTravel: geom.maxThumbTravel,
      };
      document.body.classList.add('cscroll-dragging');
      if (hostRef.current) {
        hostRef.current.dataset.dragging = 'true';
        hostRef.current.dataset.scrolling = 'true';
      }
      track.dataset.dragging = 'true';

      try {
        track.setPointerCapture(e.pointerId);
      } catch {
        // Ignore capture failures in synthetic pointer environments.
      }
    },
    [syncGeometryNow, trackInset]
  );

  const handleTrackPointerMove = useCallback(
    (targetAxis: 'y' | 'x', e: React.PointerEvent<HTMLDivElement>) => {
      const drag = dragRef.current;
      const vp = viewportRef.current;
      if (!drag || !vp || drag.axis !== targetAxis || drag.pointerId !== e.pointerId) return;

      e.preventDefault();
      const currentClient = targetAxis === 'y' ? e.clientY : e.clientX;
      const deltaPx = currentClient - drag.startClient;
      const nextScroll = Math.max(
        0,
        Math.min(
          drag.maxScroll,
          drag.startScroll + scrollDeltaFromDrag(deltaPx, drag.maxScroll, drag.maxThumbTravel)
        )
      );

      if (targetAxis === 'y') {
        vp.scrollTop = nextScroll;
      } else {
        vp.scrollLeft = nextScroll;
      }
      syncGeometryNow();
    },
    [syncGeometryNow]
  );

  const handleTrackPointerUp = useCallback(
    (e: React.PointerEvent<HTMLDivElement>) => {
      const drag = dragRef.current;
      if (!drag || drag.pointerId !== e.pointerId) return;
      try {
        if (e.currentTarget.hasPointerCapture(e.pointerId)) {
          e.currentTarget.releasePointerCapture(e.pointerId);
        }
      } catch {
        // Ignore release errors if capture was already dropped.
      }
      stopDrag();
    },
    [stopDrag]
  );

  const HostTag = as;
  const hostClasses = [
    'cscroll-host',
    compact ? 'cscroll-compact' : '',
    className,
  ]
    .filter(Boolean)
    .join(' ');

  const viewportClasses = [
    'cscroll-viewport',
    enableY ? 'cscroll-y' : 'cscroll-no-y',
    enableX ? 'cscroll-x' : 'cscroll-no-x',
    overscrollContain ? 'cscroll-contain' : '',
    viewportClassName,
  ]
    .filter(Boolean)
    .join(' ');

  const measureClasses = [
    'cscroll-measure',
    enableX && !enableY ? 'cscroll-measure-x' : '',
    contentClassName,
  ]
    .filter(Boolean)
    .join(' ');

  return (
    <HostTag
      ref={hostRef as React.RefObject<HTMLDivElement>}
      className={hostClasses}
      data-scrolling="false"
      data-dragging="false"
    >
      <div ref={viewportRef} className={viewportClasses}>
        <div ref={measureRef} className={measureClasses}>
          {children}
        </div>
      </div>

      {enableY && (
        <div
          ref={trackYRef}
          className="cscroll-track cscroll-track-y"
          aria-hidden="true"
          data-visible="false"
          data-dragging="false"
          onPointerDown={(e) => handleTrackPointerDown('y', e)}
          onPointerMove={(e) => handleTrackPointerMove('y', e)}
          onPointerUp={handleTrackPointerUp}
          onPointerCancel={handleTrackPointerUp}
          onLostPointerCapture={stopDrag}
        >
          <div ref={thumbYRef} className="cscroll-thumb cscroll-thumb-y">
            <span className="cscroll-pill cscroll-pill-y" />
          </div>
        </div>
      )}

      {enableX && (
        <div
          ref={trackXRef}
          className="cscroll-track cscroll-track-x"
          aria-hidden="true"
          data-visible="false"
          data-dragging="false"
          onPointerDown={(e) => handleTrackPointerDown('x', e)}
          onPointerMove={(e) => handleTrackPointerMove('x', e)}
          onPointerUp={handleTrackPointerUp}
          onPointerCancel={handleTrackPointerUp}
          onLostPointerCapture={stopDrag}
        >
          <div ref={thumbXRef} className="cscroll-thumb cscroll-thumb-x">
            <span className="cscroll-pill cscroll-pill-x" />
          </div>
        </div>
      )}
    </HostTag>
  );
}
