import esbuild from 'esbuild';
import fs from 'node:fs';
import path from 'node:path';
import { buildExtensionManifest } from './manifest-builder.mjs';

const root = import.meta.dirname;
const distChromium = path.join(root, 'dist');
const distFirefox = path.join(root, 'dist-firefox');

for (const outDir of [distChromium, distFirefox]) {
  fs.rmSync(outDir, { recursive: true, force: true });
  fs.mkdirSync(path.join(outDir, 'icons'), { recursive: true });
}

const common = {
  bundle: true,
  sourcemap: false,
  target: ['chrome116', 'edge116', 'firefox140'],
  legalComments: 'none',
  minify: false,
};

await Promise.all([
  // MV3 background entry (Service Worker in Chromium, Event Page ES module in Firefox)
  esbuild.build({
    ...common,
    entryPoints: [path.join(root, 'src/background/index.ts')],
    outfile: path.join(distChromium, 'background.js'),
    format: 'esm',
  }),
  // Content script MUST be self-contained classic IIFE for MV3 all_frames injection
  esbuild.build({
    ...common,
    entryPoints: [path.join(root, 'src/content/index.ts')],
    outfile: path.join(distChromium, 'content.js'),
    format: 'iife',
  }),
  // Popup UI
  esbuild.build({
    ...common,
    entryPoints: [path.join(root, 'src/popup/popup.ts')],
    outfile: path.join(distChromium, 'popup.js'),
    format: 'esm',
  }),
  // Options UI
  esbuild.build({
    ...common,
    entryPoints: [path.join(root, 'src/options/options.ts')],
    outfile: path.join(distChromium, 'options.js'),
    format: 'esm',
  }),
  // First-install Onboarding Welcome UI
  esbuild.build({
    ...common,
    entryPoints: [path.join(root, 'src/welcome/welcome.ts')],
    outfile: path.join(distChromium, 'welcome.js'),
    format: 'esm',
  }),
  // Trusted Offscreen Document (Chromium-only MV3 background clipboard writer)
  esbuild.build({
    ...common,
    entryPoints: [path.join(root, 'src/offscreen/offscreen.ts')],
    outfile: path.join(distChromium, 'offscreen.js'),
    format: 'iife',
  }),
]);

// Copy shared static assets & compiled bundles to Chromium + Firefox output directories
const sharedStaticFiles = [
  ['src/popup/popup.html', 'popup.html'],
  ['src/popup/popup.css', 'popup.css'],
  ['src/options/options.html', 'options.html'],
  ['src/options/options.css', 'options.css'],
  ['src/welcome/welcome.html', 'welcome.html'],
  ['src/welcome/welcome.css', 'welcome.css'],
];

for (const [srcRel, dstName] of sharedStaticFiles) {
  fs.copyFileSync(path.join(root, srcRel), path.join(distChromium, dstName));
  fs.copyFileSync(path.join(root, srcRel), path.join(distFirefox, dstName));
}

const sharedBundles = ['background.js', 'content.js', 'popup.js', 'options.js', 'welcome.js'];
for (const bundleName of sharedBundles) {
  fs.copyFileSync(path.join(distChromium, bundleName), path.join(distFirefox, bundleName));
}

// Chromium-only offscreen HTML
fs.copyFileSync(path.join(root, 'src/offscreen/offscreen.html'), path.join(distChromium, 'offscreen.html'));

// Copy PNG icons to both targets
for (const name of fs.readdirSync(path.join(root, 'icons'))) {
  if (name.endsWith('.png')) {
    fs.copyFileSync(path.join(root, 'icons', name), path.join(distChromium, 'icons', name));
    fs.copyFileSync(path.join(root, 'icons', name), path.join(distFirefox, 'icons', name));
  }
}

// Copy WebExtension _locales (en + zh_CN) to both targets
const localesSrc = path.join(root, '_locales');
if (fs.existsSync(localesSrc)) {
  for (const localeDir of fs.readdirSync(localesSrc, { withFileTypes: true })) {
    if (!localeDir.isDirectory()) continue;
    const msgSrc = path.join(localesSrc, localeDir.name, 'messages.json');
    if (!fs.existsSync(msgSrc)) continue;
    for (const outDir of [distChromium, distFirefox]) {
      const dstLocaleDir = path.join(outDir, '_locales', localeDir.name);
      fs.mkdirSync(dstLocaleDir, { recursive: true });
      fs.copyFileSync(msgSrc, path.join(dstLocaleDir, 'messages.json'));
    }
  }
}

// Write target-specific MV3 manifests
const baseManifest = JSON.parse(fs.readFileSync(path.join(root, 'manifest.json'), 'utf8'));
const chromiumManifest = buildExtensionManifest(baseManifest, 'chromium');
const firefoxManifest = buildExtensionManifest(baseManifest, 'firefox');

fs.writeFileSync(
  path.join(distChromium, 'manifest.json'),
  `${JSON.stringify(chromiumManifest, null, 2)}\n`,
  'utf8'
);
fs.writeFileSync(
  path.join(distFirefox, 'manifest.json'),
  `${JSON.stringify(firefoxManifest, null, 2)}\n`,
  'utf8'
);

console.log(`Built Fy1OTP MV3 extensions:\n  Chromium: ${distChromium}\n  Firefox:  ${distFirefox}`);
