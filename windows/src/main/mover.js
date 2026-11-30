'use strict';
// Moves the watched folders and the 3D folder to another drive, with everything in them.
//
// The files are copied first while HoloLoop keeps playing from the old place. Every copy
// is checked (size, and a hash made while copying against one made reading it back). Only
// then do the library and the settings switch to the new place, in one go, with the 3D
// making held for a moment. The old folders are never touched; afterwards HoloLoop asks
// whether the old copy should go to the Recycle Bin.
//
// The state of a move lives in two small files next to library.json, so a crash or a quit
// in the middle can be picked up again: move.json (the plan and where it is) and
// move-files.json (every file copied so far, with its hash).
const fs = require('fs');
const fsp = fs.promises;
const path = require('path');
const os = require('os');
const crypto = require('crypto');
const { execFile } = require('child_process');
const { pipeline } = require('stream/promises');
const { Transform } = require('stream');
const { P } = require('./paths');
const config = require('./config');
const library = require('./library');
const log = require('./log');
const mp = require('./movepaths');

const FILE_STATE = path.join(P.root, 'move.json');
const FILE_LIST = path.join(P.root, 'move-files.json');
const ACTIVE = new Set(['copying', 'verifying', 'finishing', 'applying']);
const SKIP_DIR = /^\$RECYCLE\.BIN$|^System Volume Information$/i;
const PART = /\.part(\.[a-z0-9]+)?$|\.hlpart$/i;      // half-written files, ours and the phone copies'

let hub = null;
let st = null;                    // the saved state of the move, null = none
let recs = new Map();             // old file path (lower case) -> what we know of its copy
const rt = fresh();               // what only matters while running
const listeners = new Set();

function fresh() {
  return { direct: 0, cached: 0, running: false, abort: null, doneBytes: 0, curBytes: 0, totalBytes: 0, doneFiles: 0, totalFiles: 0, current: null, stage: '', samples: [], vDone: 0, vTotal: 0, lastEmit: 0, problems: null };
}
function resetRt() { Object.assign(rt, fresh()); }
function emit(force) {
  const now = Date.now();
  if (!force && now - rt.lastEmit < 250) return;
  rt.lastEmit = now;
  for (const l of listeners) { try { l(); } catch {} }
}
const sleep = (ms) => new Promise((r) => setTimeout(r, ms));
const lc = (p) => path.resolve(p).toLowerCase();

// ------------------------------------------------------------------ saving

function writeAtomic(file, text) {
  const tmp = file + '.tmp';
  const fd = fs.openSync(tmp, 'w');
  try { fs.writeSync(fd, text, null, 'utf8'); fs.fsyncSync(fd); } finally { fs.closeSync(fd); }
  fs.renameSync(tmp, file);
}
function saveState() { try { if (st) writeAtomic(FILE_STATE, JSON.stringify(st, null, 2)); } catch (e) { log.warn('move state not saved: ' + e.message); } }
let listTimer = null;
function saveList(now) {
  if (!now && listTimer) return;                 // one is already due
  clearTimeout(listTimer); listTimer = null;
  const go = () => { listTimer = null; try { writeAtomic(FILE_LIST, JSON.stringify(Object.fromEntries(recs))); } catch (e) { log.warn('move file list not saved: ' + e.message); } };
  if (now) go(); else listTimer = setTimeout(go, 3000);
}
function loadList() {
  recs = new Map();
  try { for (const [k, v] of Object.entries(JSON.parse(fs.readFileSync(FILE_LIST, 'utf8')))) recs.set(k, v); } catch {}
}
function clearFiles() {
  st = null; recs = new Map(); resetRt();
  for (const f of [FILE_STATE, FILE_LIST, FILE_STATE + '.tmp', FILE_LIST + '.tmp']) { try { fs.unlinkSync(f); } catch {} }
}
function setPhase(phase) { st.phase = phase; if (phase !== 'paused') delete st.reason; saveState(); emit(true); }

// ------------------------------------------------------------------ looking at the drives

function powershell(script, ms = 15000) {
  return new Promise((resolve) => {
    const enc = Buffer.from(script, 'utf16le').toString('base64');
    execFile('powershell.exe', ['-NoProfile', '-NonInteractive', '-EncodedCommand', enc], { windowsHide: true, timeout: ms, maxBuffer: 1 << 20 }, (err, out) => {
      if (err) return resolve(null);
      try { resolve(JSON.parse(String(out).trim())); } catch { resolve(null); }
    });
  });
}

