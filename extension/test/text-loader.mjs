import fs from 'node:fs';
import path from 'node:path';

const extRoot = path.resolve(import.meta.dirname, '..');

/**
 * @param {string} relPath
 * @returns {string}
 */
export function readExtensionTextFile(relPath) {
  return fs.readFileSync(path.join(extRoot, relPath), 'utf8');
}
