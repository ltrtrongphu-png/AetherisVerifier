'use strict';
// Tiến trình bot của PluginVerifier. Chỉ kết nối 127.0.0.1; cổng và token do plugin cấp qua biến môi trường.
const fs = require('node:fs');
const path = require('node:path');
const net = require('node:net');
const readline = require('node:readline');
const mineflayer = require('mineflayer');
const { Vec3 } = require('vec3');
const lib = require('./lib');

const HOST = '127.0.0.1'; // cố định, không có tuỳ chọn đổi đích
const { PV_PORT, PV_TOKEN, PV_SERVER_PORT, PV_VERSION } = process.env;
if (!PV_PORT || !PV_TOKEN || !PV_SERVER_PORT || !PV_VERSION) {
  console.error('Thiếu biến môi trường; bot chỉ được khởi động bởi PluginVerifier.');
  process.exit(2);
}

const VERSION = lib.clientVersion(PV_VERSION);
const bots = new Map();
const MAX_FRAMES = 200000;
let recording = null; // { name, start, frames }
const control = net.connect(Number(PV_PORT), HOST);
const send = (message) => { if (!control.destroyed) control.write(JSON.stringify(message) + '\n'); };
const sleep = (ms) => new Promise((resolve) => setTimeout(resolve, ms));

function quitAll() {
  for (const b of bots.values()) b.bot.quit();
  bots.clear();
  setTimeout(() => process.exit(0), 200);
}
control.on('close', quitAll);   // server tắt hoặc bị kill
control.on('error', quitAll);
process.on('uncaughtException', (e) => { console.error(e); send({ type: 'error', error: String(e.message) }); });

function supported() {
  return mineflayer.testedVersions.includes(VERSION);
}

function get(name) {
  const entry = bots.get(name);
  if (!entry) throw new Error('Không có bot ' + name);
  return entry;
}

function spawn(name) {
  if (!supported()) throw new Error(`Mineflayer chưa hỗ trợ phiên bản ${PV_VERSION} (mới nhất: ${mineflayer.latestSupportedVersion})`);
  if (bots.has(name)) throw new Error('Bot đã tồn tại: ' + name);
  return new Promise((resolve, reject) => {
    const bot = mineflayer.createBot({
      host: HOST, port: Number(PV_SERVER_PORT), username: name, auth: 'offline', version: VERSION,
      hideErrors: true, viewDistance: 'tiny'
    });
    const entry = { bot, out: null, lossy: null, in: null, random: lib.rng(lib.hashSeed(name)) };
    bots.set(name, entry);
    const timer = setTimeout(() => { bot.quit(); bots.delete(name); reject(new Error('Hết giờ chờ vào server')); }, 25000);
    const write = bot._client.write.bind(bot._client);
    entry.out = lib.makeDelayQueue(write);
    entry.lossy = lib.makeLossy((p, d) => entry.out.push(p, d), entry.random);
    bot._client.write = (packet, data) => {
      if (recording && bot._client.state === 'play' && !lib.NOT_REPLAYABLE.has(packet)
          && recording.frames.length < MAX_FRAMES) {
        recording.frames.push({ bot: name, t: Date.now() - recording.start, name: packet, data: lib.encode(data) });
      }
      entry.lossy(packet, data);
    };
    // Trễ chiều nhận: chỉ ở pha play, để login/configuration không bị ảnh hưởng.
    const emit = bot._client.emit.bind(bot._client);
    entry.in = lib.makeDelayQueue(emit);
    bot._client.emit = (event, ...args) => {
      const packet = bot._client.state === 'play' && args[1] && args[1].state === 'play';
      return packet ? entry.in.push(event, ...args) : emit(event, ...args);
    };
    bot.once('spawn', () => { clearTimeout(timer); resolve({}); });
    bot.on('messagestr', (text, position) => {
      if (position !== 'game_info') send({ type: 'chat', bot: name, text: String(text).slice(0, 1000) });
    });
    bot.on('windowOpen', (w) => send({ type: 'window', bot: name, title: JSON.stringify(w.title).slice(0, 300) }));
    bot.on('death', () => send({ type: 'death', bot: name }));
    bot.on('error', (e) => send({ type: 'error', bot: name, error: String(e.message) }));
    bot.on('end', (reason) => {
      clearTimeout(timer);
      if (bots.get(name) === entry) bots.delete(name);
      send({ type: 'left', bot: name, reason: String(reason) });
      reject(new Error('Mất kết nối: ' + reason));
    });
  });
}

