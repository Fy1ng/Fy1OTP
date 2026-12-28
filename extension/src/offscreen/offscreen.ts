interface OffscreenCopyMessage {
  target?: string;
  type?: string;
  text?: string;
}

async function writeClipboardTrusted(text: string): Promise<boolean> {
  const buf = document.getElementById('clip-buf') as HTMLTextAreaElement | null;
  if (buf) {
    buf.value = text;
    buf.focus();
    buf.select();
    try {
      if (document.execCommand('copy')) {
        buf.value = '';
        return true;
      }
    } catch {
      // Fallback below
    } finally {
      buf.value = '';
    }
  }
  try {
    await navigator.clipboard.writeText(text);
    return true;
  } catch {
    return false;
  }
}

chrome.runtime.onMessage.addListener((msg: OffscreenCopyMessage, sender, sendResponse) => {
  if (sender.id !== chrome.runtime.id) {
    return;
  }
  if (msg?.target !== 'offscreen' || msg?.type !== 'OFFSCREEN_COPY' || typeof msg.text !== 'string') {
    return;
  }
  void writeClipboardTrusted(msg.text).then((ok) => {
    sendResponse({ ok });
  });
  return true;
});
