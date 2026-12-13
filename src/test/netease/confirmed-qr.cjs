'use strict';
const assert = require('node:assert/strict');
const path = require('node:path');
const {spawnSync} = require('node:child_process');
const [worker, modules] = process.env.EMUSIC_NETEASE_TEST?.split('\n') ?? process.argv.slice(2);
const upstream = path.dirname(require.resolve('@neteasecloudmusicapienhanced/api', {paths: [modules]}));
if (process.env.EMUSIC_NETEASE_TEST) {
  const transport = require.resolve(path.join(upstream, 'util/request.js'));
  const {cookieToJson} = require(path.join(upstream, 'util/index.js'));
  let searches = 0;
  require.cache[transport] = {exports: async (uri, data, options) => {
    if (uri.includes('cloudsearch') && data.type === 1000) {
      assert.equal(data.s, 'fixture');
      assert.equal(data.limit, 30);
      assert.ok(!JSON.stringify(options.cookie).includes('do-not-send'));
      return {body: {code: 200, result: data.offset === 60 ? {} : {
        playlists: [{id: data.offset + 123, name: 'Public Mix', trackCount: 42, coverImgUrl: 'http://p1.music.126.net/cover'}],
        playlistCount: 31
      }}};
    }
    if (uri === '/api/v6/playlist/detail') {
      assert.equal(data.id, '123');
      return {body: {code: 200, playlist: {trackIds: [{id: 987}]}}};
    }
    if (uri === '/api/v3/song/detail') {
      assert.equal(data.c, '[{"id":987}]');
      return {body: {code: 200, songs: [{id: 987, name: 'Public Track'}]}};
    }
    if (uri.includes('cloudsearch')) {
      const scenario = process.env.EMUSIC_NETEASE_SCENARIO;
      searches++;
      if (scenario === 'expired') {
        if (searches > 1) throw new Error('expired session was retried');
        throw {status: 401, body: {code: 401}};
      }
      if (scenario === 'timeout' || searches === 1) {
        if (searches > 2) throw new Error('retry budget exceeded');
        throw {status: 502, body: {code: 502, msg: 'timeout of 6500ms exceeded'}};
      }
      return {body: {code: 200, result: {songCount: 2, songs: [{id: 123 + data.offset, name: 'Recovered'}]}}};
    }
    if (uri === '/api/login/qrcode/client/login' && process.env.EMUSIC_NETEASE_SCENARIO === 'timeout') {
      if (++searches > 1) throw new Error('QR poll was retried');
      throw {status: 502, body: {code: 502, msg: 'timeout of 6500ms exceeded'}};
    }
    if (uri === '/api/login/qrcode/client/login') return {body: {code: 803}, cookie: [
      'MUSIC_U=old; Path=/', 'MUSIC_U=fixture==; Path=/', '__csrf=fixture; Path=/',
      'MUSIC_R_T=fixture; Path=/', 'unrelated=not-saved; Path=/'
    ]};
    if (uri === '/api/nuser/account/get') {
      const cookies = typeof options.cookie === 'string' ? cookieToJson(options.cookie) : options.cookie;
      if (cookies.MUSIC_U !== 'fixture==' || cookies.__csrf !== 'fixture' || cookies.unrelated) {
        return {body: {code: 301}};
      }
      return {body: {code: 200, account: {id: 123}, profile: {userId: 123, nickname: 'Fixture'}}};
    }
    throw new Error('Unexpected fixture request');
  }};
} else {
  function call(input, scenario = '') {
    const run = spawnSync(process.execPath, ['--require', __filename, worker], {
      input: JSON.stringify(input), encoding: 'utf8', timeout: 5000,
      env: {...process.env, EMUSIC_NETEASE_SCENARIO: scenario, NODE_PATH: path.join(modules, 'node_modules'), EMUSIC_NETEASE_TEST: [worker, modules].join('\n')}
    });
    assert.equal(run.status, 0, 'worker must exit successfully');
    return JSON.parse(run.stdout);
  }
  const poll = call({action: 'qr-check', value: 'confirmed-fixture'}).result;
  assert.equal(poll?.code, 803, 'phone confirmation must produce an authenticated handoff');
  const profile = call({action: 'account', session: poll.token});
  assert.equal(profile.result?.uid, '123', 'confirmed QR must lead to an authenticated profile request');
  assert.equal(poll.token.split(';').filter(pair => pair.startsWith('MUSIC_U=')).length, 1, 'only one auth cookie survives');
  const search = {action: 'search', value: 'fixture', offset: 0};
  const first = call(search, 'recover').result;
  assert.equal(first.rows[0].name, 'Recovered');
  assert.equal(first.next, 1);
  const last = call({...search, offset: first.next}, 'recover').result;
  assert.equal(last.rows[0].songId, '124');
  assert.equal(last.next, -1);
  assert.deepEqual(call(search, 'timeout'), {error: 'timeout'});
  assert.deepEqual(call(search, 'expired'), {error: 'expired'});
  assert.deepEqual(call({action: 'qr-check', value: 'confirmed-fixture'}, 'timeout'), {error: 'timeout'});
  const playlists = {action: 'search-playlists', value: 'fixture', offset: 0, session: 'MUSIC_U=do-not-send'};
  assert.deepEqual(call(playlists).result, {rows: [{id: '123', name: 'Public Mix', count: 42,
    cover: 'https://p1.music.126.net/cover?param=240y240'}], more: true});
  assert.equal(call({...playlists, offset: 30}).result?.rows[0]?.id, '153');
  assert.equal(call({...playlists, offset: 30}).result?.more, false);
  assert.deepEqual(call({...playlists, offset: 60}).result, {rows: [], more: false});
  assert.equal(call({action: 'playlist-songs', value: '123', offset: 0}).result?.rows[0]?.songId, '987');
  console.log('PASS: QR login handoff, transient recovery, retry exhaustion, expired session, QR timeout, anonymous playlist search and track listing');
}