function windowSlots(bot) {
  const w = bot.currentWindow;
  if (!w) return { open: false, slots: [] };
  const slots = [];
  for (let i = 0; i < w.inventoryStart; i++) {
    const item = w.slots[i];
    if (item) slots.push({ slot: i, name: item.name, count: item.count });
  }
  return { open: true, size: w.inventoryStart, slots };
}

function nearest(bot, range) {
  return bot.nearestEntity((e) => e !== bot.entity && (e.type === 'player' || e.type === 'mob' || e.type === 'hostile' || e.type === 'animal')
    && e.position.distanceTo(bot.entity.position) <= range);
}

function solidBlockNear(bot) {
  return bot.findBlock({ maxDistance: 4, matching: (b) => b.boundingBox === 'block' && b.diggable });
}

async function hold(bot, controls, ms) {
  controls.forEach((c) => bot.setControlState(c, true));
  try { await sleep(ms); } finally { controls.forEach((c) => bot.setControlState(c, false)); }
}

const actions = {
  walk: (b, ms) => hold(b, ['forward'], ms),
  sprint: (b, ms) => hold(b, ['forward', 'sprint'], ms),
  jump: (b, ms) => hold(b, ['jump'], ms),
  sprintjump: (b, ms) => hold(b, ['forward', 'sprint', 'jump'], ms),
  sneak: (b, ms) => hold(b, ['sneak', 'forward'], ms),
  swim: (b, ms) => hold(b, ['forward', 'jump'], ms),
  climb: (b, ms) => hold(b, ['forward'], ms),
  look: async (b) => b.look(Math.random() * Math.PI * 2, (Math.random() - 0.5), true),
  dig: async (b) => {
    const block = b.blockAt(b.entity.position.offset(1, 0, 0));
    const target = block && block.diggable && block.boundingBox === 'block' ? block : solidBlockNear(b);
    if (!target) throw new Error('Không có block để phá');
    await b.dig(target);
  },
  place: async (b) => {
    const item = b.inventory.items()[0];
    if (!item) throw new Error('Không có vật phẩm để đặt');
    await b.equip(item, 'hand');
    const below = b.blockAt(b.entity.position.offset(2, -1, 0));
    if (!below) throw new Error('Không có mặt đặt');
    await b.placeBlock(below, new Vec3(0, 1, 0));
  },
  use: async (b, ms) => { b.activateItem(); await sleep(Math.min(ms, 1500)); b.deactivateItem(); },
  attack: async (b) => {
    const target = nearest(b, 3.5);
    if (!target) return b.swingArm();
    await b.lookAt(target.position.offset(0, 1.2, 0), true);
    b.attack(target);
  },
  open: async (b) => {
    const block = b.findBlock({ maxDistance: 4, matching: (x) => /chest|barrel|shulker_box/.test(x.name) });
    if (!block) throw new Error('Không thấy rương');
    await b.openContainer(block);
  },
  mount: async (b) => {
    const v = b.nearestEntity((e) => /boat|minecart|horse|pig/.test(e.name || '') && e.position.distanceTo(b.entity.position) < 4);
    if (!v) throw new Error('Không thấy phương tiện');
    b.mount(v);
  },
  drive: async (b, ms) => { b.moveVehicle(0, 1); await sleep(ms); b.moveVehicle(0, 0); },
  dismount: async (b) => b.dismount(),
  drop: async (b) => {
    const item = b.inventory.items()[0];
    if (item) await b.tossStack(item);
  },
  elytra: async (b, ms) => {
    const item = b.inventory.items().find((i) => i.name === 'elytra');
    if (item) await b.equip(item, 'torso');
    b.setControlState('jump', true); await sleep(100); b.setControlState('jump', false); await sleep(300);
    await b.elytraFly();
    await hold(b, ['forward'], ms);
  },
  respawn: async (b) => b.respawn(),
  interact: async (b) => {
    const target = nearest(b, 3.5);
    if (!target) throw new Error('Không có entity gần đó');
    await b.activateEntity(target);
  },
  wait: (b, ms) => sleep(ms)
};

