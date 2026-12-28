import fs from 'node:fs';
import path from 'node:path';
import zlib from 'node:zlib';

// Generates crisp, antialiased Fy1OTP brand PNG icons (blue rounded squircle + white shield/check mark)
// with zero external image dependencies so builds stay reproducible everywhere.

const SIZES = [16, 32, 48, 128];
const outDir = path.resolve(import.meta.dirname, 'icons');
fs.mkdirSync(outDir, { recursive: true });

function crc32(buf) {
  let c = 0xffffffff;
  for (let i = 0; i < buf.length; i++) {
    c ^= buf[i];
    for (let k = 0; k < 8; k++) {
      c = (c >>> 1) ^ (0xedb88320 & -(c & 1));
    }
  }
  return (c ^ 0xffffffff) >>> 0;
}

function pngChunk(type, data) {
  const typeBuf = Buffer.from(type, 'ascii');
  const len = Buffer.alloc(4);
  len.writeUInt32BE(data.length, 0);
  const body = Buffer.concat([typeBuf, data]);
  const crc = Buffer.alloc(4);
  crc.writeUInt32BE(crc32(body), 0);
  return Buffer.concat([len, body, crc]);
}

function encodePNG(width, height, rgba) {
  const sig = Buffer.from([137, 80, 78, 71, 13, 10, 26, 10]);
  const ihdr = Buffer.alloc(13);
  ihdr.writeUInt32BE(width, 0);
  ihdr.writeUInt32BE(height, 4);
  ihdr[8] = 8; // bit depth
  ihdr[9] = 6; // RGBA
  ihdr[10] = 0;
  ihdr[11] = 0;
  ihdr[12] = 0;

  const stride = width * 4;
  const raw = Buffer.alloc((stride + 1) * height);
  for (let y = 0; y < height; y++) {
    raw[y * (stride + 1)] = 0; // filter None
    rgba.copy(raw, y * (stride + 1) + 1, y * stride, (y + 1) * stride);
  }
  const idat = zlib.deflateSync(raw, { level: 9 });
  return Buffer.concat([
    sig,
    pngChunk('IHDR', ihdr),
    pngChunk('IDAT', idat),
    pngChunk('IEND', Buffer.alloc(0)),
  ]);
}

function sdRoundedBox(px, py, bx, by, r) {
  const qx = Math.abs(px) - bx + r;
  const qy = Math.abs(py) - by + r;
  return Math.hypot(Math.max(qx, 0), Math.max(qy, 0)) + Math.min(Math.max(qx, qy), 0) - r;
}

function sdSegment(px, py, ax, ay, bx, by) {
  const pax = px - ax;
  const pay = py - ay;
  const bax = bx - ax;
  const bay = by - ay;
  const h = Math.max(0, Math.min(1, (pax * bax + pay * bay) / (bax * bax + bay * bay)));
  return Math.hypot(pax - bax * h, pay - bay * h);
}

// Evaluate icon sample at normalized coords (u, v) in [-1, 1].
function sampleIcon(u, v) {
  // Rounded squircle background (#2563eb -> #1d4ed8 subtle vertical gradient)
  const bgDist = sdRoundedBox(u, v, 0.9, 0.9, 0.36);
  if (bgDist > 0.02) return [0, 0, 0, 0];

  const t = Math.max(0, Math.min(1, (v + 0.9) / 1.8));
  let r = 37 + (29 - 37) * t;
  let g = 99 + (78 - 99) * t;
  let b = 235 + (216 - 235) * t;
  let a = Math.max(0, Math.min(1, (0.015 - bgDist) / 0.035));

  // Crisp inner white shield outline + bold check mark (universal OTP/security visual)
  const shieldOutline = Math.abs(sdRoundedBox(u, v + 0.02, 0.52, 0.56, 0.24)) - 0.065;
  const dCheck1 = sdSegment(u, v, -0.24, 0.02, -0.05, 0.22);
  const dCheck2 = sdSegment(u, v, -0.05, 0.22, 0.28, -0.18);
  const checkDist = Math.min(dCheck1, dCheck2) - 0.085;
  const fgDist = Math.min(shieldOutline, checkDist);

  const fgAlpha = Math.max(0, Math.min(1, (0.015 - fgDist) / 0.035));
  if (fgAlpha > 0) {
    r = r * (1 - fgAlpha) + 255 * fgAlpha;
    g = g * (1 - fgAlpha) + 255 * fgAlpha;
    b = b * (1 - fgAlpha) + 255 * fgAlpha;
  }
  return [r, g, b, a * 255];
}

for (const size of SIZES) {
  const rgba = Buffer.alloc(size * size * 4);
  const ss = 4; // 4x4 supersampling for crisp edges even at 16px
  for (let y = 0; y < size; y++) {
    for (let x = 0; x < size; x++) {
      let sr = 0;
      let sg = 0;
      let sb = 0;
      let sa = 0;
      for (let sy = 0; sy < ss; sy++) {
        for (let sx = 0; sx < ss; sx++) {
          const u = ((x + (sx + 0.5) / ss) / size) * 2 - 1;
          const v = ((y + (sy + 0.5) / ss) / size) * 2 - 1;
          const [r, g, b, a] = sampleIcon(u, v);
          sr += r * a;
          sg += g * a;
          sb += b * a;
          sa += a;
        }
      }
      const idx = (y * size + x) * 4;
      const outA = sa / (ss * ss);
      if (outA > 0.5) {
        rgba[idx] = Math.round(sr / sa);
        rgba[idx + 1] = Math.round(sg / sa);
        rgba[idx + 2] = Math.round(sb / sa);
        rgba[idx + 3] = Math.round(outA);
      }
    }
  }
  fs.writeFileSync(path.join(outDir, `icon${size}.png`), encodePNG(size, size, rgba));
}

console.log(`Generated Fy1OTP extension icons (${SIZES.join(', ')}px) in ${outDir}`);