const driveCache = new Map();
/** What Windows says about a drive letter: { type, fs, label, size, free, hasPartition }, or null. */
async function driveInfo(letter) {
  if (!letter) return { type: 4, fs: '', label: '', hasPartition: null };       // a network share
  const hit = driveCache.get(letter);
  if (hit && Date.now() - hit.t < 60000) return hit.v;
  const v = await powershell(`
    $d = Get-CimInstance Win32_LogicalDisk -Filter "DeviceID='${letter}:'"
    if (-not $d) { 'null'; exit }
    $part = $null
    try { $null = Get-Partition -DriveLetter '${letter}' -ErrorAction Stop; $part = $true }
    catch { if ($_.FullyQualifiedErrorId -like '*ObjectNotFound*' -or $_.CategoryInfo.Category -eq 'ObjectNotFound') { $part = $false } }
    [pscustomobject]@{ type = [int]$d.DriveType; fs = $d.FileSystem; label = $d.VolumeName; size = [double]$d.Size; free = [double]$d.FreeSpace; hasPartition = $part } | ConvertTo-Json -Compress`);
  driveCache.set(letter, { t: Date.now(), v });
  return v;
}

/** Whether the Recycle Bin can take `bytes` from this drive without deleting them for good. */
async function binRoom(letter, bytes) {
  if (!letter) return { ok: false, why: 'This drive has no Recycle Bin.' };
  const r = await powershell(`
    $d = Get-CimInstance Win32_LogicalDisk -Filter "DeviceID='${letter}:'"
    $vol = Get-CimInstance Win32_Volume -Filter "DriveLetter='${letter}:'"
    $guid = ([regex]'\\{[0-9a-fA-F-]+\\}').Match([string]$vol.DeviceID).Value
    $base = 'HKCU:\\Software\\Microsoft\\Windows\\CurrentVersion\\Explorer\\BitBucket'
    $v = Get-ItemProperty "$base\\Volume\\$guid" -ErrorAction SilentlyContinue
    $g = Get-ItemProperty $base -ErrorAction SilentlyContinue
    [pscustomobject]@{ type = [int]$d.DriveType; size = [double]$d.Size; maxMB = $v.MaxCapacity; nuke = (($v.NukeOnDelete -eq 1) -or ($g.NukeOnDelete -eq 1)) } | ConvertTo-Json -Compress`);
  if (!r) return { ok: false, why: 'I could not check the Recycle Bin.' };
  if (r.type !== 3) return { ok: false, why: 'This drive has no Recycle Bin.' };
  if (r.nuke) return { ok: false, why: 'The Recycle Bin is switched off on this drive, so it would be deleted for good.' };
  const cap = r.maxMB ? r.maxMB * 1048576 : r.size * 0.05;
  if (bytes > cap * 0.9) return { ok: false, why: 'It is too big for the Recycle Bin.' };
  return { ok: true };
}

function cloudRoots() {
  const e = process.env;
  return [e.OneDrive, e.OneDriveConsumer, e.OneDriveCommercial].filter(Boolean);
}
function refuseEnv() {
  const e = process.env;
  return {
    systemRoot: e.SystemRoot || e.windir || 'C:\\Windows',
    programFiles: [e.ProgramFiles, e['ProgramFiles(x86)'], e.ProgramW6432, 'C:\\Program Files', 'C:\\Program Files (x86)'].filter(Boolean),
    dataRoot: P.root, cacheRoot: P.defaultCache, homeDir: os.homedir(), cloudRoots: cloudRoots(),
  };
}

// ------------------------------------------------------------------ looking at folders

/** Every file and folder under `root`: { files: [{ rel, size, mtimeMs }], dirs: [rel], skipped: [], blocked: [] }. */
async function scan(root, volatile) {
  const out = { files: [], dirs: [], skipped: [], blocked: [] };
  const stack = [''];
  while (stack.length) {
    const rel = stack.pop();
    const dir = rel ? path.join(root, rel) : root;
    let ents;
    try { ents = await fsp.readdir(dir, { withFileTypes: true }); } catch (e) { out.blocked.push({ path: dir, code: e.code }); continue; }
    if (rel) out.dirs.push(rel);
    for (const e of ents) {
      const r = rel ? path.join(rel, e.name) : e.name;
      if (e.isSymbolicLink()) { out.skipped.push(path.join(dir, e.name)); continue; }
      if (e.isDirectory()) {
        if (SKIP_DIR.test(e.name) || (!volatile && /\.work$/i.test(e.name))) continue;
        stack.push(r);
      } else if (e.isFile()) {
        if (PART.test(e.name)) continue;
        try { const s = await fsp.stat(path.join(dir, e.name)); out.files.push({ rel: r, size: s.size, mtimeMs: s.mtimeMs }); }
        catch (er) { out.blocked.push({ path: path.join(dir, e.name), code: er.code }); }
      }
    }
  }
  return out;
}

/** About how fast the destination takes data, in bytes per second (a short test write). */
async function writeSpeed(dir) {
  const f = path.join(dir, `.hololoop-speed-${process.pid}.tmp`);
  const n = 48 << 20, buf = crypto.randomBytes(1 << 20);
  let fh;
  try {
    fh = await fsp.open(f, 'w');
    const t0 = process.hrtime.bigint();
    for (let i = 0; i < n >> 20; i++) await fh.write(buf);
    await fh.sync();
    const s = Number(process.hrtime.bigint() - t0) / 1e9;
    return n / Math.max(0.05, s);
  } catch { return null; }
  finally { try { await fh?.close(); } catch {} try { await fsp.unlink(f); } catch {} }
}

