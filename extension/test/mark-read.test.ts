import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { detectOTPTargetForElement } from '../src/content/detector';
import { OTPOverlay } from '../src/content/overlay';
import { setActiveLanguage } from '../src/shared/i18n';
import { markOtpsReadBatch, normalizeMarkReadIds, type SingleMarkReadResult } from '../src/shared/mark-read';
import { OTPSyncState } from '../src/shared/sync-state';
import type { DesensitizedCandidate, OTPEntry } from '../src/shared/types';

function makeOtp(id: string, code: string): OTPEntry {
  const now = Date.now();
  return {
    id,
    dedupeKey: `k-${id}`,
    code,
    channel: 'email',
    sourceLabel: 'Outlook',
    issuer: `Service-${id}`,
    domainHints: ['example.com'],
    sender: 'noreply@example.com',
    snippet: `Your code is ${code}`,
    redacted: false,
    simulated: false,
    receivedAt: new Date(now - 5_000).toISOString(),
    expiresAt: new Date(now + 300_000).toISOString(),
    usedAt: null,
  };
}

function makeCandidate(id: string, issuer: string): DesensitizedCandidate {
  const now = Date.now();
  return {
    id,
    channel: 'email',
    issuer,
    sourceLabel: 'Gmail',
    code: '482989',
    codeLength: 6,
    compactLength: 6,
    receivedAt: new Date(now - 5_000).toISOString(),
    expiresAt: new Date(now + 300_000).toISOString(),
    matchLevel: 'none',
    autoFillTrusted: false,
    simulated: false,
    fromSpam: false,
  };
}

describe('markOtpsReadBatch & OTPSyncState integration', () => {
  it('normalizes, trims, and deduplicates IDs while preserving order', () => {
    expect(normalizeMarkReadIds([' a ', '', 'b', 'a', '  ', 'c', 'b'])).toEqual(['a', 'b', 'c']);
  });

  it('handles empty list cleanly without issuing requests', async () => {
    const spy = vi.fn<(_: string) => Promise<SingleMarkReadResult>>();
    const onLocal = vi.fn();
    const res = await markOtpsReadBatch([], spy, onLocal);
    expect(res).toEqual({ ok: true, markedCount: 0, failedCount: 0 });
    expect(spy).not.toHaveBeenCalled();
    expect(onLocal).not.toHaveBeenCalled();
  });

  it('marks all unique OTPs read, updates OTPSyncState optimistically, and preserves WS seq', async () => {
    const sync = new OTPSyncState();
    sync.applySnapshot([makeOtp('o1', '111111'), makeOtp('o2', '222222'), makeOtp('o3', '333333')], 42);

    const called: string[] = [];
    const res = await markOtpsReadBatch(
      ['o1', 'o2', 'o2', 'o3'],
      async (id) => {
        called.push(id);
        return { status: 'ok', usedAt: '2026-12-29T12:00:00Z' };
      },
      (id, usedAt) => sync.markUsedLocalOptimistic(id, usedAt)
    );

    expect(res).toEqual({ ok: true, markedCount: 3, failedCount: 0 });
    expect(called.sort()).toEqual(['o1', 'o2', 'o3']);
    expect(sync.getActiveUnused()).toHaveLength(0);
    expect(sync.seq).toBe(42);
  });

  it('clears already-expired 404 entries alongside 200 entries cleanly', async () => {
    const sync = new OTPSyncState();
    sync.applySnapshot([makeOtp('o1', '111111'), makeOtp('o2', '222222')], 7);

    const res = await markOtpsReadBatch(
      ['o1', 'o2'],
      async (id) => (id === 'o1' ? { status: 'ok', usedAt: '2026-12-29T12:00:00Z' } : { status: 'not_found' }),
      (id, usedAt) => sync.markUsedLocalOptimistic(id, usedAt)
    );

    expect(res).toEqual({ ok: true, markedCount: 2, failedCount: 0 });
    expect(sync.getActiveUnused()).toHaveLength(0);
  });

  it('short-circuits remaining items on auth_required without clearing local state', async () => {
    const sync = new OTPSyncState();
    sync.applySnapshot(
      [makeOtp('o1', '111111'), makeOtp('o2', '222222'), makeOtp('o3', '333333'), makeOtp('o4', '444444')],
      10
    );

    const spy = vi.fn(async (): Promise<SingleMarkReadResult> => ({ status: 'auth_required' }));
    const res = await markOtpsReadBatch(
      ['o1', 'o2', 'o3', 'o4'],
      spy,
      (id, usedAt) => sync.markUsedLocalOptimistic(id, usedAt),
      1
    );

    expect(spy).toHaveBeenCalledTimes(1);
    expect(res).toEqual({ ok: false, markedCount: 0, failedCount: 4, reason: 'auth_required' });
    expect(sync.getActiveUnused().map((x) => x.id).sort()).toEqual(['o1', 'o2', 'o3', 'o4']);
  });

  it('reports partial failures honestly and retains failed OTPs in OTPSyncState', async () => {
    const sync = new OTPSyncState();
    sync.applySnapshot([makeOtp('ok1', '111111'), makeOtp('err1', '222222'), makeOtp('throw1', '333333')], 15);

    const res = await markOtpsReadBatch(
      ['ok1', 'err1', 'throw1'],
      async (id) => {
        if (id === 'ok1') return { status: 'ok', usedAt: '2026-12-29T12:00:00Z' };
        if (id === 'err1') return { status: 'error', reason: 'server_error_500' };
        throw new Error('offline');
      },
      (id, usedAt) => sync.markUsedLocalOptimistic(id, usedAt),
      1
    );

    expect(res.ok).toBe(false);
    expect(res.markedCount).toBe(1);
    expect(res.failedCount).toBe(2);
    expect(res.reason).toBe('network_error');
    expect(sync.getActiveUnused().map((x) => x.id).sort()).toEqual(['err1', 'throw1']);
  });
});

