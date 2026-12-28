'use strict';
// Phần thuần, không cần kết nối server: kiểm được bằng node --test.

const LEGIT = ['walk', 'sprintjump', 'parkour', 'elytra', 'ice', 'slime', 'water', 'knockback', 'pvp'];
const CHEATS = ['fly', 'speed', 'killaura', 'reach', 'autoclicker', 'nofall', 'timer'];

function clamp01(v) {
  const n = Number(v);
  return Number.isFinite(n) ? Math.min(1, Math.max(0, n)) : 0.5;
}

// intensity 0 = nhẹ, 1 = lộ liễu
function params(intensity) {
  const i = clamp01(intensity);
  return {
    flyUp: 0.05 + 0.35 * i,          // block mỗi tick
    flySpeed: 0.2 + 0.8 * i,
    speedFactor: 1.15 + 1.85 * i,    // so với chạy nước rút
    reach: 3.2 + 2.8 * i,            // block
    auraRange: 3.5 + 1.5 * i,
    cps: Math.round(12 + 28 * i),
    timerExtra: Math.round(1 + 4 * i) // gói vị trí thừa mỗi tick
  };
}

// Trễ một chiều nhưng giữ đúng thứ tự gói tin (TCP không đảo thứ tự).
function makeDelayQueue(send, now = Date.now, setTimer = setTimeout, random = Math.random) {
  let delay = 0;
  let jitter = 0;
  let last = 0;
  let queued = 0;
  return {
    set(ms, j) { delay = Math.max(0, Number(ms) || 0); jitter = Math.max(0, Number(j) || 0); },
    push(...args) {
      if (delay === 0 && jitter === 0 && queued === 0) return send(...args);
      const t = now();
      const due = Math.max(last, t + delay + Math.round((random() * 2 - 1) * jitter));
      last = due;
      queued++;
      setTimer(() => { queued--; send(...args); }, Math.max(0, due - t));
      return true;
    }
  };
}

// Click-stress reports how many operations actually ran; a closed window is not a clean pass.
async function guiStress(bot, wait = (ms) => new Promise((resolve) => setTimeout(resolve, ms)), timeoutMs = 1500) {
  const result = { attempted: 0, completed: 0, failed: 0, skipped: 0 };
  const click = (slot, button, mode) => bot.clickWindow(slot, button, mode);
  const steps = [
    () => Promise.all([click(0, 0, 0), click(0, 0, 0)]),
    () => click(0, 0, 6),
    () => click(-999, 0, 0),
    () => click(0, 0, 1),
    () => click(0, 0, 2),
    () => click(1, 40, 2),
    () => {
      const pending = click(1, 0, 0);
      if (bot.currentWindow) bot.closeWindow(bot.currentWindow);
      return pending;
    }
  ];
  for (let i = 0; i < steps.length; i++) {
    if (!bot.currentWindow) {
      result.skipped = steps.length - i;
      break;
    }
    result.attempted++;
    let timer;
    try {
      await Promise.race([
        steps[i](),
        new Promise((_, reject) => {
          timer = setTimeout(() => reject(new Error('GUI click timeout')), timeoutMs);
        })
      ]);
      result.completed++;
    } catch {
      result.failed++;
    } finally {
      if (timer) clearTimeout(timer);
    }
    await wait(100);
  }
  if (bot.currentWindow) bot.closeWindow(bot.currentWindow);
  return result;
}

// RNG có seed (mulberry32) để chạy lại được cùng một chuỗi hành vi.
function rng(seed) {
  let a = Number(seed) >>> 0;
  return () => {
    a = (a + 0x6D2B79F5) >>> 0;
    let t = Math.imul(a ^ (a >>> 15), 1 | a);
    t = (t + Math.imul(t ^ (t >>> 7), 61 | t)) ^ t;
    return ((t ^ (t >>> 14)) >>> 0) / 4294967296;
  };
}

function hashSeed(text) {
  let h = 2166136261;
  for (const c of String(text)) h = Math.imul(h ^ c.charCodeAt(0), 16777619);
  return h >>> 0;
}

// Mất gói và đảo thứ tự ở tầng ứng dụng. TCP không mất gói thật, nên chỉ gói di chuyển mới bị bỏ/đảo:
// bỏ gói khác (keep_alive, click...) sẽ làm hỏng phiên thay vì mô phỏng mạng xấu.
const LOSSY = new Set(['position', 'position_look', 'look', 'flying']);
function makeLossy(send, random = Math.random) {
  let loss = 0;
  let reorder = 0;
  let held = null;
  const stats = { dropped: 0, reordered: 0 };
  const out = (name, data) => {
    if (!LOSSY.has(name)) { flush(); return send(name, data); }
    if (loss > 0 && random() * 100 < loss) { stats.dropped++; return true; }
    if (held) { send(name, data); flush(); stats.reordered++; return true; }
    if (reorder > 0 && random() * 100 < reorder) { held = [name, data]; return true; }
    return send(name, data);
  };
  function flush() { if (held) { const h = held; held = null; send(...h); } }
  out.set = (l, r) => { loss = Math.min(50, Math.max(0, Number(l) || 0)); reorder = Math.min(50, Math.max(0, Number(r) || 0)); if (!reorder) flush(); };
  out.stats = stats;
  return out;
}

