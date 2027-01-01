'use strict';

// No browser, npm install, or image decoder required. These tests execute the
// shipped inline frontend, not a copy of it. Terminal mocks deliberately do not
// implement xterm's parser: protocol replies below model its onData contract.
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');
const { createHash } = require('node:crypto');

const htmlPath = path.resolve(__dirname, '../assets/term/index.html');
const html = fs.readFileSync(htmlPath, 'utf8');
const scripts = Array.from(html.matchAll(/<script\b([^>]*)>([\s\S]*?)<\/script\s*>/gi));
const inline = scripts.filter((match) => !/\bsrc\s*=/i.test(match[1]));
const fixtures = path.join(__dirname, 'fixtures/terminal-images');
const readFixture = (name) => fs.readFileSync(path.join(fixtures, name));

function boot(search = '?token=a%2Bb%20%26%2F', faults = {}) {
  const events = [];
  const terminals = [];
  const sockets = [];
  const listeners = new Map();
  const timers = [];
  const images = [];
  const warnings = [];
  const element = { id: 'term' };
  class Terminal {
    constructor(options) {
      this.options = options;
      this.cols = 80;
      this.rows = 24;
      this.addons = [];
      this.writes = [];
      this.focusCount = 0;
      terminals.push(this);
    }
    loadAddon(addon) {
      events.push('load:' + addon.kind);
      if (addon.kind === 'image' && faults.activation) throw new Error('image activation failed');
      this.addons.push(addon);
    }
    open(target) { assert.equal(target, element); events.push('open'); }
    focus() { this.focusCount++; }
    paste(text) { this.data(text); }
    write(data) { this.writes.push(data); }
    onData(callback) { this.data = callback; events.push('onData'); }
  }
  class FitAddon {
    constructor() { this.kind = 'fit'; this.count = 0; this.nextSize = null; }
    fit() {
      this.count++;
      if (this.nextSize) {
        [terminals[0].cols, terminals[0].rows] = this.nextSize;
      }
    }
  }
  class ImageAddon {
    constructor(options) {
      events.push('image:construct');
      if (faults.constructorThrows) throw new Error('image constructor failed');
      this.kind = 'image';
      this.options = options;
      this.disposeCount = 0;
      images.push(this);
    }
    dispose() {
      this.disposeCount++;
      events.push('image:dispose');
      if (faults.dispose) throw new Error('image disposal failed');
    }
  }
  class WebSocket {
    static OPEN = 1;
    constructor(url) {
      this.url = url;
      this.readyState = 0;
      this.sent = [];
      sockets.push(this);
      events.push('connect');
    }
    send(data) {
      assert.equal(this.readyState, WebSocket.OPEN, 'send only while OPEN');
      this.sent.push(data);
    }
    open() { this.readyState = WebSocket.OPEN; this.onopen(); }
    message(data) { this.onmessage({ data }); }
    close() { this.readyState = 3; this.onclose(); }
  }
  const window = {
    addEventListener(type, listener) { listeners.set(type, listener); }
  };
  const context = vm.createContext({
    Terminal, FitAddon: { FitAddon }, WebSocket,
    ...(faults.missingGlobal ? {} : { ImageAddon: { ImageAddon } }),
    console: { warn(...args) { warnings.push(args); } },
    URLSearchParams, Uint8Array, ArrayBuffer,
    location: { search, host: '127.0.0.1:43210' }, window,
    document: { getElementById(id) { assert.equal(id, 'term'); return element; } },
    setTimeout(callback, delay) { timers.push({ callback, delay }); return timers.length; }
  });
  assert.ok(inline.length > 0, 'frontend has inline script');
  for (const script of inline) vm.runInContext(script[2], context, { filename: htmlPath, timeout: 1000 });
  assert.equal(terminals.length, 1);
  assert.equal(sockets.length, 1);
  const term = terminals[0];
  return { term, ws: sockets[0], fit: term.addons.find((a) => a.kind === 'fit'),
    window, listeners, timers, events, images, warnings };
}

