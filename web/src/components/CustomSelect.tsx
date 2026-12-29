import { useCallback, useEffect, useId, useLayoutEffect, useRef, useState } from 'react';
import { createPortal } from 'react-dom';
import { Check, ChevronDown } from 'lucide-react';
import { CustomScrollArea } from './CustomScrollArea';

export interface SelectOption {
  value: string;
  label: string;
}

interface CustomSelectProps {
  id?: string;
  value: string;
  options: SelectOption[];
  onChange: (value: string) => void;
  variant?: 'field' | 'inline-suffix';
  align?: 'left' | 'right';
  ariaLabel?: string;
  ariaLabelledBy?: string;
  translateNo?: boolean;
  disabled?: boolean;
  minMenuWidth?: number;
}

interface MenuPos {
  top?: number;
  bottom?: number;
  left?: number;
  right?: number;
  minWidth: number;
}

export function CustomSelect({
  id,
  value,
  options,
  onChange,
  variant = 'field',
  align,
  ariaLabel,
  ariaLabelledBy,
  translateNo = false,
  disabled = false,
  minMenuWidth,
}: CustomSelectProps) {
  const [open, setOpen] = useState(false);
  const [highlightedIdx, setHighlightedIdx] = useState(0);
  const [menuPos, setMenuPos] = useState<MenuPos | null>(null);

  const triggerRef = useRef<HTMLButtonElement | null>(null);
  const menuRef = useRef<HTMLDivElement | null>(null);
  const listboxId = useId();

  const selectedIdx = Math.max(
    0,
    options.findIndex((opt) => opt.value === value)
  );
  const selectedOption = options[selectedIdx] ?? options[0];
  const resolvedAlign = align ?? (variant === 'inline-suffix' ? 'right' : 'left');

  const computePos = useCallback(() => {
    const el = triggerRef.current;
    if (!el) return;
    const rect = el.getBoundingClientRect();
    const estimatedH = Math.min(options.length * 38 + 14, 240);
    const spaceBelow = window.innerHeight - rect.bottom - 12;
    const spaceAbove = rect.top - 12;
    const openUp = spaceBelow < estimatedH && spaceAbove > spaceBelow;
    const width = Math.max(rect.width, minMenuWidth ?? (variant === 'inline-suffix' ? 168 : rect.width));

    const pos: MenuPos = { minWidth: width };
    if (openUp) {
      pos.bottom = Math.max(8, window.innerHeight - rect.top + 6);
    } else {
      pos.top = Math.min(window.innerHeight - 40, rect.bottom + 6);
    }
    if (resolvedAlign === 'right') {
      pos.right = Math.max(8, window.innerWidth - rect.right);
    } else {
      pos.left = Math.max(8, Math.min(rect.left, window.innerWidth - width - 8));
    }
    setMenuPos(pos);
  }, [minMenuWidth, options.length, resolvedAlign, variant]);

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
      if (id && target instanceof Element && target.closest(`label[for="${id}"]`)) {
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
        setHighlightedIdx((prev) => (prev + 1) % options.length);
      } else if (e.key === 'ArrowUp') {
        e.preventDefault();
        e.stopPropagation();
        setHighlightedIdx((prev) => (prev - 1 + options.length) % options.length);
      } else if (e.key === 'Home') {
        e.preventDefault();
        e.stopPropagation();
        setHighlightedIdx(0);
      } else if (e.key === 'End') {
        e.preventDefault();
        e.stopPropagation();
        setHighlightedIdx(options.length - 1);
      } else if (e.key === 'Enter' || e.key === ' ') {
        e.preventDefault();
        e.stopPropagation();
        const opt = options[highlightedIdx];
        if (opt) onChange(opt.value);
        setOpen(false);
        triggerRef.current?.focus();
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
  }, [id, open, options, highlightedIdx, onChange]);

  function openMenu() {
    if (disabled || options.length === 0) return;
    setHighlightedIdx(selectedIdx);
    setOpen(true);
  }

  function handleTriggerClick(e: React.MouseEvent) {
    e.stopPropagation();
    if (open) setOpen(false);
    else openMenu();
  }

  function handleTriggerKeyDown(e: React.KeyboardEvent) {
    if (disabled || open) return;
    if (e.key === 'ArrowDown' || e.key === 'ArrowUp' || e.key === 'Enter' || e.key === ' ') {
      e.preventDefault();
      openMenu();
    }
  }

  return (
    <>
      <button
        ref={triggerRef}
        id={id}
        type="button"
        disabled={disabled}
        aria-haspopup="listbox"
        aria-expanded={open}
        aria-controls={open ? listboxId : undefined}
        aria-label={ariaLabel}
        aria-labelledby={ariaLabelledBy}
        translate={translateNo ? 'no' : undefined}
        className={`cselect-trigger ${variant === 'inline-suffix' ? 'cselect-inline' : 'cselect-field'} ${open ? 'open' : ''}`}
        onClick={handleTriggerClick}
        onKeyDown={handleTriggerKeyDown}
      >
        <span className="truncate">{selectedOption?.label ?? ''}</span>
        <ChevronDown
          size={14}
          aria-hidden="true"
          className={`cselect-chevron ${open ? 'rotated' : ''}`}
        />
      </button>

      {open &&
        menuPos &&
        createPortal(
          <div
            ref={menuRef}
            id={listboxId}
            role="listbox"
            aria-label={ariaLabel}
            aria-labelledby={ariaLabelledBy}
            className="cselect-menu"
            style={{
              top: menuPos.top,
              bottom: menuPos.bottom,
              left: menuPos.left,
              right: menuPos.right,
              minWidth: menuPos.minWidth,
            }}
            onMouseDown={(e) => e.stopPropagation()}
          >
            <CustomScrollArea
              className="cselect-scroll"
              contentClassName="cselect-scroll-inner"
              trackInset={4}
              minThumbSize={24}
              compact
              overscrollContain
            >
            {options.map((opt, idx) => {
              const isSelected = opt.value === value;
              const isHighlighted = idx === highlightedIdx;
              return (
                <button
                  key={opt.value}
                  type="button"
                  role="option"
                  aria-selected={isSelected}
                  translate={translateNo ? 'no' : undefined}
                  className={`cselect-option ${isSelected ? 'selected' : ''} ${isHighlighted ? 'highlighted' : ''}`}
                  onMouseEnter={() => setHighlightedIdx(idx)}
                  onClick={(e) => {
                    e.stopPropagation();
                    onChange(opt.value);
                    setOpen(false);
                    triggerRef.current?.focus();
                  }}
                >
                  <span className="truncate">{opt.label}</span>
                  {isSelected && <Check size={14} strokeWidth={2.5} aria-hidden="true" style={{ flexShrink: 0 }} />}
                </button>
              );
            })}
            </CustomScrollArea>
          </div>,
          document.body
        )}
    </>
  );
}