async function freeBytes(dir) {
  try { const s = await fsp.statfs(dir); return Number(s.bavail) * Number(s.bsize); } catch { return null; }
}

function describeLabel(kind) { return kind === 'cache' ? '3D copies folder' : 'Watched folder'; }

/**
 * Works out what a move to `dest` would do, without moving anything.
 * { ok, problem, dest, sources: [{ from, to, how, kind, files, bytes, inside: [] }], left: [{ path, why }],
 *   standalone, files, bytes, free, speed, etaSec, warnings: [] }
 */
async function makePlan(dest, { bench = true } = {}) {
  const L = library.get(), cfg = config.get();
  const env = refuseEnv();
  const plan = { ok: false, problem: null, dest: null, sources: [], left: [], standalone: 0, files: 0, bytes: 0, free: null, speed: null, etaSec: null, warnings: [] };
  if (!dest) { plan.problem = 'Pick the folder the videos should go to.'; return plan; }
  const d = path.resolve(dest);
  plan.dest = d;

  // the destination
  const dWhy = mp.refusal(d, { ...env, homeDir: null }, { dest: true });
  if (dWhy) { plan.problem = dWhy; return plan; }
  const dLetter = mp.driveLetter(d);
  const dInfo = await driveInfo(dLetter);
  const dr = mp.driveRefusal(dInfo, dLetter);
  if (dr) { plan.problem = dr; return plan; }
  let ds; try { ds = fs.statSync(d); } catch {}
  if (!ds || !ds.isDirectory()) { plan.problem = 'That folder is not there.'; return plan; }
  if (dInfo && dInfo.type === 4) plan.warnings.push('This is a network drive. Playing from it depends on the network.');

  // what would move
  const wanted = [...L.folders.map((p) => ({ path: p, kind: 'folder' })), { path: cfg.convert.cacheDir, kind: 'cache' }];
  const ok = [];
  for (const w of wanted) {
    const abs = path.resolve(w.path);
    let why = mp.refusal(abs, env);
    if (!why) { try { if (!fs.statSync(abs).isDirectory()) why = 'That is not a folder.'; } catch { why = 'That folder is not there.'; } }
    if (!why) { const l = mp.driveLetter(abs); const r = mp.driveRefusal(await driveInfo(l), l); if (r) why = r; }
    if (!why && mp.isInside(d, abs)) why = 'The place you picked is inside it. Pick a place outside the folders that move.';
    if (!why && mp.isSame(path.dirname(abs), d)) why = 'It is already in that folder.';
    if (why) plan.left.push({ path: abs, why }); else ok.push({ ...w, path: abs });
  }
  const { tops, inner } = mp.reduceNested(ok.map((o) => o.path));
  const kindOf = (p) => (ok.find((o) => mp.isSame(o.path, p) && o.kind === 'cache') ? 'cache' : 'folder');
  const names = mp.targets(tops, d, {
    label: (from) => (kindOf(from) === 'cache' && /^cache$/i.test(path.basename(from)) ? '3D copies' : null),
    taken: (to) => { try { return fs.readdirSync(to).length > 0; } catch { return false; } },
  });
  for (const t of names) {
    const same = mp.sameDrive(t.from, d);
    plan.sources.push({ from: t.from, to: t.to, how: same ? 'rename' : 'copy', kind: kindOf(t.from), inside: inner.filter((i) => i.top === t.from).map((i) => ({ path: i.path, kind: kindOf(i.path) })), files: 0, bytes: 0 });
  }
  if (!plan.sources.length) { plan.problem = plan.left.length ? 'None of the folders can move to that place.' : 'There are no folders to move yet. Add a folder first.'; return plan; }

  // sizes
  let big = 0;
  for (const s of plan.sources) {
    if (s.how === 'rename') { s.files = null; continue; }
    const r = await scan(s.from, true);
    s.files = r.files.length; s.bytes = r.files.reduce((a, f) => a + f.size, 0);
    big = Math.max(big, ...r.files.map((f) => f.size), 0);
    if (r.skipped.length) plan.warnings.push(`${r.skipped.length} shortcut${r.skipped.length === 1 ? '' : 's'} (links) in ${path.basename(s.from)} will not be copied.`);
    plan.files += s.files; plan.bytes += s.bytes;
  }
  if (dInfo && /^fat32$/i.test(dInfo.fs || '') && big > 4294967295) { plan.problem = 'That drive is formatted as FAT32, which cannot hold files over 4 GB.'; return plan; }

  // videos that stay where they are
  const inAny = (p) => wanted.some((w) => mp.isInside(p, w.path));
  plan.standalone = L.items.filter((it) => !inAny(it.path)).length;
  const stay = L.items.filter((it) => plan.left.some((l) => mp.isInside(it.path, l.path))).length;
  if (stay) plan.warnings.push(`${stay} video${stay === 1 ? '' : 's'} in folders that cannot move will stay where they are.`);

  // room and time
  const copyBytes = plan.bytes;
  if (copyBytes > 0) {
    plan.free = await freeBytes(d);
    if (plan.free != null && plan.free < copyBytes * 1.01 + (64 << 20)) { plan.problem = 'There is not enough room there.'; plan.need = copyBytes; return plan; }
    if (bench) {
      plan.speed = await writeSpeed(d);
      if (plan.speed) plan.etaSec = Math.round(copyBytes / plan.speed * 1.4 + 20);
    }
  } else plan.free = await freeBytes(d);
  plan.ok = true;
  return plan;
}

