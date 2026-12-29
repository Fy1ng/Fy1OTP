import { useCallback, useEffect, useId, useLayoutEffect, useRef, useState, type ReactNode } from 'react';
import { createPortal } from 'react-dom';
import { MoreHorizontal } from 'lucide-react';

export interface ActionMenuItem {
  id: string;
  label: string;
  icon?: ReactNode;
  danger?: boolean;
  dividerBefore?: boolean;
  disabled?: boolean;
  onSelect: () => void;
}

interface ActionMenuProps {
  ariaLabel: string;
  items: ActionMenuItem[];
  minMenuWidth?: number;
}

interface MenuPos {
  top?: number;
  bottom?: number;
  right: number;
  minWidth: number;
}

export function ActionMenu({ ariaLabel, items, minMenuWidth = 152 }: ActionMenuProps) {
  const [open, setOpen] = useState(false);
  const [highlightedIdx, setHighlightedIdx] = useState(0);
  const [menuPos, setMenuPos] = useState<MenuPos | null>(null);

  const triggerRef = useRef<HTMLButtonElement | null>(null);
  const menuRef = useRef<HTMLDivElement | null>(null);
  const menuId = useId();

  const findNextEnabled = useCallback(
    (start: number, step: 1 | -1): number => {
      if (items.length === 0) return -1;
      for (let i = 0; i < items.length; i++) {
        const idx = (start + step * i + items.length) % items.length;
        if (!items[idx].disabled) return idx;
      }
      return -1;
    },
    [items]
  );

  const computePos = useCallback(() => {
    const el = triggerRef.current;
    if (!el) return;
    const rect = el.getBoundingClientRect();
    const dividerCount = items.filter((it) => it.dividerBefore).length;
    const estimatedH = items.length * 36 + dividerCount * 9 + 12;
    const spaceBelow = window.innerHeight - rect.bottom - 12;
    const spaceAbove = rect.top - 12;
    const openUp = spaceBelow < estimatedH && spaceAbove > spaceBelow;

    const pos: MenuPos = {
      right: Math.max(8, window.innerWidth - rect.right),
      minWidth: minMenuWidth,
    };
    if (openUp) {
      pos.bottom = Math.max(8, window.innerHeight - rect.top + 6);
    } else {
      pos.top = Math.min(window.innerHeight - 40, rect.bottom + 6);
    }
    setMenuPos(pos);
  }, [items, minMenuWidth]);

  useLayoutEffect(() => {
    if (!open) return;
    computePos();
  }, [open, computePos]);

  useEffect(() => {
    if (!open) return;

    const onPointerDown = (e: MouseEvent) => {
      const target = e.target as Node;
      if (triggerRef.current?.contains(target) || menuRef.current?.contains(target)) {
        return;
      }
      setOpen(false);
    };

    const onKeyDown = (e: KeyboardEvent) => {
      if (e.key === 'Escape') {
        e.preventDefault();
        e.stopPropagation();
        e.stopImmediatePropagation();
        setOpen(false);
        triggerRef.current?.focus();
      } else if (e.key === 'ArrowDown') {
        e.preventDefault();
        e.stopPropagation();
        const next = findNextEnabled((highlightedIdx + 1) % items.length, 1);
        if (next >= 0) setHighlightedIdx(next);
      } else if (e.key === 'ArrowUp') {
        e.preventDefault();
        e.stopPropagation();
        const next = findNextEnabled((highlightedIdx - 1 + items.length) % items.length, -1);
        if (next >= 0) setHighlightedIdx(next);
      } else if (e.key === 'Home') {
        e.preventDefault();
        e.stopPropagation();
        const next = findNextEnabled(0, 1);
        if (next >= 0) setHighlightedIdx(next);
      } else if (e.key === 'End') {
        e.preventDefault();
        e.stopPropagation();
        const next = findNextEnabled(items.length - 1, -1);
        if (next >= 0) setHighlightedIdx(next);
      } else if (e.key === 'Enter' || e.key === ' ') {
        e.preventDefault();
        e.stopPropagation();
        const item = items[highlightedIdx];
        if (item && !item.disabled) {
          setOpen(false);
          item.onSelect();
        }
      } else if (e.key === 'Tab') {
        setOpen(false);
      }
    };

    const onScrollOrResize = (e: Event) => {
      if (e.type === 'scroll' && menuRef.current && e.target instanceof Node && menuRef.current.contains(e.target)) {
        return;
      }
      setOpen(false);
    };

    document.addEventListener('mousedown', onPointerDown, true);
    window.addEventListener('keydown', onKeyDown, true);
    window.addEventListener('resize', onScrollOrResize);
    window.addEventListener('scroll', onScrollOrResize, true);
    return () => {
      document.removeEventListener('mousedown', onPointerDown, true);
      window.removeEventListener('keydown', onKeyDown, true);
      window.removeEventListener('resize', onScrollOrResize);
      window.removeEventListener('scroll', onScrollOrResize, true);
    };
  }, [findNextEnabled, highlightedIdx, items, open]);

  function openMenu() {
    if (items.length === 0) return;
    const first = findNextEnabled(0, 1);
    setHighlightedIdx(first >= 0 ? first : 0);
    setOpen(true);
  }

  function handleTriggerClick(e: React.MouseEvent) {
    e.stopPropagation();
    if (open) setOpen(false);
    else openMenu();
  }

  function handleTriggerKeyDown(e: React.KeyboardEvent) {
    if (open) return;
    if (e.key === 'ArrowDown' || e.key === 'Enter' || e.key === ' ') {
      e.preventDefault();
      openMenu();
    }
  }

  return (
    <>
      <button
        ref={triggerRef}
        type="button"
        className={`row-icon-btn ${open ? 'is-open' : ''}`}
        aria-haspopup="menu"
        aria-expanded={open}
        aria-controls={open ? menuId : undefined}
        aria-label={ariaLabel}
        title="更多操作"
        onClick={handleTriggerClick}
        onKeyDown={handleTriggerKeyDown}
      >
        <MoreHorizontal size={16} aria-hidden="true" />
      </button>

      {open &&
        menuPos &&
        createPortal(
          <div
            ref={menuRef}
            id={menuId}
            role="menu"
            aria-label={ariaLabel}
            className="action-menu-popover"
            style={{
              top: menuPos.top,
              bottom: menuPos.bottom,
              right: menuPos.right,
              minWidth: menuPos.minWidth,
            }}
            onMouseDown={(e) => e.stopPropagation()}
          >
            {items.map((item, idx) => (
              <div key={item.id}>
                {item.dividerBefore && <div className="action-menu-divider" role="separator" />}
                <button
                  type="button"
                  role="menuitem"
                  disabled={item.disabled}
                  className={`action-menu-item ${item.danger ? 'danger' : ''} ${idx === highlightedIdx ? 'highlighted' : ''}`}
                  onMouseEnter={() => {
                    if (!item.disabled) setHighlightedIdx(idx);
                  }}
                  onClick={(e) => {
                    e.stopPropagation();
                    if (item.disabled) return;
                    setOpen(false);
                    item.onSelect();
                  }}
                >
                  {item.icon && <span className="action-menu-icon" aria-hidden="true">{item.icon}</span>}
                  <span>{item.label}</span>
                </button>
              </div>
            ))}
          </div>,
          document.body
        )}
    </>
  );
}