// Mỗi hồ sơ chạy tới khi hết giờ. Đây là MÔ PHỎNG, không giống hoàn toàn cheat client thật.
async function profile(bot, name, seconds, intensity, random = Math.random) {
  const p = lib.params(intensity);
  const end = Date.now() + seconds * 1000;
  const every = async (ms, fn) => { while (Date.now() < end && bot.entity) { await fn(); await sleep(ms); } };
  const combat = (range, cps, look) => every(Math.round(1000 / cps), async () => {
    const target = nearest(bot, range);
    if (!target) return bot.swingArm();
    if (look) await bot.lookAt(target.position.offset(0, 1.2, 0), true);
    bot.attack(target);
  });
  const moving = async (controls, turnEvery) => {
    controls.forEach((c) => bot.setControlState(c, true));
    try {
      await every(turnEvery, () => bot.look(bot.entity.yaw + Math.PI, 0, true)); // đi qua lại trong khu test
    } finally { controls.forEach((c) => bot.setControlState(c, false)); }
  };
  switch (name) {
    case 'walk': case 'water': return moving(name === 'water' ? ['forward', 'jump'] : ['forward'], 2000);
    case 'sprintjump': case 'ice': case 'slime': return moving(['forward', 'sprint', 'jump'], 1500);
    case 'parkour': return every(100, () => hold(bot, random() < 0.5 ? ['forward', 'jump'] : ['forward', 'sprint'], 600)
      .then(() => bot.look(bot.entity.yaw + Math.PI / 2, 0, true)));
    case 'elytra': return actions.elytra(bot, seconds * 1000);
    case 'knockback': return every(600, () => actions.attack(bot));
    case 'pvp': return combat(3, 6, true);
    case 'killaura': return combat(p.auraRange, p.cps, false);
    case 'autoclicker': return combat(3, p.cps, true);
    case 'reach': return combat(p.reach, 2, true);
    case 'fly': {
      bot.physicsEnabled = false;
      let tick = 0;
      try {
        await every(50, () => {
          const phase = Math.floor(tick++ / 40) % 4; // lên, ngang, xuống, ngang
          const dy = phase === 0 ? p.flyUp : phase === 2 ? -p.flyUp : 0;
          const dx = (phase === 1 ? 1 : phase === 3 ? -1 : 0) * p.flySpeed;
          bot.entity.position = bot.entity.position.offset(dx, dy, 0);
          bot.entity.onGround = false;
        });
      } finally { bot.physicsEnabled = true; }
      return;
    }
    case 'speed': {
      bot.physicsEnabled = false;
      let tick = 0;
      try {
        await every(50, () => {
          const dir = Math.floor(tick++ / 30) % 2 === 0 ? 1 : -1;
          bot.entity.position = bot.entity.position.offset(dir * 0.28 * p.speedFactor, 0, 0);
          bot.entity.onGround = true;
        });
      } finally { bot.physicsEnabled = true; }
      return;
    }
    case 'nofall': {
      const pretend = () => { bot.entity.onGround = true; };
      bot.on('physicsTick', pretend);
      try { await every(1200, () => hold(bot, ['jump', 'forward'], 400).then(() => bot.look(bot.entity.yaw + Math.PI, 0, true))); }
      finally { bot.removeListener('physicsTick', pretend); }
      return;
    }
    case 'timer': {
      const extra = () => {
        const pos = bot.entity.position;
        for (let i = 0; i < p.timerExtra; i++) {
          bot._client.write('position', { x: pos.x, y: pos.y, z: pos.z, onGround: bot.entity.onGround,
            flags: { onGround: bot.entity.onGround, hasHorizontalCollision: false } });
        }
      };
      bot.on('physicsTick', extra);
      try { await moving(['forward'], 2000); } finally { bot.removeListener('physicsTick', extra); }
      return;
    }
    default: throw new Error('Hồ sơ không tồn tại: ' + name);
  }
}

