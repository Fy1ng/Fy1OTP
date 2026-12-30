/**
 * Pure MV3 manifest builder shared by `extension/build.mjs` and Vitest tests.
 * Produces clean, warning-free manifests for Chromium (Chrome/Edge) and Firefox (Gecko).
 */

export const FIREFOX_GECKO_ID = 'fy1otp@fy1ng.dev';
export const FIREFOX_STRICT_MIN_VERSION = '140.0';

/**
 * @param {Record<string, any>} baseManifest
 * @param {'chromium' | 'firefox'} target
 * @returns {Record<string, any>}
 */
export function buildExtensionManifest(baseManifest, target) {
  const clone = structuredClone(baseManifest);

  if (target === 'chromium') {
    return clone;
  }

  if (target !== 'firefox') {
    throw new Error(`Unsupported extension target: ${String(target)}`);
  }

  const swPath = clone.background?.service_worker;
  if (typeof swPath !== 'string' || !swPath.trim()) {
    throw new Error('Base manifest must define background.service_worker');
  }

  const bgType = clone.background?.type;
  clone.background = {
    scripts: [swPath],
    ...(bgType ? { type: bgType } : {}),
  };

  if (Array.isArray(clone.permissions)) {
    clone.permissions = clone.permissions.filter((perm) => perm !== 'offscreen');
  }

  clone.browser_specific_settings = {
    gecko: {
      id: FIREFOX_GECKO_ID,
      strict_min_version: FIREFOX_STRICT_MIN_VERSION,
      data_collection_permissions: {
        required: ['none'],
      },
    },
  };

  return clone;
}
