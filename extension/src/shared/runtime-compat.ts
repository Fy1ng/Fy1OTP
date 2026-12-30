/**
 * Cross-browser runtime helpers shared by Chromium MV3 (Service Worker)
 * and Firefox MV3 (Event Page) background contexts.
 */

const ALLOWED_EXTENSION_SCHEMES = ['chrome-extension://', 'moz-extension://'] as const;

export interface SenderLike {
  id?: string;
  url?: string;
}

/**
 * Verifies that an incoming runtime message originates from a trusted extension page
 * (Popup / Options / Background) belonging to THIS extension across both Chromium and Firefox.
 *
 * Note: In Firefox, `sender.id` is the Gecko add-on ID (e.g. `fy1otp@fy1ng.dev`), whereas
 * `chrome.runtime.getURL('')` resolves to `moz-extension://<internal-uuid>/`. Validating against
 * `runtimeBaseUrl` avoids hardcoding `chrome-extension://${runtimeId}/`.
 */
export function isTrustedExtensionSender(
  sender: SenderLike | null | undefined,
  runtimeId: string | undefined,
  runtimeBaseUrl: string | undefined
): boolean {
  if (!sender || !runtimeId || sender.id !== runtimeId) return false;
  if (typeof sender.url !== 'string' || !sender.url) return false;
  if (typeof runtimeBaseUrl !== 'string' || !runtimeBaseUrl) return false;

  const lowerBase = runtimeBaseUrl.toLowerCase();
  const matchedScheme = ALLOWED_EXTENSION_SCHEMES.find((scheme) => lowerBase.startsWith(scheme));
  if (!matchedScheme) return false;

  const normalizedBase = runtimeBaseUrl.endsWith('/') ? runtimeBaseUrl : `${runtimeBaseUrl}/`;
  // Ensure there is a non-empty extension host between scheme and trailing slash.
  const hostPart = normalizedBase.slice(matchedScheme.length, -1);
  if (!hostPart || hostPart.includes('/')) return false;

  return sender.url.startsWith(normalizedBase);
}

export interface DirectClipboardDeps {
  writeText?: (text: string) => Promise<void>;
  document?: Document | null;
}

/**
 * Writes text to clipboard directly from a DOM-capable extension context
 * (e.g. Firefox MV3 Event Page where `chrome.offscreen` does not exist).
 * Any temporary textarea buffer is always wiped before removal to preserve zero-OTP-residue hygiene.
 */
export async function copyTextDirectlyInContext(
  text: string,
  deps?: DirectClipboardDeps
): Promise<boolean> {
  if (!text) return false;

  const writeText =
    deps?.writeText ??
    (typeof navigator !== 'undefined' && navigator.clipboard?.writeText
      ? (value: string) => navigator.clipboard.writeText(value)
      : undefined);

  if (writeText) {
    try {
      await writeText(text);
      return true;
    } catch {
      // Fall through to DOM execCommand fallback if a Document is available.
    }
  }

  const doc = deps && 'document' in deps ? deps.document : typeof document !== 'undefined' ? document : null;
  if (!doc?.body || typeof doc.createElement !== 'function' || typeof doc.execCommand !== 'function') {
    return false;
  }

  const textarea = doc.createElement('textarea');
  textarea.value = text;
  textarea.setAttribute('aria-hidden', 'true');
  textarea.style.position = 'fixed';
  textarea.style.opacity = '0';
  textarea.style.pointerEvents = 'none';
  doc.body.appendChild(textarea);
  try {
    textarea.focus();
    textarea.select();
    return Boolean(doc.execCommand('copy'));
  } catch {
    return false;
  } finally {
    textarea.value = '';
    textarea.remove();
  }
}
