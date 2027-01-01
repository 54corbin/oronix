#!/usr/bin/env node
'use strict';

// Optional real-browser integration test, not part of the default suite.
// Node 22+ (global WebSocket), no npm packages. Run from any directory:
// TERMINAL_BROWSER=brave node app/test/terminal_browser_test.cjs
// Uses only an isolated temporary browser profile. Screenshots survive cleanup.
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const http = require('node:http');
const crypto = require('node:crypto');
const { spawn } = require('node:child_process');
const { setTimeout: delay } = require('node:timers/promises');

const root = path.resolve(__dirname, '../..');
const assets = path.join(root, 'app/assets/term');
const fixtures = path.join(__dirname, 'fixtures/terminal-images');
const scratchBase = process.env.JCODE_SCRATCH_DIR || path.join(root, 'build');
fs.mkdirSync(scratchBase, { recursive: true });
const scratch = fs.mkdtempSync(path.join(scratchBase, 'terminal-browser-'));
const profile = path.join(scratch, 'profile');
const replies = [];
const requests = [];
const violations = [];
const pageErrors = [];
const sockets = new Set();
let browser, cdp, peer;
let browserLog = '';
let finished = false;

async function until(check, label, timeout = 15000) {
  const end = Date.now() + timeout;
  do {
    const result = await check();
    if (result) return result;
    if (browser && browser.exitCode !== null) throw new Error(`Browser exited: ${browserLog}`);
    await delay(40);
  } while (Date.now() < end);
  throw new Error(`Timed out waiting for ${label}`);
}

// Wrap constructors only in the HTTP response, leaving shipped files untouched.
const instrumentation = `<script>
window.Terminal = new Proxy(window.Terminal, {
  construct(target, args) { return window.__term = Reflect.construct(target, args); }
});
window.ImageAddon.ImageAddon = new Proxy(window.ImageAddon.ImageAddon, {
  construct(target, args) { return window.__imageAddon = Reflect.construct(target, args); }
});
</script>`;
const index = fs.readFileSync(path.join(assets, 'index.html'), 'utf8')
  .replace('<script>\n(() =>', instrumentation + '\n<script>\n(() =>');
assert.ok(index.includes(instrumentation), 'index initialization hook found');

const server = http.createServer((req, res) => {
  const url = new URL(req.url, 'http://127.0.0.1');
  requests.push(url.pathname);
  if (url.pathname === '/') {
    res.writeHead(200, { 'Content-Type': 'text/html; charset=utf-8' });
    res.end(index);
    return;
  }
  // No directory traversal, fallback proxy, or remote dependencies.
  const name = url.pathname.slice(1);
  if (!['xterm.css', 'xterm.min.js', 'addon-fit.min.js', 'addon-image.min.js'].includes(name)) {
    res.writeHead(404);
    res.end();
    return;
  }
  res.writeHead(200, { 'Content-Type': name.endsWith('.css') ? 'text/css' : 'text/javascript' });
  fs.createReadStream(path.join(assets, name)).pipe(res);
});
server.on('connection', socket => {
  sockets.add(socket);
  socket.on('close', () => sockets.delete(socket));
});

