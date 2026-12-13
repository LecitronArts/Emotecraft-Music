'use strict';
const fs = require('node:fs');
const path = require('node:path');
const {performance} = require('node:perf_hooks');
const {setTimeout: delay} = require('node:timers/promises');
// Use only the selected upstream modules, not the HTTP server entry point.
const root = path.dirname(require.resolve('@neteasecloudmusicapienhanced/api'));
const respond = process.stdout.write.bind(process.stdout);
for (const level of ['log', 'info', 'warn', 'debug', 'error']) console[level] = () => {};
process.env.DOTENV_CONFIG_QUIET = 'true';
const text = (value, max) => typeof value === 'string' ? value.slice(0, max) : '';
const id = value => /^\d{1,24}$/.test(String(value)) ? String(value) : '';
const upstream = operation => require(path.join(root, 'module', operation + '.js'));
const transport = () => require(path.join(root, 'util/request.js'));
function cover(value) {
  const address = text(value, 1500);
  try {
    const url = new URL(address);
    if (url.hostname.endsWith('.music.126.net') && ['http:', 'https:'].includes(url.protocol)) {
      url.protocol = 'https:';
      url.searchParams.set('param', '240y240');
      return url.toString();
    }
  } catch { }
  return address;
}
const retryableReads = new Set(['cloudsearch', 'song_url', 'lyric', 'user_account', 'user_playlist', 'playlist_track_all']);
const timeoutMs = 6500;
const isTimeout = error => error?.code === 'ETIMEDOUT' || error?.code === 'ECONNABORTED' ||
  /^timeout of \d+ms exceeded$/i.test(error?.body?.msg ?? '');
