'use strict';
// Wide videos made of two or three side-by-side tall copies of the same picture (a
// vertical video posted to a wide format, with zoomed-in copies filling the sides).
// Turning or fitting that shows every copy at once; showing only the copy with the
// most view in it is what the person filming meant.
//
// Looks at ~40 frames spread through the video:
//   seams  : columns where nearly every row jumps in brightness, in most frames
//   copies : the parts between seams share their colours and get brighter and
//            darker together over time
//   widest : the copy where faces (or bodies) look smallest for its height, else the
//            sharpest picture, else the biggest part
const { FFMPEG, spawn } = require('./media');

const W = 480;                   // analysis width of the colour picture
const SAMPLES = 40;
const DARK = 26;

function grab(file, t, rgbd, H) {
  const vf = `${rgbd ? 'crop=iw/2:ih:0:0,' : ''}scale=${W}:${H}:flags=area,format=rgb24`;
  const args = ['-hide_banner', '-v', 'error', ...(t > 0 ? ['-ss', t.toFixed(2)] : []), '-i', file, '-an', '-sn', '-frames:v', '1', '-vf', vf, '-f', 'rawvideo', 'pipe:1'];
  return new Promise((resolve) => {
    const p = spawn(FFMPEG, args, { windowsHide: true });
    const out = [];
    p.stdout.on('data', (b) => out.push(b));
    p.on('error', () => resolve(null));
    p.on('close', () => { const b = Buffer.concat(out); resolve(b.length >= W * H * 3 ? b.subarray(0, W * H * 3) : null); });
  });
}

function pearson(a, b) {
  const n = a.length; let ma = 0, mb = 0;
  for (let i = 0; i < n; i++) { ma += a[i]; mb += b[i]; }
  ma /= n; mb /= n;
  let ab = 0, aa = 0, bb = 0;
  for (let i = 0; i < n; i++) { const x = a[i] - ma, y = b[i] - mb; ab += x * y; aa += x * x; bb += y * y; }
  return { r: aa > 0 && bb > 0 ? ab / Math.sqrt(aa * bb) : 0, sa: Math.sqrt(aa / n), sb: Math.sqrt(bb / n) };
}

const median = (v) => { if (!v.length) return null; const s = [...v].sort((a, b) => a - b); return s[s.length >> 1]; };

/**
 * Finds the copies in pictures already decoded at W x H (colour only, rgb24).
 * frames: [{ rgb }]. Returns the panels found (pixel columns/rows at W x H), or a reason.
 */