// Minimal RFC 6455 server, sufficient for the real terminal's small input frames.
function sendFrame(payload, opcode = 2) {
  assert.ok(peer && !peer.destroyed, 'terminal WebSocket connected');
  const body = Buffer.from(payload);
  assert.ok(body.length < 126, 'test output frames deliberately remain small');
  peer.write(Buffer.concat([Buffer.from([0x80 | opcode, body.length]), body]));
}
server.on('upgrade', (req, socket, head) => {
  const expectedOrigin = `http://127.0.0.1:${server.address().port}`;
  if (req.url !== '/ws?token=browser-test' || req.headers.origin !== expectedOrigin || peer) {
    socket.destroy();
    return;
  }
  const accept = crypto.createHash('sha1')
    .update(req.headers['sec-websocket-key'] + '258EAFA5-E914-47DA-95CA-C5AB0DC85B11')
    .digest('base64');
  socket.write('HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n' +
    `Sec-WebSocket-Accept: ${accept}\r\n\r\n`);
  peer = socket;
  let pending = Buffer.alloc(0);
  const consume = data => {
    pending = Buffer.concat([pending, data]);
    while (pending.length >= 2) {
      const opcode = pending[0] & 15;
      let length = pending[1] & 127;
      const masked = !!(pending[1] & 128);
      let offset = 2;
      if (length === 126) {
        if (pending.length < 4) return;
        length = pending.readUInt16BE(2);
        offset = 4;
      }
      if (!masked || length === 127 || !(pending[0] & 128)) {
        violations.push('Unexpected unmasked, huge, or fragmented client frame');
        socket.destroy();
        return;
      }
      if (pending.length < offset + 4 + length) return;
      const mask = pending.subarray(offset, offset + 4);
      const body = Buffer.from(pending.subarray(offset + 4, offset + 4 + length));
      for (let i = 0; i < body.length; i++) body[i] ^= mask[i % 4];
      pending = pending.subarray(offset + 4 + length);
      if (opcode === 1) replies.push(body.toString('utf8'));
      else if (opcode === 8) socket.end();
      else if (opcode === 9) sendFrame(body, 10);
      else violations.push(`Unexpected client opcode ${opcode}`);
    }
  };
  socket.on('data', consume);
  socket.on('error', error => { if (!finished) violations.push(error.message); });
  if (head.length) consume(head);
});

class CDP {
  constructor(ws) {
    this.ws = ws;
    this.next = 0;
    this.pending = new Map();
    ws.addEventListener('message', event => {
      const message = JSON.parse(event.data);
      if (message.id) {
        const call = this.pending.get(message.id);
        if (!call) return;
        this.pending.delete(message.id);
        clearTimeout(call.timer);
        if (message.error) call.reject(new Error(JSON.stringify(message.error)));
        else call.resolve(message.result);
      } else if (message.method === 'Network.requestWillBeSent' ||
                 message.method === 'Network.webSocketCreated') {
        const url = message.params.request?.url || message.params.url;
        if (!url.startsWith(this.origin + '/') && !url.startsWith(this.wsOrigin + '/')) {
          violations.push(`Non-local resource: ${url}`);
        }
      } else if (message.method === 'Fetch.requestPaused') {
        const { requestId, request } = message.params;
        const local = request.url.startsWith(this.origin + '/');
        if (!local) violations.push(`Blocked external fetch: ${request.url}`);
        this.call(local ? 'Fetch.continueRequest' : 'Fetch.failRequest', local
          ? { requestId } : { requestId, errorReason: 'BlockedByClient' })
          .catch(error => { if (!finished) violations.push(error.message); });
      } else if (message.method === 'Runtime.exceptionThrown') {
        pageErrors.push(message.params.exceptionDetails.text);
      }
    });
  }
  call(method, params = {}) {
    return new Promise((resolve, reject) => {
      const id = ++this.next;
      const timer = setTimeout(() => {
        this.pending.delete(id);
        reject(new Error(`CDP timeout: ${method}`));
      }, 10000);
      this.pending.set(id, { resolve, reject, timer });
      this.ws.send(JSON.stringify({ id, method, params }));
    });
  }
  async evaluate(expression) {
    const result = await this.call('Runtime.evaluate', { expression, returnByValue: true, awaitPromise: true });
    if (result.exceptionDetails) throw new Error(JSON.stringify(result.exceptionDetails));
    return result.result.value;
  }
  close() {
    for (const call of this.pending.values()) {
      clearTimeout(call.timer);
      call.reject(new Error('CDP closed'));
    }
    this.pending.clear();
    this.ws.close();
  }
}

async function fragmented(payload) {
  // Splits escape introducers, parameters, and base64 across real binary frames.
  for (let offset = 0, i = 0; offset < payload.length; i++) {
    const size = [1, 2, 7, 13, 3][i % 5];
    sendFrame(payload.subarray(offset, offset + size));
    offset += size;
    await delay(2);
  }
}