const isTransient = error => isTimeout(error) || [502, 503, 504].includes(Number(error?.body?.code ?? error?.status));
const timeoutFailure = () => Object.assign(new Error('request deadline'), {code: 'ETIMEDOUT'});
function options(query, cookie = {}) { return {...query, cookie, randomCNIP: false, timeout: timeoutMs}; }
async function call(operation, query, cookie) {
  const send = transport();
  // Share one retry and one time budget across all HTTP legs (playlist details + songs).
  // Leave headroom for worker startup and IPC under Java's 15-second process limit.
  const deadline = performance.now() + 13200;
  let mayRetry = retryableReads.has(operation);
  const { body } = await upstream(operation)(options(query, cookie), async (uri, data, settings) => {
    while (true) {
      const remaining = Math.floor(deadline - performance.now());
      if (remaining <= 0) throw timeoutFailure();
      try {
        const response = await send(uri, data, {...settings, timeout: Math.min(timeoutMs, remaining)});
        if (isTransient(response)) throw response;
        return response;
      } catch (error) {
        if (!mayRetry || !isTransient(error)) throw error;
        const backoff = 150 + Math.floor(Math.random() * 150);
        if (deadline - performance.now() <= backoff + 500) throw error;
        mayRetry = false;
        await delay(backoff);
      }
    }
  });
  if (Number(body?.code) !== 200) throw Object.assign(new Error('upstream'), {body});
  return body;
}
function songs(rows, limit) {
  if (!Array.isArray(rows)) throw new Error('upstream shape');
  return rows.slice(0, limit).flatMap(song => {
    const songId = id(song?.id);
    const name = text(song?.name, 180);
    if (!songId || !name.trim()) return [];
    const artists = song.ar ?? song.artists;
    const fee = typeof song.fee === 'number' && Number.isSafeInteger(song.fee) ? song.fee : undefined;
    return [{songId, name, fee, singer: Array.isArray(artists) ? artists.slice(0, 12).map(a => text(a?.name, 60)).filter(Boolean).join(' / ').slice(0, 240) : '',
      albumName: text((song.al ?? song.album)?.name, 180), img: cover((song.al ?? song.album)?.picUrl), duration: Number(song.dt ?? song.duration) || 0}];
  });
}
function playlists(rows, limit) {
  if (!Array.isArray(rows)) throw new Error('playlists');
  return rows.slice(0, limit).flatMap(p => id(p?.id) ? [{id:id(p.id), name:text(p.name,180),
    count:Math.max(0, Math.min(2147483647, Math.trunc(Number(p.trackCount) || 0))), cover:cover(p.coverImgUrl)}] : []);
}
function sessionCookies(raw) {
  const cookies = {};
  for (const part of String(raw ?? '').split(';')) {
    const pair = /^(MUSIC_U|MUSIC_R_T|__csrf)=([^;\s\x00-\x1f\x7f-\x9f]{1,4096})$/.exec(part.trim());
    if (pair) cookies[pair[1]] = pair[2];
  }
  return cookies;
}
const modules = ['cloudsearch','song_url','lyric','login_qr_key','login_qr_create','login_qr_check','user_account','user_playlist','playlist_track_all','logout'];
async function main() {
  const {action, value, session, offset} = JSON.parse(fs.readFileSync(0, 'utf8'));
  const cookie = sessionCookies(session);
  if (action === 'verify') {
    return [transport(), ...modules.map(upstream)].every(module => typeof module === 'function') &&
      typeof require(require.resolve('qrcode', {paths:[root]})).create === 'function';
  }
  if (action === 'qr-start') {
    const result = await call('login_qr_key', {});
    const key = result.data?.unikey;
    if (typeof key !== 'string' || !/^[\w-]{1,256}$/.test(key)) throw new Error('qr key');
    const {body} = await upstream('login_qr_create')({key});
    const qr = require(require.resolve('qrcode', {paths:[root]})).create(body.data.qrurl, {errorCorrectionLevel:'M'}).modules;
    return {key, size: qr.size, bits: Array.from(qr.data).join('')};
  }
  if (action === 'qr-check' && typeof value === 'string' && /^[\w-]{1,256}$/.test(value)) {
    let failure, raw;
    const send = transport();
    // This upstream wrapper may throw while handling its own transport rejection.
    const {body} = await upstream('login_qr_check')(options({key:value}), async (...args) => {
      try { return raw = await send(...args); }
      catch (error) { failure = error; throw error; }
    }).catch(error => { throw failure ?? error; });
    const code = Number(body?.code);
    if (![800,801,802,803].includes(code)) throw new Error('qr status');
    if (code !== 803) return {code};
    const cookies = sessionCookies(raw?.body?.cookie);
    for (const header of raw?.cookie ?? []) Object.assign(cookies, sessionCookies(header.split(';', 1)[0]));
    if (!cookies.MUSIC_U) return {code};
    const token = Object.entries(cookies).map(([name, value]) => `${name}=${value}`).join(';');
    return {code, token};
  }
  if (action === 'account') {
    const body = await call('user_account', {}, cookie);
    if (body.profile === null && body.account === null) {
      throw Object.assign(new Error('not signed in'), {body:{code:401}});
    }
    const uid = id(body.profile?.userId) || id(body.account?.id);
    return {uid, name:text(body.profile?.nickname,180), avatar:cover(body.profile?.avatarUrl)};
  }
  if (action === 'logout') { await call('logout', {}, cookie); return true; }
  if ((action === 'playlists' || action === 'playlist-songs') && id(value) && Number.isSafeInteger(offset) && offset >= 0 && offset <= 100000) {
    const limit = 30;
    if (action === 'playlists') {
      const body = await call('user_playlist', {uid:value, offset, limit}, cookie);
      return {rows:playlists(body.playlist, limit), more:!!body.more};
    }
    const body = await call('playlist_track_all', {id:value, offset, limit}, cookie);
    return {rows:songs(body.songs,limit)};
  }
  if (action === 'search-playlists' && typeof value === 'string' && value.trim() && value.length <= 256 &&
      Number.isSafeInteger(offset) && offset >= 0 && offset <= 100000) {
    const limit = 30;
    const body = await call('cloudsearch', {keywords:value, type:1000, offset, limit});
    const result = body.result ?? {};
    const rows = result.playlists ?? [];
    return {rows:playlists(rows, limit), more:rows.length > 0 && offset + limit <= 100000 &&
      (typeof result.hasMore === 'boolean' ? result.hasMore : offset + limit < Number(result.playlistCount))};
  }
  if (action === 'search' && typeof value === 'string' && value.length > 0 && value.length <= 256 &&
      Number.isSafeInteger(offset) && offset >= 0 && offset <= 100000) {
    const limit = 30;
    const body = await call('cloudsearch', {keywords: value, type: 1, offset, limit}, cookie);
    const result = body.result ?? {}, raw = result.songs ?? [];
    const rows = songs(raw, limit), next = offset + Math.min(limit, raw.length);
    const more = typeof result.hasMore === 'boolean' ? result.hasMore :
      (result.songCount != null ? next < Number(result.songCount) : raw.length >= limit);
    return {rows, next: rows.length && more && next <= 100000 ? next : -1};
  }
  if (action === 'lyric' && id(value)) {
    const body = await call('lyric', {id: value});
    return {code: 200, lrc: {lyric: text(body.lrc?.lyric, 16000)}, tlyric: {lyric: text(body.tlyric?.lyric, 16000)}};
  }
  if (action === 'resolve' && id(value)) {
    const body = await call('song_url', {id: value, br: 128000}, cookie);
    if (!Array.isArray(body.data)) throw new Error('upstream shape');
    const row = body.data.find(entry => id(entry?.id) === value);
    return row && Number(row.code) === 200 && !row.freeTrialInfo ? text(row.url, 4096) : '';
  }
  throw new Error('invalid request');
}
main().then(result => respond(JSON.stringify({result})), error => respond(JSON.stringify({error: isTimeout(error) ? 'timeout' : [301,401].includes(Number(error?.body?.code)) ? 'expired' : 'upstream'})));