const PRESETS = ['look_spam', 'swing_burst', 'move_delta', 'onground_spoof', 'use_item_burst', 'slot_cycle',
  'attack_nearest', 'custom_payload', 'sequence_fuzz', 'pong_unsolicited'];
const MAX_PACKETS = 200;

// true với phiên bản dùng cấu trúc cờ { onGround, hasHorizontalCollision } (1.21.3 trở lên).
function usesMovementFlags(version) {
  const [, minor = 0, patch = 0] = String(version).split('.').map(Number);
  return minor > 21 || (minor === 21 && patch >= 3) || String(version).startsWith('26');
}

/** Gói thứ i của một preset, dạng [tên, dữ liệu]. state: { x, y, z, yaw, pitch, targetId }. */
function packetFor(preset, i, state, version, random) {
  const ground = (onGround) => (usesMovementFlags(version)
    ? { flags: { onGround, hasHorizontalCollision: false } } : { onGround });
  const look = () => ({ yaw: Math.round(random() * 360 - 180), pitch: Math.round(random() * 180 - 90) });
  switch (preset) {
    case 'look_spam': return ['look', { ...look(), ...ground(true) }];
    case 'swing_burst': return ['arm_animation', { hand: 0 }];
    case 'move_delta': return ['position', { x: state.x + (i + 1) * 0.6, y: state.y, z: state.z, ...ground(true) }];
    case 'onground_spoof': return ['position', { x: state.x, y: state.y + 0.4, z: state.z, ...ground(true) }];
    case 'use_item_burst': return ['use_item', { hand: 0, sequence: i + 1, rotation: { x: 0, y: 0 } }];
    case 'slot_cycle': return ['held_item_slot', { slotId: i % 9 }];
    case 'custom_payload': return ['custom_payload', { channel: 'pluginverifier:probe', data: Buffer.alloc(16, i & 255) }];
    case 'sequence_fuzz': return ['block_dig', { status: i % 2, location: { x: Math.floor(state.x), y: Math.floor(state.y) - 1,
      z: Math.floor(state.z) }, face: 1, sequence: random() < 0.5 ? 0 : 2147483647 - i }];
    case 'pong_unsolicited': return ['pong', { id: Math.floor(random() * 2147483647) }];
    case 'attack_nearest': return state.targetId == null ? ['arm_animation', { hand: 0 }]
      : ['use_entity', { target: state.targetId, mouse: 1, sneaking: false }];
    default: throw new Error('Preset không tồn tại: ' + preset);
  }
}

// Gói không được phát lại: gắn với đúng một phiên (id xác nhận, chữ ký, keep-alive).
const NOT_REPLAYABLE = new Set(['keep_alive', 'pong', 'teleport_confirm', 'chat_message', 'chat_command_signed',
  'chunk_batch_received', 'message_acknowledgement', 'chat_session_update', 'settings', 'player_loaded', 'tick_end',
  'configuration_acknowledged', 'finish_configuration', 'select_known_packs', 'login_acknowledged']);

const encode = (value) => JSON.stringify(value, (k, v) => (typeof v === 'bigint' ? { $big: v.toString() } : v));
const decode = (text) => JSON.parse(text, (k, v) => {
  if (v && typeof v === 'object') {
    if (typeof v.$big === 'string') return BigInt(v.$big);
    if (v.type === 'Buffer' && Array.isArray(v.data)) return Buffer.from(v.data);
  }
  return v;
});

// Các bản dùng chung số protocol với một bản Mineflayer đã kiểm (767, 768, 772, 773).
const ALIASES = { '1.21': '1.21.1', '1.21.2': '1.21.3', '1.21.7': '1.21.8', '1.21.10': '1.21.9' };
const clientVersion = (server) => (Object.hasOwn(ALIASES, server) ? ALIASES[server] : server);

module.exports = { clientVersion, ALIASES, LEGIT, CHEATS, params, makeDelayQueue, clamp01, rng, hashSeed, makeLossy, LOSSY, PRESETS,
  MAX_PACKETS, packetFor, usesMovementFlags, NOT_REPLAYABLE, encode, decode, guiStress };
