'use strict';

// Only this worker reads stdin and writes stdout. The guest receives plain JS values, never Node objects.
const vm = require('node:vm');
const readline = require('node:readline');
const crypto = require('node:crypto');
const zlib = require('node:zlib');
const { setTimeout: sleep } = require('node:timers/promises');
const statements = readline.createInterface({ input: process.stdin, crlfDelay: Infinity, terminal: false });
const MAX_MESSAGE = 2 * 1024 * 1024;
const send = value => process.stdout.write(JSON.stringify(value) + '\n');
const fail = (code, line = 0) => send({ kind: 'error', code, line });
const sourceName = 'custom-source.js';
const sourceLine = e => Number((/\bcustom-source\.js:(\d+)/.exec(String(e?.stack || '')) || [])[1]) || 0;

// Only a JSON string crosses this boundary in either direction. Never expose host objects or errors.
const utility = (name, json) => {
  try {
    if (typeof json !== 'string' || json.length > MAX_MESSAGE) return '';
    const args = JSON.parse(json);
    const bytes = value => Buffer.from(value, 'base64');
    let result;
    switch (name) {
      case 'from':
        if (args[0]?.length > MAX_MESSAGE || args[0]?.data?.length > MAX_MESSAGE) return '';
        result = Buffer.from(...args); break;
      case 'toString': return JSON.stringify(bytes(args[0]).toString(args[1], args[2], args[3]));
      case 'md5': return JSON.stringify(crypto.createHash('md5').update(Array.isArray(args[0]) ? Buffer.from(args[0]) : args[0]).digest('hex'));
      case 'randomBytes':
        if (!Number.isInteger(args[0]) || args[0] < 0 || args[0] > 512 * 1024) return '';
        result = crypto.randomBytes(args[0]); break;
      case 'aesEncrypt': {
        const cipher = crypto.createCipheriv(args[1], bytes(args[2]), args[3] == null ? null : bytes(args[3]));
        result = Buffer.concat([cipher.update(bytes(args[0])), cipher.final()]);
        break;
      }
      case 'rsaEncrypt': {
        const buffer = bytes(args[0]);
        result = crypto.publicEncrypt({ key: args[1], padding: crypto.constants.RSA_NO_PADDING },
          Buffer.concat([Buffer.alloc(128 - buffer.length), buffer]));
        break;
      }
      case 'inflate': result = zlib.inflateSync(bytes(args[0]), { maxOutputLength: 512 * 1024 }); break;
      case 'deflate': result = zlib.deflateSync(bytes(args[0])); break;
      default: return '';
    }
    return result.length <= 512 * 1024 ? JSON.stringify(result.toString('base64')) : '';
  } catch { return ''; }
};

