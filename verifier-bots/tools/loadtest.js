'use strict';
// Chạy bot.js thật qua đúng kênh điều khiển của plugin, với một server giao thức đang nghe ở localhost.
//   node tools/loadtest.js <cổng-server> <phiên-bản> <số bot...>     ví dụ: node tools/loadtest.js 25565 1.21.4 10 50 100
const net = require('node:net');
const path = require('node:path');
const readline = require('node:readline');
const { spawn } = require('node:child_process');

const [port, version, ...stages] = process.argv.slice(2);
if (!port || !version || !stages.length) { console.error('dùng: loadtest.js <cổng> <phiên-bản> <n...>'); process.exit(2); }
const token = 'loadtest';
const sleep = (ms) => new Promise((r) => setTimeout(r, ms));
const pending = new Map();
const events = {};
let socket;
let id = 0;
let failures = 0;

function request(type, bot, extra = {}, timeout = 60000) {
  const n = ++id;
  socket.write(JSON.stringify({ id: n, type, bot, ...extra }) + '\n');
  return new Promise((resolve) => {
    const timer = setTimeout(() => resolve({ ok: false, error: 'timeout' }), timeout);
    pending.set(n, (m) => { clearTimeout(timer); resolve(m); });
  });
}

function check(label, ok, detail = '') {
  if (!ok) failures++;
  console.log(`${ok ? 'PASS' : 'FAIL'}  ${label} ${detail}`);
}

const server = net.createServer((s) => {
  socket = s;
  readline.createInterface({ input: s }).on('line', (line) => {
    const m = JSON.parse(line);
    if (m.reply != null) { pending.get(m.reply)?.(m); pending.delete(m.reply); return; }
    if (m.type === 'hello') { if (m.token === token) run().catch((e) => { console.error(e); process.exit(1); }); return; }
    events[m.type] = (events[m.type] || 0) + 1;
    if (m.type === 'error') events.lastError = m.error;
    if (m.type === 'left') events.lastReason = m.reason;
  });
});

let child;
server.listen(0, '127.0.0.1', () => {
  child = spawn(process.execPath, ['bot.js'], {
    cwd: path.join(__dirname, '..'), stdio: ['ignore', 'inherit', 'inherit'],
    env: { ...process.env, PV_PORT: String(server.address().port), PV_TOKEN: token, PV_SERVER_PORT: port, PV_VERSION: version }
  });
});

async function memory() {
  const fs = require('node:fs');
  try { return Math.round(Number(/VmRSS:\s+(\d+)/.exec(fs.readFileSync(`/proc/${child.pid}/status`, 'utf8'))[1]) / 1024); }
  catch { return -1; }
}

async function run() {
  const names = [];
  for (const stage of stages.map(Number)) {
    const started = Date.now();
    const joins = [];
    while (names.length < stage) {
      const name = 'PV_load' + names.length;
      names.push(name);
      joins.push(request('spawn', name));
      await sleep(100);
    }
    const results = await Promise.all(joins);
    const bad = results.filter((r) => !r.ok);
    check(`${stage} bot vào server`, bad.length === 0,
      `(${Date.now() - started} ms, RSS ${await memory()} MB${bad.length ? ', lỗi: ' + bad[0].error : ''})`);
    const t = Date.now();
    const sent = await Promise.all(names.map((n) => request('packet', n, { preset: 'look_spam', count: 20, interval: 50 })));
    check(`${stage} bot gửi 20 gói`, sent.every((r) => r.ok && r.sent === 20), `(${Date.now() - t} ms)`);
  }
  const all = names.slice(0, 10);
  for (const preset of ['swing_burst', 'move_delta', 'onground_spoof', 'use_item_burst', 'slot_cycle', 'attack_nearest',
    'custom_payload', 'sequence_fuzz', 'pong_unsolicited']) {
    const r = await request('packet', all[0], { preset, count: 5, interval: 50 });
    check('preset ' + preset, r.ok, r.error || '');
  }
  check('mô phỏng mạng', (await request('net', all[1], { millis: 200, jitter: 20, loss: 5, reorder: 5 })).ok);
  check('ghi', (await request('record', null, { op: 'start', name: 'load' })).ok);
  const at = Date.now() + 500;
  const burst = await Promise.all(all.map((n) => request('burst', n, { text: '/list', at })));
  check('burst đồng thời', burst.every((r) => r.ok));
  await request('packet', all[0], { preset: 'swing_burst', count: 10, interval: 20 });
  const stop = await request('record', null, { op: 'stop', name: 'load' });
  check('lưu bản ghi', stop.ok && stop.frames > 0, `(${stop.frames} gói)`);
  const replay = await request('replay', null, { name: 'load', speed: 2 });
  check('phát lại', replay.ok && replay.sent === stop.frames, `(${replay.sent} gói${replay.error ? ' ' + replay.error : ''})`);
  await sleep(3000);
  check('không bot nào rớt', !events.left, events.left ? `(${events.left}: ${events.lastReason})` : '');
  check('không lỗi từ tiến trình bot', !events.error, events.lastError || '');
  await request('shutdown', null);
  require('node:fs').rmSync(path.join(__dirname, '..', 'recordings'), { recursive: true, force: true });
  setTimeout(() => process.exit(failures ? 1 : 0), 500);
}