function splitPanels(frames, H, colorAspect) {
  const N = frames.length;
  const lumas = frames.map(({ rgb }) => {
    const L = new Float32Array(W * H);
    for (let i = 0, j = 0; i < W * H; i++, j += 3) L[i] = 0.299 * rgb[j] + 0.587 * rgb[j + 1] + 0.114 * rgb[j + 2];
    return L;
  });
  // brightest value per pixel over all frames: black bars stay dark
  const maxImg = new Float32Array(W * H);
  for (const L of lumas) for (let i = 0; i < W * H; i++) if (L[i] > maxImg[i]) maxImg[i] = L[i];
  const trim = (a, b, c, d) => {          // bars inside columns a..b, rows c..d
    const colMax = (x) => { let m = 0; for (let y = c; y <= d; y++) m = Math.max(m, maxImg[y * W + x]); return m; };
    const rowMax = (y) => { let m = 0; for (let x = a; x <= b; x++) m = Math.max(m, maxImg[y * W + x]); return m; };
    let x0 = a, x1 = b, y0 = c, y1 = d;
    while (x0 < a + (b - a) / 3 && colMax(x0) < DARK) x0++;
    while (x1 > b - (b - a) / 3 && colMax(x1) < DARK) x1--;
    while (y0 < c + (d - c) / 3 && rowMax(y0) < DARK) y0++;
    while (y1 > d - (d - c) / 3 && rowMax(y1) < DARK) y1--;
    return { x0, x1, y0, y1 };
  };
  const all = trim(0, W - 1, 0, H - 1), cw = all.x1 - all.x0 + 1;

  // seams: share of frames where most rows jump across the column (x-1 vs x+1, so a seam
  // falling between two columns after scaling still shows)
  const seamFrames = new Float32Array(W), seamStrength = new Float32Array(W);
  for (const L of lumas) {
    const frac = new Float32Array(W);
    for (let x = all.x0 + 1; x < all.x1; x++) {
      let k = 0, n = 0;
      for (let y = all.y0; y <= all.y1; y++) { n++; if (Math.abs(L[y * W + x + 1] - L[y * W + x - 1]) > 14) k++; }
      frac[x] = k / n;
    }
    for (let x = all.x0 + 1; x < all.x1; x++) {
      const m = Math.max(frac[x - 1], frac[x], frac[x + 1]);
      seamStrength[x] += m / N;
      if (m >= 0.45) seamFrames[x]++;
    }
  }
  const edge = Math.round(0.12 * cw), sep = Math.round(0.12 * cw);
  const cands = [];
  // a seam stands far above every other column (real edges move about and come and go)
  const sorted = Array.from(seamStrength.subarray(all.x0 + 1, all.x1)).sort((a, b) => a - b);
  const p90 = sorted[Math.floor(sorted.length * 0.9)] || 0;
  for (let x = all.x0 + edge; x <= all.x1 - edge; x++) {
    if (seamStrength[x] >= 0.4 && seamStrength[x] >= 1.8 * p90 && seamFrames[x] / N >= 0.4) cands.push([x, seamStrength[x]]);
  }
  cands.sort((a, b) => b[1] - a[1]);
  const top = [];
  for (const [x] of cands) { if (top.every((s) => Math.abs(s - x) >= sep)) top.push(x); if (top.length >= 2) break; }
  if (!top.length) return { why: 'no seams' };
  // three copies (the two strongest seams), else two (the strongest)
  let last = null;
  for (const seams of top.length > 1 ? [[...top].sort((a, b) => a - b), [top[0]]] : [[top[0]]]) {
    const r = layout(seams);
    if (r.panels && !r.why) return r;
    last = r;
  }
  return last;

  function layout(seams) {
  const bounds = [all.x0, ...seams, all.x1 + 1];
  const panels = [];
  for (let i = 0; i + 1 < bounds.length; i++) {
    const a = bounds[i] + (i ? 2 : 0), b = bounds[i + 1] - (i + 2 < bounds.length ? 2 : 1);
    const p = trim(a, b, all.y0, all.y1);
    p.w = p.x1 - p.x0 + 1; p.h = p.y1 - p.y0 + 1;
    p.aspect = (p.w / W) * colorAspect / (p.h / H);
    panels.push(p);
  }
  if (panels.some((p) => p.w < 0.15 * cw)) return { why: 'a part too thin' };
  if (panels.some((p) => p.aspect > 1.3)) return { why: 'a part is wide, not tall' };

  // the same picture? colours (4x4x4 histogram) and brightness over time
  for (const p of panels) {
    p.hist = frames.map(({ rgb }) => {
      const h = new Float32Array(64); let n = 0;
      for (let y = p.y0; y <= p.y1; y += 2) for (let x = p.x0; x <= p.x1; x += 2) {
        const j = (y * W + x) * 3; h[((rgb[j] >> 6) << 4) | ((rgb[j + 1] >> 6) << 2) | (rgb[j + 2] >> 6)]++; n++;
      }
      return h.map((v) => v / n);
    });
    // brightness over time, whole and per half (a stream overlay can cover one half of one copy)
    const meanOf = (ya, yb) => lumas.map((L) => { let s = 0, n = 0; for (let y = ya; y <= yb; y += 2) for (let x = p.x0; x <= p.x1; x += 2) { s += L[y * W + x]; n++; } return s / Math.max(1, n); });
    const ym = (p.y0 + p.y1) >> 1;
    p.mean = meanOf(p.y0, p.y1); p.meanT = meanOf(p.y0, ym); p.meanB = meanOf(ym + 1, p.y1);
    // sharpness: mean brightness step between neighbours (zoomed-in copies are softer)
    p.sharp = median(lumas.map((L) => {
      let s = 0, n = 0;
      for (let y = p.y0; y < p.y1; y += 2) for (let x = p.x0; x < p.x1; x += 2) { const i = y * W + x; s += Math.abs(L[i + 1] - L[i]) + Math.abs(L[i + W] - L[i]); n++; }
      return s / Math.max(1, n);
    }));
  }
  const pairs = [];
  for (let i = 0; i < panels.length; i++) for (let j = i + 1; j < panels.length; j++) {
    let hi = 0;
    for (let f = 0; f < N; f++) { let s = 0; for (let b = 0; b < 64; b++) s += Math.min(panels[i].hist[f][b], panels[j].hist[f][b]); hi += s; }
    hi /= N;
    const c = N >= 6 ? pearson(panels[i].mean, panels[j].mean) : { r: 1, sa: 0, sb: 0 };
    if (N >= 6) for (const k of ['meanT', 'meanB']) { const h = pearson(panels[i][k], panels[j][k]); if (h.r > c.r) c.r = h.r; }
    const together = c.r >= 0.7 || Math.max(c.sa, c.sb) < 3;
    pairs.push({ i, j, hist: +hi.toFixed(3), corr: +c.r.toFixed(3) });
    if (hi < 0.55 || !together) return { why: 'parts differ', panels, pairs };
  }
  return { panels, pairs };
  }
}