// ------------------------------------------------------------------ copying

function plainError(e) {
  switch (e && e.code) {
    case 'ENOSPC': return 'The destination is full.';
    case 'EBUSY': case 'EPERM': case 'EACCES': case 'ELOCKED': return 'Another program is using it.';
    case 'ENOENT': return 'The destination folder is not there any more. Is the drive plugged in?';
    case 'EIO': case 'ENXIO': case 'ENODEV': case 'UNKNOWN': case 'ENETUNREACH': case 'ENETDOWN': return 'The disk stopped answering. Is it still plugged in?';
    case 'ENAMETOOLONG': return 'The path is too long for that drive.';
    case 'EROFS': return 'The destination cannot be written to.';
    case 'EFBIG': return 'The file is too big for that drive.';
    default: return (e && e.message) || 'Something went wrong.';
  }
}
const LOCKED = new Set(['EBUSY', 'EPERM', 'EACCES', 'ELOCKED', 'EAGAIN']);

class Pause extends Error { constructor(code, text, files) { super(text); this.code = code; this.files = files; } }

function track(n) {
  rt.curBytes += n;
  const now = Date.now();
  rt.samples.push([now, rt.doneBytes + rt.curBytes]);
  while (rt.samples.length > 2 && now - rt.samples[0][0] > 6000) rt.samples.shift();
  emit();
}

/**
 * Give copies the exact modified time of their originals. Node can only set a time to within a
 * few hundred nanoseconds, and the library compares times exactly, so this goes through Windows.
 */
async function exactTimes(list) {
  if (!list.length) return;
  const file = path.join(P.root, 'move-times.json');
  const long = (p) => (p.startsWith('\\\\') ? '\\\\?\\UNC\\' + p.slice(2) : '\\\\?\\' + p);
  try {
    fs.writeFileSync(file, JSON.stringify(list.map((r) => ({ p: long(r.to), t: String(BigInt(r.ns) / 100n + 621355968000000000n) }))), 'utf8');
    await powershell(`
      $j = Get-Content -LiteralPath '${file.replace(/'/g, "''")}' -Raw -Encoding UTF8 | ConvertFrom-Json
      $n = 0
      foreach ($e in $j) { try { [IO.File]::SetLastWriteTimeUtc($e.p, [DateTime]::new([int64]$e.t, [DateTimeKind]::Utc)); $n++ } catch {} }
      $n | ConvertTo-Json -Compress`, 60000 + list.length * 30);
  } catch (e) { log.warn('exact times not set: ' + e.message); }
  finally { try { fs.unlinkSync(file); } catch {} }
  for (const r of list) { try { r.dmtimeMs = (await fsp.stat(r.to)).mtimeMs; } catch {} }
}

/** Copy one file next to its final name, then rename it, keep its time, and note its hash. */
async function copyOne(src, dst, size, signal) {
  const part = dst + '.hlpart';
  const hash = crypto.createHash('sha256');
  let got = 0;
  const tee = new Transform({ transform(chunk, enc, cb) { hash.update(chunk); got += chunk.length; track(chunk.length); cb(null, chunk); } });
  rt.curBytes = 0;
  try {
    const s0 = await fsp.stat(src);
    const ns = (await fsp.stat(src, { bigint: true })).mtimeNs;
    await pipeline(
      fs.createReadStream(src, { highWaterMark: 4 << 20 }), tee,
      fs.createWriteStream(part, { highWaterMark: 4 << 20, flush: s0.size >= (8 << 20) }),
      { signal });
    const s1 = await fsp.stat(src);
    if (s1.size !== s0.size || s1.mtimeMs !== s0.mtimeMs || got !== s0.size) { try { await fsp.unlink(part); } catch {} return { changed: true }; }
    await fsp.rename(part, dst);
    await fsp.utimes(dst, s0.atimeMs / 1000, s0.mtimeMs / 1000);
    const d = await fsp.stat(dst);
    return { rec: { size: s0.size, mtimeMs: s0.mtimeMs, dmtimeMs: d.mtimeMs, sha: hash.digest('hex'), ns: String(ns), verified: false } };
  } catch (e) {
    try { await fsp.unlink(part); } catch {}
    if (signal.aborted) throw e;
    // which side failed? the error names the path it was working on
    e.onSource = !!e.path && mp.isSame(e.path, src);
    throw e;
  } finally { rt.doneBytes += rt.curBytes; rt.curBytes = 0; }
}

