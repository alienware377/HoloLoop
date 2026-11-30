'use strict';
// Depth curve: a curves-style remap of the video's depth, applied before the hologram is drawn.
// Nine dots sit at depth 0, 12.5, 25 ... 100 %, where 0 is the farthest (black) and 100 the nearest
// (white) AFTER the depth has been flipped, so black always means far. Each dot says what depth that
// tone comes out as. Stored as whole per mille, 0..1000, so the identity is exact:
// 0, 125, 250, 375, 500, 625, 750, 875, 1000. The curve is non-decreasing, so near and far never swap.
// Same maths as DepthCurve.kt on the phone; the maths is in doubles on both sides.

const DC_N = 9;
const DC_TOP = 1000;
const DC_LUT = 1024;                                    // entries of the lookup the shaders read
const DC_IDENTITY = Object.freeze(Array.from({ length: DC_N }, (_, i) => i * 125));

// Ready-made curves: [name, nine dots]. The first is the identity.
const DC_PRESETS = Object.freeze([
  ['None', DC_IDENTITY],
  ['Closer background', [250, 285, 330, 395, 490, 620, 750, 875, 1000]],
  ['Deeper background', [0, 55, 130, 235, 380, 555, 750, 875, 1000]],
  ['Flatter far, deeper person', [0, 40, 80, 120, 170, 330, 560, 780, 1000]],
  ['More depth up close', [0, 100, 200, 290, 370, 440, 530, 710, 1000]],
  ['Less pop up close', [0, 130, 260, 385, 510, 620, 700, 760, 800]],
]);

// The nine dots in words, farthest first.
const DC_NAMES = Object.freeze(['Black end (farthest)', 'Very far', 'Far', 'Far middle', 'Middle', 'Near middle', 'Near', 'Very near', 'White end (nearest)']);

// The depth curve block of the look settings: { on, pts }. A missing or broken one is the flat curve, off.
const dcCleanLook = (o) => ({ on: !!(o && o.on), pts: dcClean(o && o.pts) });

const dcIsIdentity = (p) => Array.isArray(p) && p.length === DC_N && p.every((v, i) => v === DC_IDENTITY[i]);
const dcActive = (on, p) => !!on && !dcIsIdentity(p);

// Whatever came in (a settings file, the phone) as nine whole numbers 0..1000 that never go down.
// Anything that is not nine numbers is the identity.
function dcClean(p) {
  if (!Array.isArray(p) || p.length !== DC_N) return DC_IDENTITY.slice();
  const out = [];
  let top = 0;
  for (let i = 0; i < DC_N; i++) {
    const n = Number(p[i]);
    if (!Number.isFinite(n)) return DC_IDENTITY.slice();
    top = Math.max(top, Math.min(DC_TOP, Math.max(0, Math.round(n))));
    out.push(top);
  }
  return out;
}

// Dot [i] moved to [v]. Dots it passes are pushed along (a dot to the right never ends below it, one to
// the left never above it), every other dot stays where it is.
function dcWithPoint(p, i, v) {
  const out = dcClean(p);
  const x = Math.min(DC_TOP, Math.max(0, Math.round(v)));
  out[i] = x;
  for (let j = i + 1; j < DC_N; j++) if (out[j] < x) out[j] = x;
  for (let j = i - 1; j >= 0; j--) if (out[j] > x) out[j] = x;
  return out;
}

// Slopes (per unit of depth) for a monotone cubic through the dots (Fritsch and Carlson), so the curve
// stays between its dots and never swings past them.
function dcTangents(y) {
  const n = y.length, h = 1 / (n - 1);
  const d = new Array(n - 1), m = new Array(n);
  for (let k = 0; k < n - 1; k++) d[k] = (y[k + 1] - y[k]) / h;
  m[0] = d[0]; m[n - 1] = d[n - 2];
  for (let k = 1; k < n - 1; k++) m[k] = d[k - 1] * d[k] <= 0 ? 0 : (d[k - 1] + d[k]) * 0.5;
  for (let k = 0; k < n - 1; k++) {
    if (d[k] === 0) { m[k] = 0; m[k + 1] = 0; continue; }
    const a = m[k] / d[k], b = m[k + 1] / d[k];
    const s = a * a + b * b;
    if (s > 9) {
      const t = 3 / Math.sqrt(s);
      m[k] = t * a * d[k]; m[k + 1] = t * b * d[k];
    }
  }
  return m;
}

// The curve through [p] at depth [x] (0..1), 0..1.
function dcAt(p, x) {
  const y = dcClean(p).map((v) => v / DC_TOP);
  return dcEval(y, dcTangents(y), x);
}
function dcEval(y, m, x) {
  const n = y.length, h = 1 / (n - 1);
  const xc = Math.min(1, Math.max(0, x));
  const k = Math.min(n - 2, Math.floor(xc / h));
  const t = (xc - k * h) / h;
  const t2 = t * t, t3 = t2 * t;
  const v = (2 * t3 - 3 * t2 + 1) * y[k] + (t3 - 2 * t2 + t) * h * m[k] + (-2 * t3 + 3 * t2) * y[k + 1] + (t3 - t2) * h * m[k + 1];
  return Math.min(1, Math.max(0, v));
}

// The curve as the lookup the shaders read: DC_LUT entries, entry i = the curve at i / (DC_LUT - 1).
function dcLut(p) {
  const y = dcClean(p).map((v) => v / DC_TOP), m = dcTangents(y);
  const out = new Float32Array(DC_LUT);
  for (let i = 0; i < DC_LUT; i++) out[i] = dcEval(y, m, i / (DC_LUT - 1));
  return out;
}

const DEPTHCURVE = { DC_N, DC_TOP, DC_LUT, DC_IDENTITY, DC_PRESETS, DC_NAMES, dcIsIdentity, dcActive, dcClean, dcCleanLook, dcWithPoint, dcTangents, dcAt, dcLut };
if (typeof module !== 'undefined') module.exports = DEPTHCURVE;
else window.HOLO_DEPTHCURVE = DEPTHCURVE;