// The injected closures are created inside the guest realm. Java mediates each network request.
const bootstrap = String.raw`
(function(metadata, utility) {
  'use strict';
  const apply = Reflect.apply, parse = JSON.parse;
  const stringify = JSON.stringify, isArray = Array.isArray;
  const clone = value => parse(stringify(value));
  const resolve = Promise.resolve.bind(Promise), then = Promise.prototype.then;
  const events = Object.freeze({ request: 'request', inited: 'inited', updateAlert: 'updateAlert' });
  const BaseBytes = Uint8Array;
  const alphabet = 'ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/';
  const toBase64 = value => {
    if (!(value instanceof BaseBytes)) throw TypeError('Expected a buffer');
    if (value.length > 512 * 1024) throw Error('LX buffer exceeds size limit');
    let result = '';
    for (let i = 0; i < value.length; i += 3) {
      const a = value[i], b = value[i + 1] ?? 0, c = value[i + 2] ?? 0;
      result += alphabet[a >> 2] + alphabet[((a & 3) << 4) | (b >> 4)]
        + (i + 1 < value.length ? alphabet[((b & 15) << 2) | (c >> 6)] : '=')
        + (i + 2 < value.length ? alphabet[c & 63] : '=');
    }
    return result;
  };
  class LxBytes extends BaseBytes {
    toString(format = 'utf8', start, end) { return call('toString', [toBase64(this), format, start ?? 0, end ?? this.length]); }
    toJSON() { return { type: 'Buffer', data: Array.from(this) }; }
  }
  const fromBase64 = encoded => {
    const padding = encoded.endsWith('==') ? 2 : encoded.endsWith('=') ? 1 : 0;
    const result = new LxBytes(encoded.length / 4 * 3 - padding);
    for (let i = 0, n = 0; i < encoded.length; i += 4) {
      const a = alphabet.indexOf(encoded[i]), b = alphabet.indexOf(encoded[i + 1]);
      const c = alphabet.indexOf(encoded[i + 2]) & 63, d = alphabet.indexOf(encoded[i + 3]) & 63;
      result[n++] = (a << 2) | (b >> 4);
      if (n < result.length) result[n++] = (b << 4) | (c >> 2);
      if (n < result.length) result[n++] = (c << 6) | d;
    }
    return result;
  };
  const call = (op, args) => {
    const result = utility(op, stringify(args));
    if (!result) throw Error('Invalid or oversized LX utility input');
    return parse(result);
  };
  const binary = (op, args) => fromBase64(call(op, args));
  const utils = Object.freeze({
    buffer: Object.freeze({
      from(value, ...options) {
        if (value instanceof BaseBytes) return fromBase64(toBase64(value));
        if (ArrayBuffer.isView(value)) return LxBytes.from(value);
        if (value instanceof ArrayBuffer) return new LxBytes(value, ...options);
        return binary('from', [value, ...options]);
      },
      bufToString(value, format) {
        if (typeof value === 'string') value = binary('from', [value, 'binary']);
        return call('toString', [toBase64(value), format ?? 'utf8', 0, value.length]);
      }
    }),
    crypto: Object.freeze({
      md5: value => call('md5', [value instanceof BaseBytes ? Array.from(value) : value]),
      randomBytes: size => binary('randomBytes', [size]),
      aesEncrypt: (value, mode, key, iv) => binary('aesEncrypt', [toBase64(value), mode,
        typeof key === 'string' ? toBase64(binary('from', [key])) : toBase64(key),
        iv == null ? null : typeof iv === 'string' ? toBase64(binary('from', [iv])) : toBase64(iv)]),
      rsaEncrypt: (value, key) => binary('rsaEncrypt', [toBase64(value), key])
    }),
    zlib: Object.freeze({
      inflate: async value => binary('inflate', [toBase64(value)]),
      deflate: async value => binary('deflate', [toBase64(value)])
    })
  });
  const pending = [];
  let alert, alerted = false, initSent = false;
  const timers = new Map();
  const now = Date.now.bind(Date), toNumber = Number, finite = Number.isFinite, truncate = Math.trunc;
  let nextTimerId = 0;
  const schedule = (repeat, callback, delay, args) => {
    if (typeof callback !== 'function') throw TypeError('LX timers require a function');
    if (timers.size >= 32) throw Error('Too many LX timers');
    const milliseconds = toNumber(delay);
    const interval = finite(milliseconds) ? Math.min(2147483647, Math.max(1, truncate(milliseconds))) : 1;
    const id = ++nextTimerId;
    timers.set(id, { callback, args, repeat, interval, due: now() + interval });
    return id;
  };
  const clearTimer = id => { timers.delete(toNumber(id)); };
  Object.defineProperties(globalThis, {
    setTimeout: { value: (callback, delay, ...args) => schedule(false, callback, delay, args) },
    setInterval: { value: (callback, delay, ...args) => schedule(true, callback, delay, args) },
    clearTimeout: { value: clearTimer },
    clearInterval: { value: clearTimer }
  });
  const earliestTimer = () => {
    let next;
    for (const entry of timers) if (!next || entry[1].due < next[1].due) next = entry;
    return next;
  };
  let resolver, search, initialized, searching, outcome;
  const inflight = new Map();
  const reject = Promise.reject.bind(Promise);
  const api = Object.freeze({
    EVENT_NAMES: events, currentScriptInfo: Object.freeze(clone(metadata)), version: '2.0.0', env: 'desktop', utils,
    on(event, handler) {
      if (typeof handler !== 'function') return reject(TypeError('Invalid LX listener'));
      if (event === events.request) resolver = handler;
      else if (event === 'search') search = handler; // Emotecraft extension, outside EVENT_NAMES.
      else return reject(Error('Unsupported LX listener'));
      return resolve();
    },
    send(event, data) {
      if (event === events.updateAlert) {
        if (alerted) return reject(Error('The update alert can only be called once'));
        alerted = true;
        if (!data || typeof data.log !== 'string' || !data.log) return reject(Error('Update log is required'));
        alert = { kind: 'alert', log: data.log.slice(0, 1024) };
        if (typeof data.updateUrl === 'string' && data.updateUrl.length <= 1024 && /^https?:\/\/[^\s]+$/.test(data.updateUrl)) {
          alert.updateUrl = data.updateUrl;
        }
        return resolve();
      }
      if (initSent || event !== events.inited) return reject(Error('Invalid LX initialization event'));
      initSent = true;
      initialized = data;
      return resolve();
    },
    request(url, options, callback) {
      if (typeof options === 'function') { callback = options; options = null; }
      if (typeof callback !== 'function') throw Error('Invalid LX callback');
      const request = { url, options: options ?? null, callback, cancelled: false };
      if (pending.length >= 32) throw Error('Too many pending requests');
      pending.push(request);
      return () => { request.cancelled = true; };
    }
  });
  Object.defineProperty(globalThis, 'lx', { value: api });
  Object.defineProperty(globalThis, 'SharedArrayBuffer', { value: undefined });
  Object.defineProperty(globalThis, 'Atomics', { value: undefined });
  const noop = () => {};
  Object.defineProperty(globalThis, 'console', { value: Object.freeze({
    log: noop, debug: noop, info: noop, warn: noop, error: noop, trace: noop,
    assert: noop, dir: noop, table: noop, time: noop, timeEnd: noop, clear: noop
  }) });
  return Object.freeze({
    timerDelay() {
      const entry = earliestTimer();
      return entry ? Math.max(0, entry[1].due - now()) : null;
    },
    fireTimer() {
      const entry = earliestTimer();
      if (!entry || entry[1].due > now()) return;
      const [id, timer] = entry;
      if (timer.repeat) timer.due = now() + timer.interval;
      else timers.delete(id);
      apply(timer.callback, globalThis, timer.args);
    },
    initialize() {
      if (!initialized || typeof resolver !== 'function' || inflight.size || pending.some(item => !item.cancelled)) return null;
      return stringify({ sources: initialized.sources, searchable: typeof search === 'function' });
    },
    start(event, data) {
      outcome = undefined;
      searching = event === 'search';
      const handler = searching ? search : resolver;
      if (typeof handler !== 'function') throw Error('No LX handler');
      const value = apply(handler, api, [data]);
      if (!searching && (value == null || typeof value.then !== 'function')) throw Error('LX request handler must return a Promise');
      apply(then, resolve(value), [value => { outcome = { kind: 'result', value }; },
        () => { outcome = { kind: 'error', code: 'EXECUTION', line: 0 }; }]);
    },
    takeAlert() {
      const value = alert ? stringify(alert) : null;
      alert = undefined;
      return value;
    },
    finish() {
      inflight.clear();
      pending.length = 0;
      timers.clear();
      outcome = undefined;
    },
    next(id) {
      if (outcome) {
        if (!searching || outcome.kind !== 'result') return stringify(outcome);
        const value = outcome.value;
        if (!isArray(value) || value.length > 30) return stringify({ kind: 'result', value: null });
        // Frame rows separately so malformed or oversized rows cannot exhaust the host's envelope parser.
        const rows = [];
        for (let i = 0; i < value.length; i++) {
          let row = null;
          try {
            const encoded = stringify(value[i]);
            if (typeof encoded === 'string' && encoded.length <= 16 * 1024) row = encoded;
          } catch { /* Treat non-serializable rows as invalid. */ }
          rows[i] = row;
        }
        return stringify({ kind: 'result', value: rows });
      }
      for (const [key, request] of inflight) {
        if (request.cancelled) {
          inflight.delete(key);
          return stringify({ kind: 'cancel', id: key });
        }
      }
      let current;
      do { current = pending.shift(); } while (current?.cancelled);
      if (!current) return null;
      inflight.set(id, current);
      const options = current.options;
      const packed = options && { ...options };
      if (options?.body instanceof BaseBytes) {
        delete packed.body;
        packed.binaryBody = toBase64(options.body);
      }
      if (options?.formData && typeof options.formData === 'object') {
        packed.formData = Object.fromEntries(Object.entries(options.formData).map(([key, value]) => {
          const item = value instanceof BaseBytes ? { buffer: value } : value;
          return [key, item?.buffer instanceof BaseBytes ? {
            binary: toBase64(item.buffer), filename: item.filename, contentType: item.content_type
          } : value];
        }));
      }
      return stringify({ kind: 'request', url: current.url, options: packed });
    },
    reply(id, response) {
      const item = inflight.get(id);
      inflight.delete(id);
      if (!item || item.cancelled) return;
      if (response.error) item.callback(Error(response.error), null, null);
      else {
        if (typeof response.raw === 'string') {
          const text = call('toString', [response.raw, 'utf8', 0, response.bytes]);
          response.raw = fromBase64(response.raw);
          response.body = response.jsonBody ? parse(text) : text;
          delete response.jsonBody;
        }
        item.callback(null, response, response.body);
      }
    }
  });
})`;

