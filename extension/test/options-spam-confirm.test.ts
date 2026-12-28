import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { wireSpamAutofillConfirmation } from '../src/options/spam-confirm';
import { loadSessionSecret, loadSettings, saveSettingsWithSecretHygiene } from '../src/shared/storage';
import { DEFAULT_SETTINGS } from '../src/shared/types';

function createChromeStorageFake(initialLocal: Record<string, unknown> = {}) {
  const localStore: Record<string, unknown> = { ...initialLocal };
  const sessionStore: Record<string, unknown> = {};
  return {
    localStore,
    chromeMock: {
      storage: {
        local: {
          get: async (key: string) => ({ [key]: localStore[key] }),
          set: async (items: Record<string, unknown>) => {
            Object.assign(localStore, items);
          },
        },
        session: {
          get: async (key: string) => ({ [key]: sessionStore[key] }),
          set: async (items: Record<string, unknown>) => {
            Object.assign(sessionStore, items);
          },
          remove: async (key: string) => {
            delete sessionStore[key];
          },
        },
      },
    },
  };
}

describe('storage migration for removed confirm mode & allowSpamAutofill', () => {
  const origChrome = (globalThis as Record<string, unknown>).chrome;

  afterEach(() => {
    if (origChrome === undefined) {
      delete (globalThis as Record<string, unknown>).chrome;
    } else {
      (globalThis as Record<string, unknown>).chrome = origChrome;
    }
  });

  it('migrates legacy confirm mode and spamAutofillPolicy safely to dropdown + allowSpamAutofill=false', async () => {
    const { chromeMock } = createChromeStorageFake({
      fy1otp_settings_v1: {
        serverUrl: 'http://127.0.0.1:18492',
        autofillMode: 'confirm',
        spamAutofillPolicy: 'confirm',
        autoSubmit: false,
        triggerPosition: 'outside_left',
      },
    });
    (globalThis as Record<string, unknown>).chrome = chromeMock;

    const loaded = await loadSettings();
    expect(loaded.autofillMode).toBe('dropdown');
    expect(loaded.allowSpamAutofill).toBe(false);
    expect(loaded.triggerPosition).toBe('outside_left');
  });

  it('rejects non-boolean persisted allowSpamAutofill values (e.g. string "false") strictly as false', async () => {
    const { chromeMock } = createChromeStorageFake({
      fy1otp_settings_v1: {
        serverUrl: 'http://127.0.0.1:18492',
        autofillMode: 'auto',
        allowSpamAutofill: 'false',
      },
    });
    (globalThis as Record<string, unknown>).chrome = chromeMock;

    const loaded = await loadSettings();
    expect(loaded.allowSpamAutofill).toBe(false);
  });

  it('persists allowSpamAutofill=true cleanly after explicit opt-in', async () => {
    const { chromeMock } = createChromeStorageFake();
    (globalThis as Record<string, unknown>).chrome = chromeMock;

    await saveSettingsWithSecretHygiene({
      ...DEFAULT_SETTINGS,
      autofillMode: 'auto',
      allowSpamAutofill: true,
    });
    const loaded = await loadSettings();
    expect(loaded.autofillMode).toBe('auto');
    expect(loaded.allowSpamAutofill).toBe(true);
    expect(loaded.themeMode).toBe('system');

    await saveSettingsWithSecretHygiene({
      ...loaded,
      themeMode: 'dark',
    });
    expect((await loadSettings()).themeMode).toBe('dark');

    await chromeMock.storage.local.set({
      fy1otp_settings_v1: { ...loaded, themeMode: 'neon-invalid' },
    });
    expect((await loadSettings()).themeMode).toBe('system');
  });

  it('binds session secret strictly to origin and clears it when server origin changes', async () => {
    const { chromeMock } = createChromeStorageFake();
    (globalThis as Record<string, unknown>).chrome = chromeMock;

    await saveSettingsWithSecretHygiene(
      { ...DEFAULT_SETTINGS, serverUrl: 'http://192.168.1.10:18492' },
      { sessionSecret: 'secret-host-a' }
    );
    expect(await loadSessionSecret('http://192.168.1.10:18492')).toBe('secret-host-a');
    // Different expected origin MUST NEVER read host A's secret!
    expect(await loadSessionSecret('http://192.168.1.20:18492')).toBe('');

    // Switching serverUrl to host B without providing a new secret clears stored secret.
    await saveSettingsWithSecretHygiene({ ...DEFAULT_SETTINGS, serverUrl: 'http://192.168.1.20:18492' });
    expect(await loadSessionSecret('http://192.168.1.10:18492')).toBe('');
    expect(await loadSessionSecret('http://192.168.1.20:18492')).toBe('');
  });
});