/**
 * One walk over the old folders: copy what is new or changed. Returns { copied }, or throws
 * Pause when something needs attention.
 */
async function syncPass(volatile) {
  const signal = rt.abort.signal;
  const sources = st.sources.filter((s) => s.how === 'copy');
  const locked = [];
  const todo = [];
  let copied = 0;
  rt.totalBytes = 0; rt.totalFiles = 0; rt.doneBytes = 0; rt.doneFiles = 0; rt.curBytes = 0; rt.samples = [];
  const copiedNow = [];
  const made = new Set();
  const gone = () => new Pause('gone', 'The destination is not there any more. Is the drive plugged in? Put it back, then press Continue.');
  const mk = async (dir) => {
    if (made.has(dir)) return;
    if (!fs.existsSync(st.dest)) throw gone();                 // do not quietly make the destination again
    await fsp.mkdir(dir, { recursive: true }); made.add(dir);
  };

  for (const s of sources) {
    const r = await scan(s.from, volatile);
    if (signal.aborted) throw new Pause('cancel');
    if (r.blocked.length) throw new Pause('locked', 'HoloLoop cannot read some of the folders. Close the program that is using them, then press Continue.', r.blocked.slice(0, 6).map((b) => b.path));
    await mk(s.to);
    for (const dr of r.dirs) await mk(path.join(s.to, dr));
    for (const f of r.files) {
      const src = path.join(s.from, f.rel), dst = path.join(s.to, f.rel);
      const rec = recs.get(lc(src));
      rt.totalBytes += f.size; rt.totalFiles++;
      let dstat = null;
      if (rec && rec.done) { try { dstat = await fsp.stat(dst); } catch {} }
      if (rec && rec.done && rec.size === f.size && rec.mtimeMs === f.mtimeMs && dstat && dstat.size === f.size) { rt.doneBytes += f.size; rt.doneFiles++; continue; }
      todo.push({ src, dst, size: f.size });
    }
  }

  log.info(`move: ${todo.length} file${todo.length === 1 ? '' : 's'} to copy, ${rt.totalFiles - todo.length} already there${volatile ? ' (last pass)' : ''}`);
  for (const t of todo) {
    if (signal.aborted) throw new Pause('cancel');
    if (!fs.existsSync(st.dest)) throw gone();
    rt.current = path.basename(t.src);
    emit(true);
    try {
      await mk(path.dirname(t.dst));
      const r = await copyOne(t.src, t.dst, t.size, signal);
      if (r.changed) continue;                                   // it changed while copying; the next pass gets it
      const rec = { p: t.src, to: t.dst, ...r.rec, done: true, fails: (recs.get(lc(t.src)) || {}).fails || 0 };
      recs.set(lc(t.src), rec); copiedNow.push(rec);
      rt.doneFiles++; copied++;
      saveList();
    } catch (e) {
      if (signal.aborted) throw new Pause('cancel');
      if (e.onSource && e.code === 'ENOENT') continue;            // deleted meanwhile
      if (e.onSource && LOCKED.has(e.code)) { locked.push(t.src); continue; }
      if (e.code === 'ENOSPC') throw new Pause('space', 'The destination is full. Free some room there, then press Continue.');
      if (!fs.existsSync(st.dest)) throw gone();
      throw new Pause('dest', `The destination said: ${plainError(e)} (${path.basename(t.dst)}). Fix that, then press Continue.`);
    }
  }
  await exactTimes(copiedNow.filter((r) => r.dmtimeMs !== r.mtimeMs));
  saveList(true);
  if (locked.length) throw new Pause('locked', `${locked.length === 1 ? 'A file is' : locked.length + ' files are'} in use by another program, so ${locked.length === 1 ? 'it' : 'they'} could not be copied. Close the program, then press Continue.`, locked.slice(0, 6));
  return { copied };
}

const NO_CACHE = 0x02000000;      // libuv's O_DIRECT: on Windows the file is read from the disk, not from the file cache

/**
 * Hash a file. On a local drive it is opened so Windows does not serve it from memory, so the
 * check really reads what was written. Falls back to a normal read when that is not possible.
 * Returns { sha, direct }.
 */