const inspectImages = `(() => {
  const term = window.__term, addon = window.__imageAddon;
  if (!term || !addon) return null;
  const images = [], seen = new Set();
  for (let y = 0; y < term.buffer.active.length; y++) {
    for (let x = 0; x < term.cols; x++) {
      const image = addon.getImageAtBufferCell(x, y);
      if (!image) continue;
      // ImageBitmap-backed IIP returns a fresh canvas per cell. These fixtures
      // have deliberately distinct dimensions, so object identity is not a key.
      const key = image.width + 'x' + image.height;
      if (seen.has(key)) continue;
      seen.add(key);
      const canvas = document.createElement('canvas');
      canvas.width = image.width;
      canvas.height = image.height;
      const ctx = canvas.getContext('2d');
      ctx.drawImage(image, 0, 0);
      images.push({ x, y, width: image.width, height: image.height,
        pixel: Array.from(ctx.getImageData(0, 0, 1, 1).data), kind: image.constructor.name });
    }
  }
  return { images, canvases: document.querySelectorAll('canvas').length,
    text: Array.from({length: term.buffer.active.length}, (_, y) =>
      term.buffer.active.getLine(y).translateToString(true)).join('\\n'),
    cols: term.cols, rows: term.rows };
})()`;

function assertRed(pixel, label) {
  // Allow two levels of browser color-management/decoder palette rounding.
  assert.ok(pixel[0] >= 253 && pixel[1] <= 2 && pixel[2] <= 2 && pixel[3] === 255,
    `${label}: ${JSON.stringify(pixel)}`);
}

async function checkPaste(input) {
  const wav = '/tmp/录音 $1.wav';
  assert.equal(await cdp.evaluate('terminalConnected()'), true);
  for (const bracketed of [false, true]) {
    const before = input().length;
    sendFrame(`\x1b[?2004${bracketed ? 'h' : 'l'}`);
    assert.equal(await drain(input, before), '');
    const start = input().length;
    await cdp.evaluate('document.activeElement.blur()');
    assert.equal(await cdp.evaluate(`pasteTerminal(${JSON.stringify(wav)})`), true);
    assert.equal(await cdp.evaluate('document.activeElement === __term.textarea'), true);
    assert.equal(await drain(input, start), bracketed ? `\x1b[200~${wav}\x1b[201~` : wav);
  }
  sendFrame('\x1b[?2004l');
  console.log('ok - plain and bracketed paste without Enter');
}

async function drain(input, start) {
  // Use xterm's device status reply as an ordered WebSocket boundary.
  const status = '\x1b[0n';
  sendFrame('\x1b[5n');
  await until(() => input().slice(start).endsWith(status), 'terminal status reply');
  return input().slice(start, -status.length);
}

async function checkMouseReports(input) {
  const before = input().length;
  sendFrame('\x1b[?1002h\x1b[?1006h');
  await drain(input, before);
  for (const [device, col, row] of [['touch', 7, 3], ['mouse', 12, 5]]) {
    const point = await cdp.evaluate(`(() => {
      const rect = document.querySelector('.xterm-screen').getBoundingClientRect();
      return { x: Math.round(rect.left + (${col} - 0.5) * rect.width / __term.cols),
               y: Math.round(rect.top + (${row} - 0.5) * rect.height / __term.rows) };
    })()`);
    const start = input().length;
    if (device === 'touch') {
      await cdp.call('Input.dispatchTouchEvent', { type: 'touchStart', touchPoints: [point] });
      await cdp.call('Input.dispatchTouchEvent', { type: 'touchEnd', touchPoints: [] });
    } else {
      for (const type of ['mousePressed', 'mouseReleased']) {
        await cdp.call('Input.dispatchMouseEvent', { type, ...point, button: 'left', clickCount: 1 });
      }
    }
    const sgr = `\x1b[<0;${col};${row}`;
    const reports = await drain(input, start);
    assert.equal(reports, sgr + 'M' + sgr + 'm', `${device}: exactly one left press and release`);
    console.log(`ok - ${device} SGR reports`, JSON.stringify(reports));
  }
}

