'use strict';
const test = require('node:test');
const assert = require('node:assert');
const mc = require('minecraft-protocol');
const mineflayer = require('mineflayer');
const lib = require('../lib');

const VERSIONS = ['1.21.1', '1.21.3', '1.21.4', '1.21.5', '1.21.6', '1.21.8', '1.21.9', '1.21.11'];
const state = { x: 1, y: 64, z: 1, targetId: 7 };

// Mỗi preset phải mã hoá được VÀ giải mã lại đúng tên, với schema thật của từng phiên bản.
for (const version of VERSIONS) {
  test(`preset mã hoá được trên ${version}`, () => {
    const serializer = mc.createSerializer({ state: 'play', isServer: false, version });
    const parser = mc.createDeserializer({ state: 'play', isServer: true, version });
    for (const preset of lib.PRESETS) {
      for (let i = 0; i < 3; i++) {
        const [name, params] = lib.packetFor(preset, i, state, version, lib.rng(i));
        const buffer = serializer.createPacketBuffer({ name, params });
        const out = parser.parsePacketBuffer(buffer);
        assert.strictEqual(out.data.name, name, preset);
        if (name === 'position' || name === 'look') {
          const flags = out.data.params.flags ?? out.data.params;
          assert.strictEqual(Boolean(flags.onGround), true, preset + ' phải giữ cờ onGround');
        }
      }
    }
  });
}

test('mọi bản 1.21 ~ 1.21.11 ánh xạ được sang bản Mineflayer đã kiểm, cùng số protocol', () => {
  const data = require('minecraft-data');
  const protocol = (v) => data.versionsByMinecraftVersion.pc[v].version;
  for (let p = 0; p <= 11; p++) {
    const server = p === 0 ? '1.21' : '1.21.' + p;
    const client = lib.clientVersion(server);
    assert.ok(mineflayer.testedVersions.includes(client), server + ' -> ' + client);
    assert.strictEqual(protocol(server), protocol(client), server);
  }
});