const tests = [];
function test(name, body) { tests.push({ name, body }); }
function arrayBuffer(bytes) {
  return bytes.buffer.slice(bytes.byteOffset, bytes.byteOffset + bytes.byteLength);
}

test('image addon script is loaded before the inline frontend', () => {
  const imageIndex = scripts.findIndex((s) => /\bsrc\s*=\s*["']\/addon-image\.min\.js["']/i.test(s[1]));
  assert.ok(imageIndex >= 0, 'load /addon-image.min.js');
  assert.ok(imageIndex < scripts.findIndex((s) => s === inline[0]));
});

test('SIXEL and IIP enabled with explicit bounded image memory', () => {
  const { term } = boot();
  const images = term.addons.filter((a) => a.kind === 'image');
  assert.equal(images.length, 1, 'one ImageAddon must be loaded');
  assert.deepEqual({ ...images[0].options }, {
    enableSizeReports: true, pixelLimit: 4194304,
    sixelSupport: true, sixelScrolling: true, sixelPaletteLimit: 256,
    sixelSizeLimit: 8388608, storageLimit: 16, showPlaceholder: true,
    iipSupport: true, iipSizeLimit: 8388608
  });
});

test('onData is registered before connect, token is encoded, and open fits/focuses', () => {
  const { term, ws, fit, events } = boot();
  assert.ok(events.indexOf('onData') >= 0);
  assert.ok(events.indexOf('onData') < events.indexOf('connect'));
  assert.equal(ws.url, 'ws://127.0.0.1:43210/ws?token=a%2Bb%20%26%2F');
  assert.equal(ws.binaryType, 'arraybuffer');
  assert.deepEqual(ws.sent, []);
  ws.open();
  assert.equal(fit.count, 1);
  assert.deepEqual(ws.sent, ['\x0180,24']);
  assert.equal(term.focusCount, 1);
});

test('text and binary messages reach term without control-byte or UTF-8 rewriting', () => {
  const { term, ws } = boot();
  const text = '\x00\x01\r\n中文\x1b[31mred\x1b[0m';
  const bytes = Uint8Array.from([0, 1, 27, 255, 128, 0xc3, 0xa9]);
  ws.message(text);
  ws.message(arrayBuffer(bytes));
  assert.equal(term.writes[0], text);
  assert.ok(term.writes[1] instanceof Uint8Array);
  assert.deepEqual(Buffer.from(term.writes[1]), Buffer.from(bytes));
});

for (const name of ['color-block.sixel', 'pixel.iip']) {
  for (const binary of [false, true]) {
    test(`${name} survives fragmented ${binary ? 'binary' : 'text'} WS frames`, () => {
      const { term, ws } = boot();
      const payload = readFixture(name);
      // Split every byte, including inside ESC introducers, ST, and base64.
      for (let i = 0; i < payload.length; i++) {
        const chunk = payload.subarray(i, i + 1);
        ws.message(binary ? arrayBuffer(chunk) : chunk.toString('ascii'));
      }
      assert.equal(term.writes.length, payload.length);
      const result = Buffer.concat(term.writes.map((chunk) => Buffer.from(chunk, 'ascii')));
      assert.deepEqual(result, payload);
      assert.deepEqual(ws.sent, [], 'output must not become input/resize');
    });
  }
}

test('paste requires an open socket, restores focus and leaves sticky Ctrl for typing', () => {
  const { term, ws, window } = boot();
  const wav = '/tmp/voice note.wav';
  assert.equal(window.terminalConnected(), false);
  assert.equal(window.pasteTerminal(wav), false);
  assert.equal(term.focusCount, 0);
  ws.open();
  assert.equal(window.terminalConnected(), true);
  assert.equal(window.pasteTerminal(''), false);
  assert.equal(term.focusCount, 1);
  window.setCtrlSticky(true);
  assert.equal(window.pasteTerminal(wav), true);
  assert.equal(window.pasteTerminal('a'), true);
  term.data('c');
  ws.close();
  assert.equal(window.terminalConnected(), false);
  assert.equal(window.pasteTerminal(wav), false);
  assert.equal(term.focusCount, 4);
  assert.deepEqual(ws.sent, ['\x0180,24', '\x00' + wav, '\x00a', '\x00\x03']);
});

test('input and resize use distinct prefixes, including control bytes', () => {
  const { term, ws, window } = boot();
  term.data('before open');
  window.sendKey('before open');
  assert.deepEqual(ws.sent, []);
  ws.open();
  term.data('ls\r');
  term.data('\x01');
  window.sendKey('\x1b[A');
  assert.deepEqual(ws.sent, ['\x0180,24', '\x00ls\r', '\x00\x01', '\x00\x1b[A']);
  ws.close();
  term.data('after close');
  window.sendKey('after close');
  window.activateTerminal();
  assert.equal(ws.sent.length, 4);
});

test('size and image-protocol query replies use the onData input channel', () => {
  const { term, ws } = boot();
  ws.open();
  const cases = [
    ['\x1b[14t', '\x1b[4;480;640t'],
    ['\x1b[16t', '\x1b[6;20;8t'],
    ['\x1b[18t', '\x1b[8;24;80t'],
    ['\x1b[c', '\x1b[?1;2;4c'],
    ['\x1b[?1;1;0S', '\x1b[?1;0;256S']
  ];
  for (const [query, reply] of cases) {
    ws.message(query);
    assert.equal(term.writes[term.writes.length - 1], query);
    // xterm and ImageAddon own parsing. Model their response, not a fake decoder.
    term.data(reply);
    assert.equal(ws.sent[ws.sent.length - 1], '\x00' + reply);
  }
  assert.equal(ws.sent.filter((s) => s.startsWith('\x01')).length, 1);
});

test('activateTerminal re-fits hidden tabs and sends their new dimensions', () => {
  const { term, ws, fit, window, listeners, timers } = boot();
  ws.open();
  fit.nextSize = [132, 40];
  window.activateTerminal();
  assert.equal(fit.count, 2);
  assert.equal(term.focusCount, 2);
  assert.equal(ws.sent[ws.sent.length - 1], '\x01132,40');
  fit.nextSize = [100, 30];
  window.activateTerminal();
  assert.equal(fit.count, 3);
  assert.equal(ws.sent[ws.sent.length - 1], '\x01100,30');
  listeners.get('resize')();
  assert.equal(timers.length, 1);
  assert.equal(timers[0].delay, 50);
  timers[0].callback();
  assert.equal(fit.count, 4);
});

test('sticky Ctrl, explicit keys, and localized close message keep working', () => {
  const { term, ws, window } = boot('?closed=%E4%BC%9A%E8%AF%9D%E7%BB%93%E6%9D%9F');
  ws.open();
  window.setCtrlSticky(true);
  term.data('c');
  term.data('c');
  assert.deepEqual(ws.sent.slice(-2), ['\x00\x03', '\x00c']);
  ws.close();
  assert.equal(term.writes[term.writes.length - 1], '\r\n\x1b[33m会话结束\x1b[0m\r\n');
});

test('IIP fixture embeds the exact standalone 1x1 PNG', () => {
  const png = readFixture('pixel.png');
  assert.equal(png.subarray(0, 8).toString('hex'), '89504e470d0a1a0a');
  assert.equal(png.readUInt32BE(16), 1);
  assert.equal(png.readUInt32BE(20), 1);
  const iip = readFixture('pixel.iip').toString('ascii');
  assert.ok(iip.startsWith('\x1b]1337;File='));
  assert.ok(iip.includes(`size=${png.length};`));
  assert.ok(iip.includes('inline=1'));
  assert.ok(iip.endsWith('\x07'));
  assert.deepEqual(Buffer.from(iip.slice(iip.indexOf(':') + 1, -1), 'base64'), png);
  const sixel = readFixture('color-block.sixel').toString('ascii');
  assert.ok(sixel.startsWith('\x1bP'));
  assert.ok(sixel.includes('#1;2;100;0;0'));
  assert.ok(sixel.endsWith('\x1b\\'));
});

for (const [name, faults, allocated] of [
  ['missing ImageAddon global', { missingGlobal: true }, false],
  ['throwing ImageAddon constructor', { constructorThrows: true }, false],
  ['throwing image activation', { activation: true }, true],
  ['throwing image activation and disposal', { activation: true, dispose: true }, true]
]) {
  test(`${name} preserves text terminal and cleans up allocated addon`, () => {
    const { term, ws, fit, events, images, warnings, window } = boot(undefined, faults);
    assert.ok(events.includes('open'), 'text terminal must open');
    assert.equal(typeof term.data, 'function', 'onData must still be registered');
    assert.ok(events.indexOf('onData') < events.indexOf('connect'));
    assert.equal(term.addons.filter((addon) => addon.kind === 'image').length, 0);
    assert.equal(images.length, allocated ? 1 : 0);
    if (allocated) {
      assert.equal(images[0].disposeCount, 1, 'allocated addon disposed exactly once');
      assert.ok(events.indexOf('image:dispose') < events.indexOf('connect'));
    }
    assert.ok(warnings.length >= 1, 'image failure should be logged');
    ws.open();
    assert.equal(fit.count, 1);
    term.data('echo text mode\r');
    ws.message('text still works\r\n');
    assert.equal(ws.sent[ws.sent.length - 1], '\x00echo text mode\r');
    assert.equal(term.writes[term.writes.length - 1], 'text still works\r\n');
    window.activateTerminal();
    assert.equal(fit.count, 2);
    assert.equal(ws.sent[ws.sent.length - 1], '\x0180,24');
  });
}

test('vendored image bundle SHA-256 matches its VENDOR record', () => {
  const vendor = fs.readFileSync(path.join(path.dirname(htmlPath), 'VENDOR.md'), 'utf8');
  const record = vendor.match(/`addon-image\.min\.js`[\s\S]*?SHA-256\s+is\s+`([a-f0-9]{64})`/i);
  assert.ok(record, 'VENDOR.md must record the bundle SHA-256');
  const bundle = fs.readFileSync(path.join(path.dirname(htmlPath), 'addon-image.min.js'));
  assert.equal(createHash('sha256').update(bundle).digest('hex'), record[1].toLowerCase());
});

test('TermServer explicitly allowlists image JS and license asset routes', () => {
  const server = fs.readFileSync(path.resolve(__dirname,
    '../java/today/honkai/oronix/platform/TermServer.java'), 'utf8');
  for (const [route, asset, mime] of [
    ['/addon-image.min.js', 'term/addon-image.min.js', 'application/javascript'],
    ['/addon-image.js.LICENSE.txt', 'term/addon-image.js.LICENSE.txt', 'text/plain; charset=utf-8']
  ]) {
    const escape = (value) => value.replace(/[.*+?^${}()|[\]\\]/g, '\\$&');
    const rule = new RegExp('"' + escape(route) + '"\\.equals\\(path\\)\\)\\s*\\{\\s*'
      + 'serveAsset\\(out,\\s*"' + escape(asset) + '",\\s*"' + escape(mime) + '"\\)\\s*;');
    assert.match(server, rule, `exact route and fixed asset required for ${route}`);
    assert.ok(fs.statSync(path.join(path.dirname(htmlPath), path.basename(asset))).isFile());
  }
});

let failures = 0;
for (const { name, body } of tests) {
  try { body(); console.log('ok - ' + name); }
  catch (error) { failures++; console.error('not ok - ' + name); console.error(error.stack); }
}
console.log(`${tests.length - failures}/${tests.length} terminal frontend tests passed`);
if (failures) process.exitCode = 1;