describe('OTPOverlay per-item mark-read and footer mark-all-read interactions', () => {
  let capturedShadow: ShadowRoot | null = null;
  let overlay: OTPOverlay | null = null;

  beforeEach(() => {
    setActiveLanguage('zh_CN');
    document.body.innerHTML = `<input id="otp-input" type="text" autocomplete="one-time-code" />`;
    document.querySelectorAll('[data-fy1otp-host]').forEach((n) => n.remove());
    capturedShadow = null;

    Object.defineProperty(window, 'innerWidth', { configurable: true, value: 1024 });
    Object.defineProperty(window, 'innerHeight', { configurable: true, value: 768 });

    const otpInput = document.getElementById('otp-input') as HTMLInputElement;
    Object.defineProperty(otpInput, 'getBoundingClientRect', {
      configurable: true,
      value: () => new DOMRect(120, 140, 260, 42),
    });

    const origAttachShadow = HTMLElement.prototype.attachShadow;
    vi.spyOn(HTMLElement.prototype, 'attachShadow').mockImplementation(function (
      this: HTMLElement,
      init: ShadowRootInit
    ) {
      const sr = origAttachShadow.call(this, init);
      if (this.hasAttribute('data-fy1otp-host')) {
        capturedShadow = sr;
      }
      return sr;
    });
  });

  afterEach(() => {
    overlay?.destroy();
    overlay = null;
    setActiveLanguage('auto');
    vi.restoreAllMocks();
  });

  it('invokes onMarkCandidateRead without triggering fill, invokes onMarkAllRead, disables while busy, and hides when empty', () => {
    const onSelectCandidate = vi.fn();
    const onMarkCandidateRead = vi.fn();
    const onMarkAllRead = vi.fn();

    overlay = new OTPOverlay({
      onSelectCandidate,
      onMarkCandidateRead,
      onMarkAllRead,
      onOpenOptions: () => {},
      onDismiss: () => overlay?.update({ dropdownOpen: false }),
    });

    const target = detectOTPTargetForElement(document.getElementById('otp-input') as HTMLInputElement)!;
    const candidates = [makeCandidate('otp-1', 'GitHub'), makeCandidate('otp-2', 'Adobe')];

    overlay.update({
      connectionState: 'connected',
      target,
      dropdownOpen: true,
      candidates,
    });

    // Verify zero nested <button> inside <button>
    const nestedButtons = capturedShadow!.querySelectorAll('button button');
    expect(nestedButtons.length).toBe(0);

    const rows = capturedShadow!.querySelectorAll<HTMLDivElement>('.cand-row');
    expect(rows.length).toBe(2);
    expect(rows[0].querySelector('.cand-mask')?.textContent).toBe('482989');

    // Clicking per-row mark-read button on row 2 must NOT trigger onSelectCandidate
    const readBtns = capturedShadow!.querySelectorAll<HTMLButtonElement>('.cand-read-btn');
    expect(readBtns.length).toBe(2);
    expect(readBtns[1].getAttribute('aria-label')).toContain('Adobe');
    readBtns[1].click();
    expect(onMarkCandidateRead).toHaveBeenCalledTimes(1);
    expect(onMarkCandidateRead).toHaveBeenCalledWith('otp-2');
    expect(onSelectCandidate).not.toHaveBeenCalled();

    // Clicking main button on row 1 selects & fills without marking read separately
    const mainBtns = capturedShadow!.querySelectorAll<HTMLButtonElement>('.cand-main');
    mainBtns[0].click();
    expect(onSelectCandidate).toHaveBeenCalledTimes(1);
    expect(onSelectCandidate).toHaveBeenCalledWith('otp-1');
    expect(onMarkCandidateRead).toHaveBeenCalledTimes(1);

    // Clicking footer "一键已读" sends all visible candidate IDs
    const readAllBtn = capturedShadow!.querySelector<HTMLButtonElement>('.footer-read-all-btn')!;
    expect(readAllBtn).not.toBeNull();
    expect(readAllBtn.textContent).toContain('一键已读');
    readAllBtn.click();
    expect(onMarkAllRead).toHaveBeenCalledTimes(1);
    expect(onMarkAllRead).toHaveBeenCalledWith(['otp-1', 'otp-2']);

    // Busy state disables buttons and shows honest "处理中…" label
    overlay.update({ markingRead: true });
    const busyReadAll = capturedShadow!.querySelector<HTMLButtonElement>('.footer-read-all-btn')!;
    const busyReadRow = capturedShadow!.querySelector<HTMLButtonElement>('.cand-read-btn')!;
    expect(busyReadAll.disabled).toBe(true);
    expect(busyReadAll.textContent).toContain('处理中…');
    expect(busyReadRow.disabled).toBe(true);
    busyReadAll.click();
    busyReadRow.click();
    expect(onMarkAllRead).toHaveBeenCalledTimes(1);
    expect(onMarkCandidateRead).toHaveBeenCalledTimes(1);

    // Empty state hides footer "一键已读" cleanly
    overlay.update({ markingRead: false, candidates: [] });
    expect(capturedShadow!.querySelector('.footer-read-all-btn')).toBeNull();
    expect(capturedShadow!.querySelector('.empty-title')?.textContent).toContain('暂无新验证码');
  });
});
