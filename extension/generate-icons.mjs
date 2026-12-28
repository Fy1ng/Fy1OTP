import fs from 'node:fs';
import path from 'node:path';

// Syncs canonical Fy1OTP brand PNG icons (16, 32, 48, 128px) exported from
// assets/brand/logo.svg into extension/icons/ so all surfaces stay 100% consistent.

const SIZES = [16, 32, 48, 128];
const outDir = path.resolve(import.meta.dirname, 'icons');
const brandExportDir = path.resolve(import.meta.dirname, '../assets/brand/exports');

fs.mkdirSync(outDir, { recursive: true });

for (const size of SIZES) {
  const src = path.join(brandExportDir, `icon-${size}.png`);
  const dst = path.join(outDir, `icon${size}.png`);
  if (!fs.existsSync(src)) {
    throw new Error(`Missing canonical brand icon export: ${src}`);
  }
  fs.copyFileSync(src, dst);
}

console.log(`Synced Fy1OTP brand extension icons (${SIZES.join(', ')}px) to ${outDir}`);