async function main() {
  assert.equal(typeof WebSocket, 'function', 'Node 22+ global WebSocket required');
  await new Promise(resolve => server.listen(0, '127.0.0.1', resolve));
  const origin = `http://127.0.0.1:${server.address().port}`;
  browser = spawn(process.env.TERMINAL_BROWSER || 'brave', [
    '--headless', '--no-sandbox', '--disable-dev-shm-usage', '--remote-debugging-port=0',
    `--user-data-dir=${profile}`, '--remote-debugging-address=127.0.0.1',
    '--no-first-run', '--no-default-browser-check', '--disable-background-networking',
    '--disable-component-update', '--disable-sync', '--window-size=900,650', 'about:blank'
  ], { stdio: ['ignore', 'ignore', 'pipe'], detached: true });
  browser.stderr.on('data', chunk => { browserLog = (browserLog + chunk).slice(-24000); });
  let spawnError;
  browser.on('error', error => { spawnError = error; });
  const portFile = path.join(profile, 'DevToolsActivePort');
  const port = await until(() => {
    if (spawnError) throw spawnError;
    if (!fs.existsSync(portFile)) return false;
    return Number(fs.readFileSync(portFile, 'utf8').split('\n')[0]);
  }, 'isolated browser DevTools port');
  const targets = await (await fetch(`http://127.0.0.1:${port}/json/list`)).json();
  const target = targets.find(item => item.type === 'page');
  assert.ok(target, 'browser page target');
  const ws = new WebSocket(target.webSocketDebuggerUrl);
  await new Promise((resolve, reject) => {
    ws.addEventListener('open', resolve, { once: true });
    ws.addEventListener('error', reject, { once: true });
  });
  cdp = new CDP(ws);
  cdp.origin = origin;
  cdp.wsOrigin = origin.replace('http:', 'ws:');
  await cdp.call('Network.enable');
  await cdp.call('Runtime.enable');
  await cdp.call('Page.enable');
  // Block external page requests as well as recording any attempted requests.
  await cdp.call('Fetch.enable', { patterns: [{ urlPattern: '*' }] });
  await cdp.call('Emulation.setTouchEmulationEnabled', { enabled: true });
  await cdp.call('Page.navigate', { url: origin + '/?token=browser-test' });
  await until(() => peer && replies.some(reply => reply.startsWith('\x01')), 'terminal resize over real WS');
  await fragmented(Buffer.from('BEFORE_IMAGES\r\n'));
  await fragmented(fs.readFileSync(path.join(fixtures, 'color-block.sixel')));
  let state = await until(async () => {
    const value = await cdp.evaluate(inspectImages);
    return value?.images.length === 1 && value.canvases > 0 && value;
  }, 'SIXEL decoded image');
  assertRed(state.images[0].pixel, 'SIXEL red pixel');
  assert.equal(state.images[0].kind, 'HTMLCanvasElement', 'SIXEL creates canvas');
  assert.deepEqual([state.images[0].width, state.images[0].height], [6, 6], 'SIXEL fixture dimensions');
  assert.ok(state.canvases > 0, 'rendered terminal has canvas');
  console.log('ok - fragmented SIXEL decodes to red canvas', JSON.stringify(state.images));
  await fragmented(Buffer.from('\r\nBETWEEN_IMAGES\r\n'));
  await fragmented(fs.readFileSync(path.join(fixtures, 'pixel.iip')));
  state = await until(async () => {
    const value = await cdp.evaluate(inspectImages);
    return value?.images.length === 2 && value;
  }, 'IIP decoded image');
  for (const image of state.images) {
    assertRed(image.pixel, 'image retains red pixel');
    assert.equal(image.kind, 'HTMLCanvasElement', 'image API returns canvas');
  }
  assert.ok(state.images.some(image => image.width === 16 && image.height === 16), 'IIP display dimensions');
  console.log('ok - fragmented IIP decodes to red canvas', JSON.stringify(state.images));
  await fragmented(Buffer.from('\r\nAFTER_IMAGES\r\n\x1b[14t\x1b[16t\x1b[18t\x1b[c\x1b[?1;1;0S'));
  const input = () => replies.filter(reply => reply.startsWith('\x00')).map(reply => reply.slice(1)).join('');
  await until(() => /\x1b\[4;\d+;\d+t/.test(input()) && /\x1b\[6;\d+;\d+t/.test(input()) &&
    /\x1b\[8;\d+;\d+t/.test(input()) && /\x1b\[\?[\d;]*4[;\dc]*c/.test(input()) &&
    input().includes('\x1b[?1;0;256S'), 'size, DA SIXEL capability, and image palette replies');
  state = await cdp.evaluate(inspectImages);
  for (const text of ['BEFORE_IMAGES', 'BETWEEN_IMAGES', 'AFTER_IMAGES']) assert.ok(state.text.includes(text), text);
  assert.ok(input().includes(`\x1b[8;${state.rows};${state.cols}t`), 'real terminal dimensions returned');
  console.log('ok - normal text preserved and queries returned via onData/real WS', JSON.stringify(input()));
  await delay(200);
  const screenshot = await cdp.call('Page.captureScreenshot', { format: 'png', captureBeyondViewport: false });
  const screenshotPath = path.join(scratch, 'terminal-images.png');
  fs.writeFileSync(screenshotPath, Buffer.from(screenshot.data, 'base64'));
  console.log('Screenshot: ' + screenshotPath);
  await checkPaste(input);
  await checkMouseReports(input);
  assert.deepEqual(pageErrors, [], 'no uncaught browser exceptions');
  assert.deepEqual(violations, [], 'all page HTTP/WS resources local');
  for (const asset of ['xterm.css', 'xterm.min.js', 'addon-fit.min.js', 'addon-image.min.js']) {
    assert.ok(requests.includes('/' + asset), 'loaded local ' + asset);
  }
  assert.ok(await cdp.evaluate(`(() => { window.__imageAddon.dispose();
    return !window.__imageAddon.getImageAtBufferCell(${state.images[0].x}, ${state.images[0].y}); })()`),
  'dispose removes accessible image storage');
  console.log('ok - local-only resources, no browser errors, addon disposal');
  console.log('PASS terminal real-browser image and mouse regression');
}

let cleanupPromise;
function cleanup() {
  return cleanupPromise ||= cleanupOnce();
}
async function cleanupOnce() {
  finished = true;
  if (cdp) {
    // Some packaged browser launchers fork. Close the actual browser via CDP too.
    if (cdp.ws.readyState === WebSocket.OPEN) {
      cdp.ws.send(JSON.stringify({ id: ++cdp.next, method: 'Browser.close' }));
    }
    cdp.close();
  }
  for (const socket of sockets) socket.destroy();
  await new Promise(resolve => server.close(resolve));
  if (browser?.pid) {
    const killGroup = signal => {
      try { process.kill(-browser.pid, signal); }
      catch (error) { if (error.code !== 'ESRCH') throw error; }
    };
    killGroup('SIGTERM');
    await delay(300);
    killGroup('SIGKILL');
    browser.stderr.destroy();
  }
  fs.writeFileSync(path.join(scratch, 'browser.stderr.log'), browserLog);
  fs.rmSync(profile, { recursive: true, force: true, maxRetries: 5, retryDelay: 100 });
}
const watchdog = setTimeout(() => {
  console.error('FAIL: overall browser regression timeout');
  cleanup().finally(() => process.exit(1));
}, 60000);
for (const [signal, exitCode] of [['SIGINT', 130], ['SIGTERM', 143]]) {
  process.once(signal, () => {
    cleanup().finally(() => process.exit(exitCode));
  });
}
main().catch(error => {
  console.error(error.stack);
  console.error('Artifacts: ' + scratch);
  process.exitCode = 1;
}).finally(async () => {
  try { await cleanup(); }
  finally { clearTimeout(watchdog); }
});
