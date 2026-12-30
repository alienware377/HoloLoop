'use strict';
// Turning more often, from a video's saved framing, without working the framing out again.
// A turn track is keys [time s, turn 0/90/-90, centre across the turned view, cut]. Level 0
// leaves it as it is. 1 (More) stays turned through upright breaks under 30 s and turns a
// shot from its start, or to its end, when a turn comes within 5 s of it. 2 (Most) also turns
// every shot that is turned for a part of it, and shots whose subject was too wide for the
// tall crop, with breaks up to 90 s and shot edges up to 15 s.
// The phone has the same maths in model/Turns.kt; keep the two alike.

const RATE = 4;                                  // samples a second
const LEVELS = [null,
  { bridge: 30, edge: 5 },
  { bridge: 90, edge: 15, share: 0.15, wide: true }];
const NAMES = ['Normal', 'More', 'Most'];

function keyAt(keys, t) {
  let lo = 0, hi = keys.length - 1;
  while (lo < hi) { const m = (lo + hi + 1) >> 1; if (keys[m][0] <= t) lo = m; else hi = m - 1; }
  return lo;
}

/**
 * track: the turn keys to change (rot or rotBig). framing: the video's framing (for its
 * shots, crop widths and usual turn). level 0..2. duration: seconds, or 0 when unknown.
 * Returns new keys, or the same track when there is nothing to do.
 */
function reshape(track, framing, level, duration) {
  const L = LEVELS[level | 0];
  if (!L || !Array.isArray(track) || !track.length || !framing) return track;
  if (framing.panels || (framing.minW ?? 1) >= 0.92) return track;          // already tall: never turned
  const crop = Array.isArray(framing.keys) ? framing.keys : [];
  const end = Math.max(duration || 0, track[track.length - 1][0] + 1, crop.length ? crop[crop.length - 1][0] + 1 : 0);
  const N = Math.ceil(end * RATE) + 1;
  const r = new Int16Array(N), c = new Float32Array(N), cut = new Uint8Array(N);

  // the track as samples, with the centre moving between keys the way the players move it
  for (let i = 0; i < N; i++) {
    const t = i / RATE, k = keyAt(track, t), K = track[k];
    r[i] = K[1];
    let cc = K[2];
    const nx = track[k + 1];
    if (K[1] !== 0 && nx && nx[1] === K[1] && !nx[3] && t > K[0]) cc += (nx[2] - cc) * Math.min(1, (t - K[0]) / Math.max(1e-6, nx[0] - K[0]));
    c[i] = cc;
  }
  const at = (t) => Math.min(N - 1, Math.max(0, Math.round(t * RATE)));
  cut[0] = 1;
  for (const k of track) if (k[3]) cut[at(k[0])] = 1;
  for (const k of crop) if (k[3]) cut[at(k[0])] = 1;
  const shots = [];
  for (let i = 0; i < N; i++) if (cut[i]) shots.push([i, N]);
  for (let j = 0; j + 1 < shots.length; j++) shots[j][1] = shots[j + 1][0];

  // the way to turn new stretches: the way the track mostly turns (the players show a video one way
  // only), else the video's usual turn, else clockwise
  let n90 = 0, n270 = 0;
  for (let i = 0; i < N; i++) { if (r[i] === 90) n90++; else if (r[i] === -90) n270++; }
  const usual = n90 || n270 ? (n270 > n90 ? -90 : 90) : (framing.usual && framing.usual.turn) || 90;

  // turn [a, b) to d; the centre runs from the turned picture before to the one after, or [fixed]
  const fill = (a, b, d, fixed) => {
    const ca = a > 0 && r[a - 1] === d ? c[a - 1] : null, cb = b < N && r[b] === d ? c[b] : null;
    for (let i = a; i < b; i++) {
      r[i] = d;
      c[i] = fixed != null ? fixed : ca != null && cb != null ? ca + (cb - ca) * (i - a + 1) / (b - a + 1) : ca ?? cb ?? 0.5;
    }
  };

  if (L.wide) {
    // a shot where the crop had to widen (the subject didn't fit the tall slice) turns whole
    const minW = framing.minW || 1;
    for (const [a, b] of shots) {
      let wide = false;
      for (const k of crop) { const i = at(k[0]); if (i >= a && i < b && k[2] > minW * 1.05) { wide = true; break; } }
      let turned = false; for (let i = a; i < b; i++) if (r[i]) { turned = true; break; }
      if (wide && !turned) fill(a, b, usual, 0.5);
    }
  }
  if (L.share) {
    // a shot turned for a part of it turns all through, the way it mostly turns
    for (const [a, b] of shots) {
      let p = 0, m = 0;
      for (let i = a; i < b; i++) { if (r[i] === 90) p++; else if (r[i] === -90) m++; }
      if (!p && !m || (p + m) / (b - a) < L.share) continue;
      const d = p >= m ? 90 : -90;
      for (let i = a; i < b;) {
        let j = i; while (j < b && r[j] === 0) j++;
        if (j > i) fill(i, j, d); else j++;
        i = j;
      }
    }
  }
  // stay turned through short upright breaks between two turns the same way
  const bridge = L.bridge * RATE;
  for (let i = 0; i < N;) {
    let j = i; while (j < N && r[j] === r[i]) j++;
    if (r[i] === 0 && i > 0 && j < N && r[i - 1] !== 0 && r[j] === r[i - 1] && j - i < bridge) fill(i, j, r[i - 1]);
    i = j;
  }
  // a turn near the start or the end of a shot reaches it
  const edge = L.edge * RATE;
  for (const [a, b] of shots) {
    let f = a; while (f < b && r[f] === 0) f++;
    if (f >= b) continue;
    if (f > a && f - a < edge) fill(a, f, r[f]);
    let l = b - 1; while (l > a && r[l] === 0) l--;
    if (l < b - 1 && b - 1 - l < edge) fill(l + 1, b, r[l]);
  }

  const keys = [];
  for (let i = 0; i < N; i++) {
    if (i === 0 || r[i] !== r[i - 1] || cut[i] || (r[i] !== 0 && i % RATE === 0)) keys.push([+(i / RATE).toFixed(2), r[i], +c[i].toFixed(4), cut[i] ? 1 : 0]);
  }
  return keys;
}

module.exports = { reshape, LEVELS, NAMES };
