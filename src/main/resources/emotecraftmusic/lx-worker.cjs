'use strict';

// Only this worker reads stdin and writes stdout. The guest receives plain JS values, never Node objects.
const vm = require('node:vm');
const readline = require('node:readline');
const { setTimeout: sleep } = require('node:timers/promises');
const statements = readline.createInterface({ input: process.stdin, crlfDelay: Infinity, terminal: false });
const MAX_MESSAGE = 2 * 1024 * 1024;
const send = value => process.stdout.write(JSON.stringify(value) + '\n');
const fail = (code, line = 0) => send({ kind: 'error', code, line });
const sourceName = 'custom-source.js';
const sourceLine = e => Number((/\bcustom-source\.js:(\d+)/.exec(String(e?.stack || '')) || [])[1]) || 0;

// The injected closures are created inside the guest realm. Java mediates each network request.
const bootstrap = String.raw`
(function(metadata) {
  'use strict';
  const apply = Reflect.apply, parse = JSON.parse;
  const stringify = JSON.stringify, isArray = Array.isArray;
  const clone = value => parse(stringify(value));
  const resolve = Promise.resolve.bind(Promise), then = Promise.prototype.then;
  const events = Object.freeze({ request: 'request', inited: 'inited', updateAlert: 'updateAlert', search: 'search' });
  const pending = [];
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
  let resolver, search, initialized, operational = false, searching, outcome, current;
  const api = Object.freeze({
    EVENT_NAMES: events, currentScriptInfo: Object.freeze(clone(metadata)), version: '2.0.0', env: 'desktop',
    on(event, handler) {
      if (operational || typeof handler !== 'function') throw Error('Invalid LX listener');
      if (event === events.request) resolver = handler;
      else if (event === events.search) search = handler;
      else throw Error('Unsupported LX listener');
      return resolve();
    },
    send(event, data) {
      if (event === events.updateAlert) return resolve();
      if (operational || initialized || event !== events.inited) throw Error('Invalid LX initialization event');
      initialized = data;
      return resolve();
    },
    request(url, options, callback) {
      if (typeof options === 'function') { callback = options; options = null; }
      if (typeof callback !== 'function') throw Error('Invalid LX callback');
      const request = { url, options: options ?? null, callback, cancelled: false };
      if (pending.length >= 32) throw Error('Too many pending requests');
      if (!operational) apply(then, resolve(), [() => {
        if (!request.cancelled) callback(Error('Network is disabled during initialization'), null, null);
      }]);
      else pending.push(request);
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
      if (!initialized || typeof resolver !== 'function') return null;
      return stringify({ sources: initialized.sources, searchable: typeof search === 'function' });
    },
    start(event, data) {
      operational = true;
      searching = event === 'search';
      const handler = searching ? search : resolver;
      if (typeof handler !== 'function') throw Error('No LX handler');
      apply(then, resolve(apply(handler, api, [data])), [value => { outcome = { kind: 'result', value }; },
        () => { outcome = { kind: 'error', code: 'EXECUTION', line: 0 }; }]);
    },
    next() {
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
      if (current) {
        if (!current.cancelled) return null;
        current = null;
        return stringify({ kind: 'cancel' });
      }
      do { current = pending.shift(); } while (current?.cancelled);
      if (!current) return null;
      return stringify({ kind: 'request', url: current.url, options: current.options });
    },
    reply(response) {
      const item = current;
      current = null;
      if (!item || item.cancelled) return;
      if (response.error) item.callback(Error(response.error), null, null);
      else item.callback(null, response, response.body);
    }
  });
})`;

// Never throw a cross-realm error into the host. Only classify failures, never send script messages or excerpts.
(async () => {
  try {
    if (Number(process.versions.node.split('.')[0]) < 22 || !process.permission) return fail('RUNTIME');
    const input = statements[Symbol.asyncIterator]();
    const read = async () => {
      const { done, value } = await input.next();
      if (done || value.length > MAX_MESSAGE) throw Error('Invalid worker input');
      return value;
    };
    const start = JSON.parse(await read());
    const context = vm.createContext(Object.create(null), { microtaskMode: 'afterEvaluate', codeGeneration: { wasm: false } });
    const options = { timeout: 2500, displayErrors: false };
    const run = code => vm.runInContext(code, context, options);
    run(`const __emusicHooks = ${bootstrap}(${JSON.stringify(start.metadata)});`);
    let script;
    try { script = new vm.Script(start.script, { filename: sourceName, displayErrors: false }); }
    catch (e) { return fail('SYNTAX', sourceLine(e)); }
    script.runInContext(context, options);
    // Only advance timers while initialization or an action still needs a result.
    // Pending background intervals never keep a completed worker alive.
    let timerSteps = 0;
    const advanceTimer = async () => {
      const delay = run('__emusicHooks.timerDelay()');
      if (delay === null) return 'idle';
      if (!Number.isFinite(delay) || delay < 0 || delay > 2500 || ++timerSteps > 128) return 'limit';
      if (delay > 0) await sleep(delay);
      run('__emusicHooks.fireTimer()');
      return 'advanced';
    };
    let init = run('__emusicHooks.initialize()');
    while (init === null) {
      const state = await advanceTimer();
      if (state === 'idle') break;
      if (state === 'limit') return fail('LIMIT');
      init = run('__emusicHooks.initialize()');
    }
    if (init === null) return fail('INITIALIZATION');
    if (typeof init !== 'string' || init.length > MAX_MESSAGE / 2) return fail('LIMIT');
    if (!start.event) return send({ kind: 'result', value: JSON.parse(init) });
    run(`__emusicHooks.start(${JSON.stringify(start.event)}, ${JSON.stringify(start.data)})`);
    let requests = 0;
    let active = 0;
    let incoming;
    for (;;) {
      const message = run('__emusicHooks.next()');
      if (message !== null) {
        if (typeof message !== 'string' || message.length > MAX_MESSAGE / 2) return fail('LIMIT');
        const next = JSON.parse(message);
        if (next.kind === 'cancel') {
          send({ kind: 'cancel', id: active });
          active = 0;
        } else if (next.kind === 'request') {
          if (++requests > 4) return fail('LIMIT');
          active = requests;
          send({ ...next, id: active });
        } else return send(next);
        continue;
      }
      if (!active) {
        const state = await advanceTimer();
        if (state === 'idle') return fail('EXECUTION');
        if (state === 'limit') return fail('LIMIT');
        continue;
      }
      // Retain a single read across timer ticks; a late reply to a cancelled request is ignored by ID.
      incoming ??= read().then(line => ({ line }), error => ({ error }));
      const delay = run('__emusicHooks.timerDelay()');
      const wake = new AbortController();
      let event;
      try {
        event = delay === null ? await incoming : await Promise.race([
          incoming, sleep(delay, null, { signal: wake.signal })
        ]);
      } finally { wake.abort(); }
      if (event === null) {
        if (++timerSteps > 128) return fail('LIMIT');
        run('__emusicHooks.fireTimer()');
      } else {
        incoming = undefined;
        if (event.error) throw event.error;
        const reply = JSON.parse(event.line);
        if (reply.id !== active) continue;
        active = 0;
        // A JSON string literal is the only untrusted data embedded in evaluated code.
        run(`__emusicHooks.reply(JSON.parse(${JSON.stringify(event.line)}).response)`);
      }
    }
  } catch (e) {
    fail(e?.code === 'ERR_SCRIPT_EXECUTION_TIMEOUT' ? 'LIMIT' : 'EXECUTION', sourceLine(e));
  } finally { statements.close(); }
})();