async function hashFile(file, signal, onBytes) {
  let fh = null, direct = false;
  if (/^[a-z]:/i.test(file)) { try { fh = await fsp.open(file, fs.constants.O_RDONLY | NO_CACHE); direct = true; } catch {} }
  if (!fh) fh = await fsp.open(file, 'r');
  const hash = crypto.createHash('sha256');
  const base = Buffer.allocUnsafeSlow((4 << 20) + 4096);
  let buf = base.subarray(0, 4 << 20), pos = 0;
  try {
    for (;;) {
      if (signal.aborted) throw new Pause('cancel');
      let n;
      try { n = (await fh.read(buf, 0, buf.length, pos)).bytesRead; }
      catch (e) {
        if (!(direct && e.code === 'EINVAL' && pos === 0)) throw e;
        // reads that skip the cache need the buffer on a 4 KB boundary: look for one, else read normally
        let ok = false;
        for (let o = 16; o < 4096 && !ok; o += 16) {
          try { buf = base.subarray(o, o + (4 << 20)); n = (await fh.read(buf, 0, buf.length, 0)).bytesRead; ok = true; } catch (e2) { if (e2.code !== 'EINVAL') throw e2; }
        }
        if (!ok) { await fh.close(); fh = await fsp.open(file, 'r'); direct = false; buf = base.subarray(0, 4 << 20); n = (await fh.read(buf, 0, buf.length, 0)).bytesRead; }
      }
      if (!n) break;
      hash.update(buf.subarray(0, n));
      pos += n; onBytes(n);
      if (n < buf.length) break;                        // the end (a cache-free read cannot be asked past it)
    }
  } finally { try { await fh.close(); } catch {} }
  return { sha: hash.digest('hex'), direct };
}

/** Read every copy back and compare with what was hashed while copying. */
async function verifyAll() {
  const signal = rt.abort.signal;
  setPhase('verifying');
  for (let round = 0; round < 2; round++) {
    const todo = [...recs.values()].filter((r) => r.done && !r.verified);
    rt.vTotal = todo.reduce((a, r) => a + r.size, 0); rt.vDone = 0;
    const bad = [], late = [];
    for (const r of todo) {
      if (signal.aborted) throw new Pause('cancel');
      rt.current = path.basename(r.to);
      emit(true);
      let ok = false;
      try {
        const s = await fsp.stat(r.to);
        if (s.size === r.size) {
          const res = await hashFile(r.to, signal, (n) => { rt.vDone += n; emit(); });
          if (res.direct) rt.direct++; else rt.cached++;
          ok = res.sha === r.sha;
          r.dmtimeMs = s.mtimeMs;
          if (ok && s.mtimeMs !== r.mtimeMs) late.push(r);
        }
      } catch (e) { if (signal.aborted) throw new Pause('cancel'); if (e.code !== 'ENOENT') log.warn(`move: could not read back ${r.to}: ${e.message}`); }
      if (ok) r.verified = true; else { r.done = false; r.fails = (r.fails || 0) + 1; bad.push(r); }
    }
    await exactTimes(late);
    saveList(true);
    if (todo.length) log.info(`move: checked ${todo.length} cop${todo.length === 1 ? 'y' : 'ies'}, ${rt.direct} read straight from the disk, ${rt.cached} through the file cache`);
    if (!bad.length) return;
    if (bad.some((r) => r.fails >= 2)) throw new Pause('verify', `A copy of ${path.basename(bad[0].to)} did not match the original, even after copying it again. Your old folders were not touched. Check the destination drive, then press Continue to try again.`, bad.slice(0, 6).map((r) => r.to));
    // copy the bad ones again, then check again
    setPhase('copying');
    await syncPass(false);
    setPhase('verifying');
  }
}

// ------------------------------------------------------------------ switching

function stillMatches() {
  const L = library.get(), c = config.get().convert.cacheDir;
  for (const s of st.sources) {
    for (const part of [{ path: s.from, kind: s.kind }, ...(s.inside || [])]) {
      if (part.kind === 'cache' ? !mp.isSame(c, part.path) : !L.folders.some((f) => mp.isSame(f, part.path))) return false;
    }
  }
  return true;
}

function copyBackup() {
  const stamp = new Date().toISOString().replace(/[-:]/g, '').replace(/\..*/, '').replace('T', '-');
  const dir = path.join(P.root, 'move-backup', stamp);
  fs.mkdirSync(dir, { recursive: true });
  library.save(true);
  for (const f of [P.library, P.config]) { try { fs.copyFileSync(f, path.join(dir, path.basename(f))); } catch {} }
  return dir;
}

function mapping() { return st.sources.map((s) => ({ from: s.from, to: s.to })); }
function copiedInfo(oldPath) { const r = recs.get(lc(oldPath)); return r ? { size: r.size, mtimeMs: r.dmtimeMs } : null; }

/** Point the library and the settings at the new places and save both. Safe to run twice. */
function applyNow() {
  const L = library.get(), cfg = config.get();
  const n = mp.rewriteLibrary(L, cfg, mapping(), copiedInfo);
  library.save(true);
  config.save();
  if (hub && hub.converter.forgetPaths) hub.converter.forgetPaths();
  st.result = n;
  return n;
}

function renameSources() {
  const done = [];
  try {
    for (const s of st.sources) {
      if (s.how !== 'rename') continue;
      if (fs.existsSync(s.to) && !fs.existsSync(s.from)) continue;           // already moved
      fs.renameSync(s.from, s.to);
      done.push(s);
    }
  } catch (e) {
    for (const s of done.reverse()) { try { fs.renameSync(s.to, s.from); } catch {} }
    throw e;
  }
}

