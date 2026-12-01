/**
 * @name Demo: public audio
 * @description Search for “crowd” to try the optional Emotecraft search extension.
 * @version 1.0
 *
 * Import this local JS in Custom Sources, then select it. For manual track import,
 * use platform "demo" and musicInfo {"songmid":"crowd","name":"Concert crowd"}.
 * Remove the search listener below to try a resolution-only LX-style script.
 *
 * Trusted local scripts only. This is not an OS sandbox or a per-script memory
 * quota: large JS allocations and native built-ins can still exhaust resources
 * or exceed the interpreter deadline. There is no Node/Electron/DOM API.
 * lx.request is callback-based, available only during search/resolution, and
 * limited to four direct HTTP(S) requests per action (GET, HEAD or POST, no
 * redirects/system proxy, at most 512 KiB per response). The preflight rejects
 * private addresses but does not pin DNS, so do not treat it as SSRF isolation.
 * Read-only Promise-style LX handlers are the supported baseline; LX utils,
 * lyric/pic operations, multipart requests and upstream auto-updates are omitted.
 */
const { EVENT_NAMES, on, send } = lx;

on(EVENT_NAMES.request, ({ source, action, info }) => {
  const id = info.musicInfo.meta?.songId ?? info.musicInfo.songmid;
  if (source === 'demo' && action === 'musicUrl' && id === 'crowd') {
    return Promise.resolve('https://raw.githubusercontent.com/mdn/webaudio-examples/5582dbc39f241117c27c516b21243b041dc69fcb/voice-change-o-matic/audio/concert-crowd.mp3');
  }
  return Promise.reject(new Error('Unknown demo track'));
});

// Emotecraft extension: register a separate search listener with ({query}).
// Each result supplies its resolver platform and the original LX musicInfo object.
on(EVENT_NAMES.search, ({ query }) => {
  if (!'concert crowd'.includes(query.toLowerCase())) return [];
  return [{ platform: 'demo', title: 'Concert crowd', musicInfo: { songmid: 'crowd', name: 'Concert crowd' } }];
});

send(EVENT_NAMES.inited, { sources: { demo: { name: 'Public demo', type: 'music', actions: ['musicUrl'], qualitys: ['128k'] } } });