describe('wireSpamAutofillConfirmation modal interaction', () => {
  let cleanup: (() => void) | null = null;

  beforeEach(() => {
    document.body.innerHTML = `
      <label>
        <input id="allow-spam-autofill" type="checkbox" />
        允许垃圾箱验证码自动填入
      </label>
      <dialog id="spam-confirm-dialog">
        <div class="dialog-panel">
          <button id="btn-spam-cancel" type="button">取消</button>
          <button id="btn-spam-confirm" type="button">确认开启</button>
        </div>
      </dialog>
    `;
  });

  afterEach(() => {
    cleanup?.();
    cleanup = null;
  });

  function setup(onConfirmed = vi.fn(), onDisabled = vi.fn()) {
    const checkbox = document.getElementById('allow-spam-autofill') as HTMLInputElement;
    const dialog = document.getElementById('spam-confirm-dialog') as HTMLDialogElement;
    const cancelBtn = document.getElementById('btn-spam-cancel') as HTMLButtonElement;
    const confirmBtn = document.getElementById('btn-spam-confirm') as HTMLButtonElement;
    cleanup = wireSpamAutofillConfirmation({
      checkbox,
      dialog,
      cancelBtn,
      confirmBtn,
      onConfirmed,
      onDisabled,
    });
    return { checkbox, dialog, cancelBtn, confirmBtn, onConfirmed, onDisabled };
  }

  function triggerUserCheck(checkbox: HTMLInputElement) {
    checkbox.checked = true;
    checkbox.dispatchEvent(new Event('change', { bubbles: true }));
  }

  function triggerUserUncheck(checkbox: HTMLInputElement) {
    checkbox.checked = false;
    checkbox.dispatchEvent(new Event('change', { bubbles: true }));
  }

  it('opens confirmation dialog on enable, keeps checkbox unchecked until confirmed, and focuses Cancel', () => {
    const { checkbox, dialog, cancelBtn, onConfirmed } = setup();

    triggerUserCheck(checkbox);

    expect(checkbox.checked).toBe(false);
    expect(dialog.open || dialog.hasAttribute('open')).toBe(true);
    expect(document.activeElement).toBe(cancelBtn);
    expect(onConfirmed).not.toHaveBeenCalled();
  });

  it('keeps checkbox unchecked and restores focus when canceled via Cancel button, Escape, or backdrop click', () => {
    const { checkbox, dialog, cancelBtn, onConfirmed } = setup();

    // 1. Cancel button
    triggerUserCheck(checkbox);
    cancelBtn.click();
    expect(checkbox.checked).toBe(false);
    expect(dialog.open || dialog.hasAttribute('open')).toBe(false);
    expect(document.activeElement).toBe(checkbox);
    expect(onConfirmed).not.toHaveBeenCalled();

    // 2. Escape key
    triggerUserCheck(checkbox);
    dialog.dispatchEvent(new KeyboardEvent('keydown', { key: 'Escape', bubbles: true, cancelable: true }));
    expect(checkbox.checked).toBe(false);
    expect(dialog.open || dialog.hasAttribute('open')).toBe(false);
    expect(document.activeElement).toBe(checkbox);

    // 3. Backdrop click (target === dialog)
    triggerUserCheck(checkbox);
    dialog.dispatchEvent(new MouseEvent('click', { bubbles: true }));
    expect(checkbox.checked).toBe(false);
    expect(dialog.open || dialog.hasAttribute('open')).toBe(false);
    expect(document.activeElement).toBe(checkbox);
    expect(onConfirmed).not.toHaveBeenCalled();
  });

  it('enables checkbox after explicit confirmation and disables immediately without prompting', () => {
    const { checkbox, dialog, confirmBtn, onConfirmed, onDisabled } = setup();

    triggerUserCheck(checkbox);
    confirmBtn.click();

    expect(checkbox.checked).toBe(true);
    expect(dialog.open || dialog.hasAttribute('open')).toBe(false);
    expect(document.activeElement).toBe(checkbox);
    expect(onConfirmed).toHaveBeenCalledTimes(1);
    expect(onDisabled).not.toHaveBeenCalled();

    // Disabling does NOT open confirmation dialog and invokes onDisabled for auto-save.
    triggerUserUncheck(checkbox);
    expect(checkbox.checked).toBe(false);
    expect(dialog.open || dialog.hasAttribute('open')).toBe(false);
    expect(onConfirmed).toHaveBeenCalledTimes(1);
    expect(onDisabled).toHaveBeenCalledTimes(1);
  });

  it('does not open dialog on programmatic state hydration', () => {
    const { checkbox, dialog } = setup();
    checkbox.checked = true;
    expect(dialog.open || dialog.hasAttribute('open')).toBe(false);
  });

  it('ignores stale queued close event when reopened immediately after canceling', () => {
    const { checkbox, dialog, cancelBtn, confirmBtn, onConfirmed } = setup();

    // Open -> Cancel -> Reopen immediately before async native `close` event arrives
    triggerUserCheck(checkbox);
    cancelBtn.click();
    triggerUserCheck(checkbox);
    expect(dialog.open || dialog.hasAttribute('open')).toBe(true);
    expect(document.activeElement).toBe(cancelBtn);

    // Deliver stale queued `close` event from the previous dialog close while new dialog is open
    dialog.dispatchEvent(new Event('close'));
    expect(dialog.open || dialog.hasAttribute('open')).toBe(true);
    expect(document.activeElement).toBe(cancelBtn);

    // Confirming the newly opened dialog still succeeds cleanly
    confirmBtn.click();
    expect(checkbox.checked).toBe(true);
    expect(onConfirmed).toHaveBeenCalledTimes(1);
  });
});
