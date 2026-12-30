export const FIREFOX_GECKO_ID: string;
export const FIREFOX_STRICT_MIN_VERSION: string;

export type ExtensionBuildTarget = 'chromium' | 'firefox';

export function buildExtensionManifest<T extends Record<string, any>>(
  baseManifest: T,
  target: ExtensionBuildTarget
): Record<string, any>;
