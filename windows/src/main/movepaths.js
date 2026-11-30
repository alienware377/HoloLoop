'use strict';
// Path rules for moving the videos to another drive. Nothing in here touches the disk,
// so the rules can be tested on their own.
const path = require('path');

// A path as lower-case pieces ("c:", "users", ...), for comparing without caring about case.
function parts(p) {
  return path.resolve(p).split(/[\\/]+/).filter(Boolean);
}
const low = (a) => a.map((s) => s.toLowerCase());

function startsWithParts(a, b) {
  if (b.length > a.length) return false;
  for (let i = 0; i < b.length; i++) if (a[i].toLowerCase() !== b[i].toLowerCase()) return false;
  return true;
}

function isSame(a, b) {
  const x = parts(a), y = parts(b);
  return x.length === y.length && startsWithParts(x, y);
}

/** True when `child` is `parent` or sits somewhere inside it. */
function isInside(child, parent) { return startsWithParts(parts(child), parts(parent)); }

function sameDrive(a, b) {
  const x = path.parse(path.resolve(a)).root.toLowerCase(), y = path.parse(path.resolve(b)).root.toLowerCase();
  return x === y;
}

function driveLetter(p) {
  const m = /^([a-z]):/i.exec(path.resolve(p));
  return m ? m[1].toUpperCase() : null;
}

function isRoot(p) {
  const r = path.resolve(p);
  return path.parse(r).root.toLowerCase() === (r.endsWith(path.sep) ? r : r + path.sep).toLowerCase();
}

/**
 * Folders that move on their own, with the ones that sit inside another one left out.
 * Returns { tops, inner } where inner = [{ path, top }].
 */
function reduceNested(list) {
  const uniq = [];
  for (const p of list) if (!uniq.some((q) => isSame(p, q))) uniq.push(path.resolve(p));
  const tops = uniq.filter((p) => !uniq.some((q) => q !== p && isInside(p, q)));
  const inner = uniq.filter((p) => !tops.includes(p)).map((p) => ({ path: p, top: tops.find((q) => isInside(p, q)) }));
  return { tops, inner };
}

/**
 * Where each moving folder lands inside `dest`: dest\<name>. Two folders with the same name
 * get "(2)" and so on, and so does a name that is already taken in the destination.
 * `label(from)` may give a nicer name; `taken(p)` says whether something is already there.
 */
