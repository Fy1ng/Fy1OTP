import type { ConnectionState } from './types';

/**
 * Canonical 4-state status indicator shared across desktop tray and browser extension
 * (inline trigger pill + toolbar action icon).
 *
 * Priority mirrors server/internal/desktop/trayicon.go ComputeTrayStatus:
 * disconnected (red) > unread (warm orange) > warning (amber) > online (brand sky blue).
 */
export type ExtensionIndicatorStatus = 'online' | 'unread' | 'warning' | 'disconnected';

export function resolveExtensionIndicatorStatus(
  connectionState: ConnectionState,
  unreadCount: number
): ExtensionIndicatorStatus {
  if (connectionState === 'disconnected') {
    return 'disconnected';
  }
  if (unreadCount > 0) {
    return 'unread';
  }
  if (
    connectionState === 'connecting' ||
    connectionState === 'auth_required' ||
    connectionState === 'permission_required'
  ) {
    return 'warning';
  }
  return 'online';
}

/**
 * Canonical icon paths inside dist/ and dist-firefox/ matching the 4-state dark-squircle
 * extension toolbar icons (same dark-polarity Scheme A dot colors as desktop system tray).
 */
export function getActionIconPaths(status: ExtensionIndicatorStatus): Record<16 | 32 | 48, string> {
  if (status === 'online') {
    return {
      16: 'icons/icon16.png',
      32: 'icons/icon32.png',
      48: 'icons/icon48.png',
    };
  }
  return {
    16: `icons/icon-${status}-16.png`,
    32: `icons/icon-${status}-32.png`,
    48: `icons/icon-${status}-48.png`,
  };
}