async function packets(m) {
  const { bot, random } = get(m.bot);
  if (!lib.PRESETS.includes(m.preset)) throw new Error('Preset không tồn tại: ' + m.preset);
  const count = Math.min(lib.MAX_PACKETS, Math.max(1, Number(m.count) || 1));
  // khoảng cách 0 chỉ cho đợt ngắn, tránh tự làm ngập server
  const interval = Number(m.interval) <= 0 && count <= 20 ? 0 : Math.max(10, Number(m.interval) || 50);
  const p = bot.entity.position;
  const target = nearest(bot, 3.5);
  const state = { x: p.x, y: p.y, z: p.z, targetId: target ? target.id : null };
  const moves = m.preset === 'move_delta' || m.preset === 'onground_spoof';
  if (moves) bot.physicsEnabled = false;
  send({ type: 'stimulus', bot: m.bot, name: 'packet:' + m.preset });
  try {
    for (let i = 0; i < count && bot.entity; i++) {
      bot._client.write(...lib.packetFor(m.preset, i, state, VERSION, random));
      if (interval) await sleep(interval);
    }
    await sleep(500); // chờ phản ứng của server
  } finally { if (moves) bot.physicsEnabled = true; }
  return { sent: count };
}

async function guiStress(bot) {
  const click = (slot, button, mode) => bot.clickWindow(slot, button, mode).catch(() => {});
  const open = () => bot.currentWindow != null;
  const steps = [
    () => Promise.all([click(0, 0, 0), click(0, 0, 0)]),            // double-click cùng tick
    () => click(0, 0, 6),                                           // gom stack
    () => click(-999, 0, 0),                                        // click ngoài cửa sổ
    () => click(0, 0, 1),                                           // shift-click
    () => click(0, 0, 2),                                           // phím số 1
    () => click(1, 40, 2),                                          // phím F (đổi tay phụ)
    () => { const pending = click(1, 0, 0); if (open()) bot.closeWindow(bot.currentWindow); return pending; }
  ];
  for (const step of steps) {
    if (!open()) break;
    await Promise.race([step(), sleep(1500)]);
    await sleep(100);
  }
  if (open()) bot.closeWindow(bot.currentWindow);
}

async function boundary(bot, m) {
  const inside = new Vec3(Number(m.x), Number(m.y), Number(m.z));
  const equip = async (name) => {
    const item = bot.inventory.items().find((i) => i.name === name);
    if (!item) throw new Error('Thiếu vật phẩm ' + name);
    await bot.equip(item, 'hand');
  };
  const ref = (offset) => {
    const block = bot.blockAt(inside.offset(...offset));
    if (!block || block.boundingBox !== 'block') throw new Error('Không có mặt đặt tại ' + inside.offset(...offset));
    return block;
  };
  const limit = (promise) => Promise.race([promise, sleep(5000)]).catch(() => {}); // server chặn = bình thường
  switch (m.vector) {
    case 'break': {
      await equip('diamond_pickaxe');
      const block = bot.blockAt(inside) && bot.blockAt(inside).boundingBox === 'block' ? bot.blockAt(inside) : ref([0, -1, 0]);
      await limit(bot.dig(block, true));
      break;
    }
    case 'place': await equip('stone'); await limit(bot.placeBlock(ref([0, -1, 0]), new Vec3(0, 1, 0))); break;
    case 'fluid': {
      await equip('water_bucket');
      await bot.lookAt(inside.offset(0.5, 0, 0.5), true);
      bot.activateItem();
      break;
    }
    case 'explosion': {
      await equip('tnt');
      await limit(bot.placeBlock(ref([-1, -1, 0]), new Vec3(0, 1, 0)));
      const tnt = bot.blockAt(inside.offset(-1, 0, 0));
      if (!tnt || tnt.name !== 'tnt') throw new Error('Không đặt được TNT ngoài vùng');
      await equip('flint_and_steel');
      await limit(bot.activateBlock(tnt));
      break;
    }
    default: throw new Error('Vector không tồn tại: ' + m.vector);
  }
}

const recordingFile = (name) => {
  if (!/^[A-Za-z0-9_-]{1,32}$/.test(String(name))) throw new Error('Tên bản ghi không hợp lệ');
  return path.join('recordings', name + '.json');
};

function record(m) {
  const file = recordingFile(m.name);
  if (m.op === 'start') {
    if (recording) throw new Error('Đang ghi ' + recording.name);
    recording = { name: m.name, start: Date.now(), frames: [] };
    return { frames: 0 };
  }
  if (!recording || recording.name !== m.name) throw new Error('Không ghi bản nào tên ' + m.name);
  const done = recording;
  recording = null;
  fs.mkdirSync('recordings', { recursive: true });
  fs.writeFileSync(file, JSON.stringify({ version: PV_VERSION, frames: done.frames }));
  return { frames: done.frames.length };
}