// Only classify guest errors. Each command gets its own budget and no pending HTTP replies carry over.
(async () => {
  try {
    if (Number(process.versions.node.split('.')[0]) < 22 || !process.permission) return fail('RUNTIME');
    const input = statements[Symbol.asyncIterator]();
    const read = async () => {
      const { done, value } = await input.next();
      if (done) return null;
      if (value.length > MAX_MESSAGE) throw Error('Invalid worker input');
      return JSON.parse(value);
    };
    const start = await read();
    if (!start) return;
    const context = vm.createContext(Object.create(null), { microtaskMode: 'afterEvaluate', codeGeneration: { wasm: false } });
    const options = { timeout: 2500, displayErrors: false };
    const run = code => vm.runInContext(code, context, options);
    context.__lxBootstrapUtility = utility;
    run(`const __emusicHooks = ${bootstrap}(${JSON.stringify({ ...start.metadata, rawScript: start.script })}, __lxBootstrapUtility);
      delete globalThis.__lxBootstrapUtility;`);
    let script;
    try { script = new vm.Script(start.script, { filename: sourceName, displayErrors: false }); }
    catch (e) { return fail('SYNTAX', sourceLine(e)); }
    script.runInContext(context, options);
    let incoming;
    let nextRequest = 0;
    const peek = () => incoming ??= read();
    const consume = async () => {
      const message = await peek();
      incoming = undefined;
      return message;
    };
    const output = text => {
      if (typeof text !== 'string' || Buffer.byteLength(text) > MAX_MESSAGE - 256) {
        throw Object.assign(Error('LX output exceeds limit'), { code: 'LX_LIMIT' });
      }
      return JSON.parse(text);
    };
    const execute = async initializing => {
      let requests = 0, timerSteps = 0;
      const active = new Set();
      const finish = () => {
        for (const id of active) send({ kind: 'cancel', id });
        run('__emusicHooks.finish()');
      };
      const abort = code => {
        finish();
        return fail(code);
      };
      for (;;) {
        const alert = run('__emusicHooks.takeAlert()');
        if (alert !== null) send(output(alert));
        const initialized = initializing && run('__emusicHooks.initialize()');
        if (initialized) {
          finish();
          return send({ kind: 'result', value: output(initialized) });
        }
        const message = run(`__emusicHooks.next(${nextRequest + 1})`);
        if (message !== null) {
          const next = output(message);
          if (next.kind === 'cancel') {
            if (active.delete(next.id)) send(next);
          } else if (next.kind === 'request') {
            if (++requests > 4) return abort('LIMIT');
            active.add(++nextRequest);
            send({ ...next, id: nextRequest });
          } else {
            finish();
            return send(next);
          }
          continue;
        }
        const delay = run('__emusicHooks.timerDelay()');
        if (delay === null && !active.size) return abort(initializing ? 'INITIALIZATION' : 'EXECUTION');
        const wake = new AbortController();
        let event;
        try {
          event = delay === null ? await peek() : await Promise.race([
            peek(), sleep(Math.min(2147483647, delay), false, { signal: wake.signal })
          ]);
        } finally { wake.abort(); }
        if (event === false) {
          if (++timerSteps > 128) return abort('LIMIT');
          run('__emusicHooks.fireTimer()');
        } else {
          await consume();
          if (event === null) return abort('RUNTIME');
          if (!active.delete(event.id)) continue;
          run(`__emusicHooks.reply(${event.id}, JSON.parse(${JSON.stringify(JSON.stringify(event.response))}))`);
        }
      }
    };
    await execute(true);
    for (;;) {
      const action = await consume();
      if (!action) return;
      if (typeof action.event !== 'string') continue; // A reply that raced completion or cancellation.
      try {
        run(`__emusicHooks.start(${JSON.stringify(action.event)}, JSON.parse(${JSON.stringify(JSON.stringify(action.data))}))`);
        await execute(false);
      } catch (e) {
        if (e?.code !== 'ERR_SCRIPT_EXECUTION_TIMEOUT') run('__emusicHooks.finish()');
        fail(['ERR_SCRIPT_EXECUTION_TIMEOUT', 'LX_LIMIT'].includes(e?.code) ? 'LIMIT' : 'EXECUTION', sourceLine(e));
      }
    }
  } catch (e) {
    fail(['ERR_SCRIPT_EXECUTION_TIMEOUT', 'LX_LIMIT'].includes(e?.code) ? 'LIMIT' : 'EXECUTION', sourceLine(e));
  } finally { statements.close(); }
})();
