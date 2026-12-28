export interface SpamConfirmElements {
  checkbox: HTMLInputElement;
  dialog: HTMLDialogElement;
  cancelBtn: HTMLButtonElement;
  confirmBtn: HTMLButtonElement;
  onConfirmed?: () => void;
  onDisabled?: () => void;
}

/**
 * Enforces an explicit secondary confirmation modal whenever the user attempts
 * to enable spam-folder OTP autofill (unchecked -> checked).
 * Disabling (checked -> unchecked) takes effect immediately without prompting.
 * Canceling via button, backdrop click, or Escape always keeps the checkbox unchecked
 * and returns focus cleanly to the checkbox.
 */
export function wireSpamAutofillConfirmation(els: SpamConfirmElements): () => void {
  const { checkbox, dialog, cancelBtn, confirmBtn, onConfirmed, onDisabled } = els;
  let pendingConfirm = false;

  const isOpen = (): boolean => dialog.open || dialog.hasAttribute('open');

  const openModal = (): void => {
    if (isOpen()) return;
    pendingConfirm = true;
    if (typeof dialog.showModal === 'function') {
      dialog.showModal();
    } else {
      dialog.setAttribute('open', '');
    }
    // Place initial focus on the safe Cancel action so an accidental Enter never opts in.
    cancelBtn.focus();
  };

  const closeModal = (confirmed: boolean): void => {
    pendingConfirm = false;
    checkbox.checked = confirmed;
    if (typeof dialog.close === 'function' && dialog.open) {
      dialog.close(confirmed ? 'confirm' : 'cancel');
    } else {
      dialog.removeAttribute('open');
    }
    checkbox.focus();
    if (confirmed) {
      onConfirmed?.();
    }
  };

  const onCheckboxChange = (): void => {
    if (!checkbox.checked) {
      // Turning OFF requires no confirmation.
      onDisabled?.();
      return;
    }
    // Revert immediately until user explicitly confirms inside the dialog.
    checkbox.checked = false;
    openModal();
  };

  const onCancelClick = (): void => {
    closeModal(false);
  };

  const onConfirmClick = (): void => {
    closeModal(true);
  };

  const onDialogCancel = (ev: Event): void => {
    ev.preventDefault();
    closeModal(false);
  };

  const onDialogClick = (ev: MouseEvent): void => {
    // Clicking the native <dialog> backdrop (outside inner .dialog-panel) dismisses safely.
    if (ev.target === dialog) {
      closeModal(false);
    }
  };

  const onDialogKeyDown = (ev: KeyboardEvent): void => {
    if (ev.key === 'Escape' && isOpen()) {
      ev.preventDefault();
      closeModal(false);
    }
  };

  const onDialogClose = (): void => {
    // Ignore stale async `close` events if a new confirmation dialog is already open.
    if (!isOpen() && pendingConfirm) {
      pendingConfirm = false;
      checkbox.checked = false;
      checkbox.focus();
    }
  };

  checkbox.addEventListener('change', onCheckboxChange);
  cancelBtn.addEventListener('click', onCancelClick);
  confirmBtn.addEventListener('click', onConfirmClick);
  dialog.addEventListener('cancel', onDialogCancel);
  dialog.addEventListener('click', onDialogClick);
  dialog.addEventListener('keydown', onDialogKeyDown);
  dialog.addEventListener('close', onDialogClose);

  return () => {
    checkbox.removeEventListener('change', onCheckboxChange);
    cancelBtn.removeEventListener('click', onCancelClick);
    confirmBtn.removeEventListener('click', onConfirmClick);
    dialog.removeEventListener('cancel', onDialogCancel);
    dialog.removeEventListener('click', onDialogClick);
    dialog.removeEventListener('keydown', onDialogKeyDown);
    dialog.removeEventListener('close', onDialogClose);
  };
}
