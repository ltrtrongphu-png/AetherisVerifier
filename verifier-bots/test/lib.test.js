'use strict';
const test = require('node:test');
const assert = require('node:assert');
const lib = require('../lib');

test('cường độ bị kẹp trong 0..1', () => {
  assert.deepStrictEqual(lib.params(-5), lib.params(0));
  assert.deepStrictEqual(lib.params(9), lib.params(1));
  assert.ok(lib.params(1).reach > lib.params(0).reach);
});

test('hàng đợi ping giữ đúng thứ tự dù jitter', () => {
  const timers = [];
  const sent = [];
  let r = 0;
  const q = lib.makeDelayQueue((n) => sent.push(n), () => 1000, (fn, ms) => timers.push({ fn, ms }),
    () => (r++ % 2 === 0 ? 1 : 0));
  q.set(100, 80);
  ['a', 'b', 'c'].forEach((n) => q.push(n, {}));
  timers.sort((x, y) => x.ms - y.ms).forEach((t) => t.fn());
  assert.deepStrictEqual(sent, ['a', 'b', 'c']);
});

test('không trễ thì gửi ngay', () => {
  const sent = [];
  lib.makeDelayQueue((n) => sent.push(n)).push('x', {});
  assert.deepStrictEqual(sent, ['x']);
});

test('RNG cùng seed cho cùng chuỗi', () => {
  const a = lib.rng(42);
  const b = lib.rng(42);
  assert.deepStrictEqual([a(), a(), a()], [b(), b(), b()]);
  assert.notStrictEqual(lib.rng(1)(), lib.rng(2)());
});

test('mất gói chỉ áp dụng cho gói di chuyển, đảo thứ tự không làm mất gói', () => {
  const sent = [];
  const lossy = lib.makeLossy((n) => sent.push(n), () => 0);
  lossy.set(50, 0);
  lossy('position', {});
  lossy('keep_alive', {});
  assert.deepStrictEqual(sent, ['keep_alive']);
  lossy.set(0, 50);
  lossy('look', {});
  lossy('position', {});
  assert.deepStrictEqual(sent, ['keep_alive', 'position', 'look']);
});

test('bản ghi giữ được BigInt và Buffer', () => {
  const value = { id: 123n, data: Buffer.from([1, 2]) };
  assert.deepStrictEqual(lib.decode(lib.encode(value)), value);
});

test('preset lạ bị từ chối', () => {
  assert.throws(() => lib.packetFor('rm', 0, {}, '1.21.4', Math.random));
});
