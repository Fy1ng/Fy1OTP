export interface ClientPresenceFrame {
  type: 'client.presence';
  clientType: 'browser_extension';
  browserFamily: string;
  browserFocused: boolean;
  activeTabHasOtpField: boolean;
}

/**
 * Normalizes navigator.userAgent into the browser family token matched by Fy1OTP Desktop's Win32 foreground guard.
 */
export function detectBrowserFamily(userAgent: string): string {
  const ua = String(userAgent || '');
  if (!ua) return '';
  if (/\bEdg(?:A|iOS)?\//i.test(ua)) return 'edge';
  if (/\bOPR\//i.test(ua) || /\bOpera\//i.test(ua)) return 'opera';
  if (/\bVivaldi\//i.test(ua)) return 'vivaldi';
  if (/\bFirefox\//i.test(ua)) return 'firefox';
  if (/\bBrave\b/i.test(ua)) return 'brave';
  if (/\bChrome\//i.test(ua)) return 'chrome';
  return '';
}

export function isWindowActivelyFocused(
  win: { focused?: boolean; state?: string } | null | undefined
): boolean {
  if (!win) return false;
  if (!win.focused) return false;
  if (win.state === 'minimized') return false;
  return true;
}

export function buildClientPresenceFrame(
  browserFamily: string,
  browserFocused: boolean,
  activeTabHasOtpField: boolean
): ClientPresenceFrame {
  const focused = Boolean(browserFocused);
  return {
    type: 'client.presence',
    clientType: 'browser_extension',
    browserFamily,
    browserFocused: focused,
    activeTabHasOtpField: focused && Boolean(activeTabHasOtpField),
  };
}

/**
 * Prevents a stale document's delayed cleanup/error from removing a newer navigation's tracked frame entry.
 */
export function canMutateTrackedFrame(
  existingDocumentId: string | undefined,
  incomingDocumentId: string | undefined
): boolean {
  if (!existingDocumentId || !incomingDocumentId) {
    return true;
  }
  return existingDocumentId === incomingDocumentId;
}