/** Which copy shows the most: smallest faces, then bodies, for the copy's height. */
function widestPanel(panels, faceLists, bodyLists) {
  const scale = (lists, key) => panels.map((p) => {
    const v = [];
    for (const list of lists) for (const d of list) { const cx = d.cx, cy = d.cy; if (cx >= p.x0 && cx <= p.x1 && cy >= p.y0 && cy <= p.y1) v.push(d.h / p.h); }
    return { n: v.length, m: median(v) };
  });
  for (const [lists, key] of [[faceLists, 'faces'], [bodyLists, 'bodies']]) {
    const s = scale(lists, key);
    const ok = s.map((x, i) => [x, i]).filter(([x]) => x.n >= 3);
    if (ok.length >= 2) {
      ok.sort((a, b) => a[0].m - b[0].m);
      if (ok[0][0].m < 0.9 * ok[1][0].m) return { pick: ok[0][1], by: key, sizes: s.map((x) => (x.m == null ? null : +x.m.toFixed(3))) };
    }
  }
  const sharp = panels.map((p, i) => [p.sharp, i]).sort((a, b) => b[0] - a[0]);
  if (sharp[0][0] > 1.25 * sharp[1][0]) return { pick: sharp[0][1], by: 'sharpness', sizes: panels.map((p) => +p.sharp.toFixed(2)) };
  const area = panels.map((p, i) => [p.w * p.h, i]).sort((a, b) => b[0] - a[0]);
  return { pick: area[0][1], by: 'size', sizes: panels.map((p) => p.w * p.h) };
}

/**
 * info: probe() result. Returns null (one picture) or { rect: [x0,y0,x1,y1] of the colour
 * picture (0..1), count, by, ... }.
 */
async function findPanels(file, info, { rgbd = true, faces, poses, signal } = {}) {
  const colorW = rgbd ? info.width / 2 : info.width, colorH = info.height;
  if (colorW / colorH < 1.15) return null;                          // tall already: nothing side by side
  const H = Math.max(32, Math.round((W * colorH / colorW) / 2) * 2);
  const dur = info.duration || 0;
  const times = dur < 0.5 ? [0] : Array.from({ length: SAMPLES }, (_, i) => dur * (0.02 + 0.96 * (i + 0.5) / SAMPLES));
  const frames = [];
  for (let i = 0; i < times.length; i += 4) {
    if (signal?.aborted) throw Object.assign(new Error('cancelled'), { cancelled: true });
    const got = await Promise.all(times.slice(i, i + 4).map((t) => grab(file, t, rgbd, H)));
    for (const rgb of got) if (rgb) frames.push({ rgb });
  }
  if (!frames.length) return null;
  const res = splitPanels(frames, H, colorW / colorH);
  if (!res.panels || res.why) return null;
  const faceLists = [], bodyLists = [];
  for (const { rgb } of frames) {
    if (faces) faceLists.push((await faces.detect(rgb, W, H, 0.8)).map((f) => ({ cx: f.cx, cy: f.cy, h: f.h })));
    if (poses) bodyLists.push((await poses.detect(rgb, W, H, 0.4)).map((d) => ({ cx: (d.box[0] + d.box[2]) / 2, cy: (d.box[1] + d.box[3]) / 2, h: d.box[3] - d.box[1] })));
  }
  const w = widestPanel(res.panels, faceLists, bodyLists);
  const p = res.panels[w.pick];
  return {
    rect: [p.x0 / W, p.y0 / H, (p.x1 + 1) / W, (p.y1 + 1) / H].map((v) => +v.toFixed(4)),
    count: res.panels.length, pick: w.pick, by: w.by, sizes: w.sizes, pairs: res.pairs,
    parts: res.panels.map((q) => [q.x0 / W, q.y0 / H, (q.x1 + 1) / W, (q.y1 + 1) / H].map((v) => +v.toFixed(4))),
  };
}

module.exports = { findPanels, splitPanels, widestPanel };