async function finishSwitch() {
  const cv = hub.converter, pc = hub.phonecopy, pb = hub.playback;
  let held = false, quiet = null;
  setPhase('finishing');
  try {
    cv.hold(true); pc.hold(true); held = true;
    await Promise.all([cv.idle(), pc.idle()]);
    if (st.sources.some((s) => s.how === 'copy')) {
      for (let i = 0; ; i++) {
        const r = await syncPass(true);
        await verifyAll(); setPhase('finishing');
        if (!r.copied) break;
        if (i >= 3) throw new Pause('changing', 'Files in the old folders keep changing, so the copy cannot catch up. Stop whatever is writing to them, then press Continue.');
      }
    }
    if (rt.abort.signal.aborted) throw new Pause('cancel');
    if (!stillMatches()) throw new Pause('replan', 'The folders were changed while copying. Cancel this move and start it again.');

    st.backup = copyBackup();
    // the point of no return: from here a restart finishes the switch instead of asking again
    const renames = st.sources.some((s) => s.how === 'rename');
    if (renames) { quiet = pb.isActive(); pb.setActive(false); await sleep(1500); }
    setPhase('applying');
    try { renameSources(); } catch (e) {
      setPhase('finishing');
      throw new Pause('rename', `A folder could not be moved on the same drive: ${plainError(e)} Close any program that has it open, then press Continue.`);
    }
    const playItem = pb.state().currentId && library.find(pb.state().currentId);
    const playMoves = !!playItem && st.sources.some((s) => s.how === 'copy' && mp.isInside(playItem.cachePath || playItem.path, s.from));
    const n = applyNow();
    log.info(`move: switched ${n.items} videos, ${n.folders} folders, 3D folder ${n.cacheDir ? 'moved' : 'unchanged'}; backup in ${st.backup}`);
    st.finished = Date.now();
    setPhase(st.sources.some((s) => s.how === 'copy') ? 'switched' : 'done');
    library.rescan();
    if (quiet != null) pb.setActive(quiet);
    else if (playMoves) pb.playId(playItem.id);                  // carry on from the new place, so the old one is free
  } finally {
    if (held) { cv.hold(false); pc.hold(false); }
  }
}

// ------------------------------------------------------------------ running

async function run() {
  if (rt.running) return;
  rt.running = true; rt.abort = new AbortController(); rt.problems = null;
  try {
    if (!fs.existsSync(st.dest)) throw new Pause('gone', 'The destination is not there any more. Is the drive plugged in? Put it back, then press Continue.');
    if (st.sources.some((s) => s.how === 'copy')) {
      setPhase('copying');
      for (let pass = 0; pass < 3; pass++) {
        const r = await syncPass(false);
        await verifyAll(); setPhase('copying');
        if (!r.copied) break;
      }
    }
    await finishSwitch();
  } catch (e) {
    if (e instanceof Pause && e.code === 'cancel') { setPhase('cancelled'); log.info('move cancelled'); }
    else if (e instanceof Pause) { st.reason = { code: e.code, text: e.message, files: e.files || null }; st.phase = 'paused'; saveState(); log.warn(`move paused (${e.code}): ${e.message}`); }
    else { st.reason = { code: 'error', text: 'Something went wrong: ' + plainError(e), files: null }; st.phase = 'paused'; saveState(); log.error('move: ' + (e && e.stack || e)); }
  } finally {
    saveList(true);
    rt.running = false; rt.current = null;
    emit(true);
  }
}

async function start(dest) {
  if (busy()) throw new Error(busyWhy());
  const plan = await makePlan(dest, { bench: false });
  if (!plan.ok) throw new Error(plan.problem);
  clearFiles();
  st = {
    v: 1, id: crypto.randomBytes(4).toString('hex'), phase: 'copying', started: Date.now(), dest: plan.dest,
    sources: plan.sources.map((s) => ({ from: s.from, to: s.to, how: s.how, kind: s.kind, inside: s.inside, files: s.files, bytes: s.bytes })),
    left: plan.left, standalone: plan.standalone, totalBytes: plan.bytes, totalFiles: plan.files,
  };
  saveState();
  recs = new Map(); saveList(true);
  log.info(`move started to ${plan.dest}: ${plan.sources.map((s) => `${s.from} (${s.how})`).join(', ')}`);
  run();
}

async function resume() {
  if (!st || rt.running) return;
  if (!['paused', 'interrupted', 'cancelled'].includes(st.phase)) return;
  if (!recs.size) loadList();
  run();
}

async function cancel() {
  if (!st) return;
  if (st.phase === 'applying') throw new Error('It is too late to cancel: HoloLoop is switching over right now.');
  if (rt.running) { rt.abort.abort(); return; }
  if (['paused', 'interrupted'].includes(st.phase)) { setPhase('cancelled'); }
}

/** Forget a move that is not running. Nothing on the disks is touched. */
function forget() {
  if (!st || rt.running || ACTIVE.has(st.phase)) throw new Error('The move is still running.');
  if (st.phase === 'switched') throw new Error('Choose what to do with the old folders first.');
  clearFiles(); emit(true);
}