async function replay(m) {
  const data = JSON.parse(fs.readFileSync(recordingFile(m.name), 'utf8'));
  if (data.version !== PV_VERSION) throw new Error(`Bản ghi của ${data.version}, server là ${PV_VERSION}`);
  const speed = Math.min(10, Math.max(0.1, Number(m.speed) || 1));
  const start = Date.now();
  let sent = 0;
  let missing = 0;
  const used = new Set(data.frames.map((f) => bots.get(f.bot)).filter(Boolean));
  used.forEach((e) => { e.bot.physicsEnabled = false; });
  try {
    for (const frame of data.frames) {
      const wait = start + frame.t / speed - Date.now();
      if (wait > 0) await sleep(wait);
      const entry = bots.get(frame.bot);
      if (!entry) { missing++; continue; }
      entry.bot._client.write(frame.name, lib.decode(frame.data));
      sent++;
    }
  } finally { used.forEach((e) => { e.bot.physicsEnabled = true; }); }
  return { sent, missing };
}

async function handle(m) {
  switch (m.type) {
    case 'spawn': return spawn(m.bot);
    case 'quit': { const e = get(m.bot); bots.delete(m.bot); e.bot.quit(); return {}; }
    case 'chat': get(m.bot).bot.chat(String(m.text).slice(0, 256)); return {};
    case 'tab': {
      const matches = await get(m.bot).bot.tabComplete(m.text, true, false, 4000);
      return { matches: matches.map((x) => (typeof x === 'string' ? x : x.match)).slice(0, 100) };
    }
    case 'window': return windowSlots(get(m.bot).bot);
    case 'click': {
      const { bot } = get(m.bot);
      if (!bot.currentWindow) throw new Error('Không có GUI đang mở');
      await bot.clickWindow(Number(m.slot), 0, m.shift ? 1 : 0);
      return {};
    }
    case 'close': { const { bot } = get(m.bot); if (bot.currentWindow) bot.closeWindow(bot.currentWindow); return {}; }
    case 'act': {
      const action = Object.hasOwn(actions, m.name) ? actions[m.name] : null;
      if (!action) throw new Error('Hành động không tồn tại: ' + m.name);
      await action(get(m.bot).bot, Math.min(60000, Math.max(0, Number(m.millis) || 1000)));
      return {};
    }
    case 'profile': {
      const e = get(m.bot);
      await profile(e.bot, m.name, Math.min(3600, Number(m.seconds) || 10), m.intensity, e.random);
      return {};
    }
    case 'ping': get(m.bot).out.set(m.millis, m.jitter); return {};
    case 'net': {
      const e = get(m.bot);
      // RTT = millis: chia đôi cho chiều gửi và chiều nhận
      e.out.set(Number(m.millis) / 2, Number(m.jitter) / 2);
      e.in.set(Number(m.millis) / 2, Number(m.jitter) / 2);
      e.lossy.set(m.loss, m.reorder);
      return {};
    }
    case 'packet': return packets(m);
    case 'burst': {
      const { bot } = get(m.bot);
      await sleep(Math.max(0, Math.min(10000, Number(m.at) - Date.now())));
      bot.chat(String(m.text).slice(0, 256));
      return {};
    }
    case 'gui': await guiStress(get(m.bot).bot); return {};
    case 'boundary': await boundary(get(m.bot).bot, m); return {};
    case 'record': return record(m);
    case 'replay': return replay(m);
    case 'shutdown': setImmediate(quitAll); return {};
    default: throw new Error('Lệnh lạ: ' + m.type);
  }
}

control.on('connect', () => {
  send({ type: 'hello', token: PV_TOKEN });
  readline.createInterface({ input: control }).on('line', async (line) => {
    let message;
    try { message = JSON.parse(line); } catch { return; }
    try {
      send({ reply: message.id, ok: true, ...(await handle(message)) });
    } catch (e) {
      send({ reply: message.id, ok: false, error: String(e.message || e) });
    }
  });
});
