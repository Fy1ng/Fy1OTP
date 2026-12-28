import esbuild from 'esbuild';
import fs from 'node:fs';
import path from 'node:path';

const root = import.meta.dirname;
const dist = path.join(root, 'dist');

fs.rmSync(dist, { recursive: true, force: true });
fs.mkdirSync(path.join(dist, 'icons'), { recursive: true });

const common = {
  bundle: true,
  sourcemap: false,
  target: ['chrome116', 'edge116'],
  legalComments: 'none',
  minify: false,
};

await Promise.all([
  // MV3 Service Worker (ES module)
  esbuild.build({
    ...common,
    entryPoints: [path.join(root, 'src/background/index.ts')],
    outfile: path.join(dist, 'background.js'),
    format: 'esm',
  }),
  // Content script MUST be self-contained classic IIFE for MV3 all_frames injection
  esbuild.build({
    ...common,
    entryPoints: [path.join(root, 'src/content/index.ts')],
    outfile: path.join(dist, 'content.js'),
    format: 'iife',
  }),
  // Popup UI
  esbuild.build({
    ...common,
    entryPoints: [path.join(root, 'src/popup/popup.ts')],
    outfile: path.join(dist, 'popup.js'),
    format: 'esm',
  }),
  // Options UI
  esbuild.build({
    ...common,
    entryPoints: [path.join(root, 'src/options/options.ts')],
    outfile: path.join(dist, 'options.js'),
    format: 'esm',
  }),
  // Trusted Offscreen Document (MV3 background clipboard writer — classic sync IIFE so listener binds before createDocument resolves)
  esbuild.build({
    ...common,
    entryPoints: [path.join(root, 'src/offscreen/offscreen.ts')],
    outfile: path.join(dist, 'offscreen.js'),
    format: 'iife',
  }),
]);

// Copy static assets
fs.copyFileSync(path.join(root, 'manifest.json'), path.join(dist, 'manifest.json'));
fs.copyFileSync(path.join(root, 'src/popup/popup.html'), path.join(dist, 'popup.html'));
fs.copyFileSync(path.join(root, 'src/popup/popup.css'), path.join(dist, 'popup.css'));
fs.copyFileSync(path.join(root, 'src/options/options.html'), path.join(dist, 'options.html'));
fs.copyFileSync(path.join(root, 'src/options/options.css'), path.join(dist, 'options.css'));
fs.copyFileSync(path.join(root, 'src/offscreen/offscreen.html'), path.join(dist, 'offscreen.html'));

for (const name of fs.readdirSync(path.join(root, 'icons'))) {
  if (name.endsWith('.png')) {
    fs.copyFileSync(path.join(root, 'icons', name), path.join(dist, 'icons', name));
  }
}

console.log(`Built Fy1OTP MV3 extension to ${dist}`);