function keepOld() {
  if (!st || st.phase !== 'switched') return;
  st.cleanup = { choice: 'kept' }; setPhase('done');
}

/** Old folders to the Recycle Bin, one by one, only when Windows can really recycle them. */
async function trashOld() {
  if (!st || st.phase !== 'switched') return;
  const out = [];
  for (const s of st.sources.filter((x) => x.how === 'copy')) {
    const row = { path: s.from, result: null, text: '' };
    out.push(row);
    try {
      if (!fs.existsSync(s.from)) { row.result = 'gone'; row.text = 'It was already gone.'; continue; }
      const L = library.get();
      if (L.items.some((i) => mp.isInside(i.path, s.from) || (i.cachePath && mp.isInside(i.cachePath, s.from))) || L.folders.some((f) => mp.isInside(f, s.from))) {
        row.result = 'kept'; row.text = 'Something in the list still uses it, so it was left alone.'; continue;
      }
      const live = await scan(s.from, true);
      const bytes = live.files.reduce((a, f) => a + f.size, 0);
      const room = await binRoom(mp.driveLetter(s.from), bytes);
      if (!room.ok) { row.result = 'toobig'; row.text = `${room.why} It was not touched. Delete it by hand when you are ready.`; continue; }
      await hub.shell.trashItem(s.from);
      row.result = 'trashed'; row.text = 'Moved to the Recycle Bin.';
    } catch (e) {
      row.result = 'failed';
      row.text = `Windows could not move it to the Recycle Bin (${plainError(e)}). It was not touched. Delete it by hand when you are ready.`;
    }
  }
  st.cleanup = { choice: 'trash', rows: out };
  log.info('move: old folders: ' + out.map((o) => `${o.path} ${o.result}`).join('; '));
  setPhase('done');
}

// ------------------------------------------------------------------ after a restart

/** Called once at start, after the library and settings are loaded. */
function recover() {
  try { st = JSON.parse(fs.readFileSync(FILE_STATE, 'utf8')); } catch { st = null; return; }
  if (!st || !st.phase) { st = null; return; }
  if (['copying', 'verifying', 'finishing'].includes(st.phase)) {
    st.phase = 'interrupted'; st.interrupted = true; saveState();
    log.warn('a move to ' + st.dest + ' was stopped half way; it can be continued from the Videos page');
  } else if (st.phase === 'applying') {
    // the files were all checked; finish the switch
    loadList();
    try {
      renameSources();
      applyNow();
      st.finished = Date.now(); st.interrupted = true;
      st.phase = st.sources.some((s) => s.how === 'copy') ? 'switched' : 'done';
      saveState();
      log.warn('a move was cut off while switching; the switch was finished now');
    } catch (e) {
      st.phase = 'interrupted'; st.interrupted = true; saveState();
      log.error('could not finish a cut-off move: ' + e.message);
    }
  }
}

// ------------------------------------------------------------------ what the page sees

function describe() {
  if (!st) return null;
  const now = Date.now();
  let speed = 0;
  if (rt.samples.length > 1) { const a = rt.samples[0], b = rt.samples[rt.samples.length - 1]; if (b[0] > a[0]) speed = (b[1] - a[1]) / ((b[0] - a[0]) / 1000); }
  const verifying = st.phase === 'verifying';
  const total = verifying ? rt.vTotal : rt.totalBytes, done = verifying ? rt.vDone : rt.doneBytes + rt.curBytes;
  return {
    phase: st.phase, active: ACTIVE.has(st.phase), running: rt.running, dest: st.dest, started: st.started, interrupted: !!st.interrupted,
    sources: st.sources.map((s) => ({ from: s.from, to: s.to, how: s.how, kind: s.kind, bytes: s.bytes || 0 })),
    left: st.left || [], standalone: st.standalone || 0,
    progress: { total: total || st.totalBytes || 0, done, files: rt.totalFiles, filesDone: rt.doneFiles, speed, current: rt.current,
      eta: speed > 0 && total ? Math.max(0, (total - done) / speed) : null },
    reason: st.reason || null, result: st.result || null, cleanup: st.cleanup || null, backup: st.backup || null, now,
  };
}

// A move that is running, or waiting for an answer, holds the folder list still. A cancelled one does not:
// the list can change, and carrying on later notices it and asks to start again.
function busy() { return !!st && (ACTIVE.has(st.phase) || st.phase === 'paused' || st.phase === 'interrupted'); }
function busyWhy() {
  if (!st) return '';
  if (st.phase === 'paused' || st.phase === 'interrupted') return 'A move is waiting for you. Open it from the Videos page to carry on or cancel it first.';
  return 'The videos are being moved. Wait for that to finish first.';
}

function init(h) {
  hub = h;
  hub.mover = api;
}

const api = {
  init, recover, describe, plan: makePlan, start, resume, cancel, forget, keepOld, trashOld, binRoom, driveInfo,
  busy, busyWhy,
  onStatus: (f) => { listeners.add(f); return () => listeners.delete(f); },
};
module.exports = api;