function targets(tops, dest, { label = () => null, taken = () => false } = {}) {
  const out = [];
  const used = new Set();
  for (const from of tops) {
    const base = (label(from) || path.basename(from) || 'Videos').replace(/[<>:"/\\|?*]+/g, '_');
    let name = base, n = 1;
    for (;;) {
      const to = path.join(dest, name);
      if (!used.has(to.toLowerCase()) && !taken(to)) { used.add(to.toLowerCase()); out.push({ from, to }); break; }
      name = `${base} (${++n})`;
    }
  }
  return out;
}

/** Where a path ends up. Returns null when it is not inside any moving folder. */
function rewrite(p, mapping) {
  if (typeof p !== 'string' || !p) return null;
  const pp = parts(p);
  let best = null, bestLen = -1;
  for (const m of mapping) {
    const mp = parts(m.from);
    if (mp.length > bestLen && startsWithParts(pp, mp)) { best = m; bestLen = mp.length; }
  }
  if (!best) return null;
  const rest = pp.slice(bestLen);
  return rest.length ? path.join(best.to, ...rest) : best.to;
}

/**
 * Point the library and the settings at the new places, in memory. Safe to run twice.
 * `info(oldPath)` may give the real size and time of the new file, so the library does not
 * think it changed. Returns what was changed.
 */
function rewriteLibrary(lib, cfg, mapping, info = () => null) {
  const n = { items: 0, folders: 0, caches: 0, cacheDir: false, kept: 0 };
  for (const it of lib.items || []) {
    let touched = false;
    const np = rewrite(it.path, mapping);
    if (np) {
      const i = info(it.path);
      it.path = np; touched = true;
      if (i && i.size === it.size && i.mtimeMs != null && i.mtimeMs !== it.mtimeMs) it.mtimeMs = i.mtimeMs;
    }
    const nc = rewrite(it.cachePath, mapping);
    if (nc) { it.cachePath = nc; n.caches++; }
    const ns = it.meta && rewrite(it.meta.src, mapping);
    if (ns) it.meta.src = ns;
    const nf = rewrite(it.fromFolder, mapping);
    if (nf) { it.fromFolder = nf; touched = true; }
    if (touched) n.items++; else n.kept++;
  }
  const seen = new Set();
  const folders = [];
  for (const f of lib.folders || []) {
    const nf = rewrite(f, mapping) || f;
    if (nf !== f) n.folders++;
    if (!seen.has(nf.toLowerCase())) { seen.add(nf.toLowerCase()); folders.push(nf); }
  }
  lib.folders = folders;
  const cd = rewrite(cfg.convert && cfg.convert.cacheDir, mapping);
  if (cd) { cfg.convert.cacheDir = cd; n.cacheDir = true; }
  return n;
}

// ------------------------------------------------------------------ places that must not move

const CLOUD_NAMES = [/^onedrive(\b.*)?$/i, /^dropbox(\b.*)?$/i, /^google ?drive$/i, /^my drive$/i, /^icloud ?drive$/i, /^iclouddrive$/i,
  /^pcloud( drive)?$/i, /^mega(sync)?$/i, /^nextcloud$/i, /^proton ?drive$/i, /^sync\.com$/i];
const CLOUD_LABELS = /pcloud|google ?drive|onedrive|dropbox|icloud|mega|proton|nextcloud|cryptomator|rclone|webdav|dokan|winfsp|sshfs|cloud/i;

/**
 * Why this folder may not be moved, in plain words, or null if it may.
 * A place to move to (dest: true) may be a drive root, but not Windows, Program Files or HoloLoop's data.
 * env: { systemRoot, programFiles: [], dataRoot, cacheRoot, homeDir, cloudRoots: [] }
 */
function refusal(p, env, { dest = false } = {}) {
  const r = path.resolve(p);
  if (/^\\\\[?.]\\/.test(r) || /^\\\\wsl/i.test(r)) return 'That is a special Windows location.';
  if (!dest && isRoot(r)) return 'That is a whole drive. Pick a folder inside it.';
  if (env.systemRoot && isInside(r, env.systemRoot)) return 'That is part of Windows.';
  for (const pf of env.programFiles || []) if (pf && isInside(r, pf)) return 'That is in Program Files.';
  if (env.dataRoot) {
    const inCache = env.cacheRoot && isInside(r, env.cacheRoot);
    if (!dest && isInside(env.dataRoot, r)) return isSame(r, env.dataRoot) ? "That is HoloLoop's own data folder." : "That holds HoloLoop's own data folder.";
    if (isInside(r, env.dataRoot) && !inCache) return "That is HoloLoop's own data folder.";
  }
  if (!dest && env.homeDir && isInside(env.homeDir, r)) return 'That is your whole user folder.';
  for (const c of env.cloudRoots || []) if (c && isInside(r, c)) return 'That is a cloud folder. Videos in it may not really be on this PC.';
  if (parts(r).slice(1).some((s) => CLOUD_NAMES.some((re) => re.test(s)))) return 'That looks like a cloud folder. Videos in it may not really be on this PC.';
  return null;
}

/**
 * Why a drive may not be used, or null. info: { type, fs, label, hasPartition }
 * type is the Windows drive type (2 removable, 3 fixed, 4 network, 5 disc).
 */
function driveRefusal(info, letter) {
  if (!info) return null;                                   // could not look it up: do not block
  if (CLOUD_LABELS.test(info.label || '')) return `${letter}: is a cloud drive (${info.label}). Videos there may not really be on this PC.`;
  if (info.type === 5) return `${letter}: is a disc drive.`;
  if (info.type !== 4 && info.hasPartition === false) return `${letter}: is a virtual drive, not a real disk.`;
  return null;
}

module.exports = { parts, isSame, isInside, sameDrive, driveLetter, isRoot, reduceNested, targets, rewrite, rewriteLibrary, refusal, driveRefusal };
