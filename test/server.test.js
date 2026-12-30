import test from 'node:test';
import assert from 'node:assert/strict';
import { execFileSync } from 'node:child_process';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { mkdtempSync, rmSync } from 'node:fs';
import { createFleet } from '../server.js';
import { apiFor, connect, keys, next } from './helpers.js';

const auth = { name: 'Test phone', deviceId: 'phone-0001' };

test('the CLI generates separate keys once per data directory and honors overrides', () => {
  const directory = mkdtempSync(join(tmpdir(), 'auto-auto-keys-'));
  try {
    const env = { ...process.env, AUTO_DATA_DIR: directory };
    delete env.AUTO_ADMIN_KEY;
    delete env.AUTO_DEVICE_KEY;
    const read = () =>
      execFileSync(process.execPath, ['server.js', '--keys'], { env, encoding: 'utf8', windowsHide: true });
    const initial = read();
    const values = initial.match(/[A-Za-z0-9_-]{32}/g);
    assert.equal(values.length, 2);
    assert.notEqual(values[0], values[1]);
    assert.equal(read(), initial);
    env.AUTO_ADMIN_KEY = keys.admin;
    env.AUTO_DEVICE_KEY = keys.device;
    const overridden = read();
    assert(overridden.includes(keys.admin) && overridden.includes(keys.device));
  } finally {
    rmSync(directory, { recursive: true, force: true });
  }
});

async function launch(t, options = {}) {
  const fleet = createFleet({ keys, ...options });
  const url = await fleet.listen();
  const sockets = [];
  const open = (...args) => {
    const socket = connect(url, ...args);
    sockets.push(socket);
    return socket;
  };
  t.after(async () => {
    for (const socket of sockets) socket.close();
    await fleet.close();
  });
  return { fleet, url, open, api: apiFor(url) };
}

test('a 32-device fleet converges on the last revision in an immediate start/update/stop sequence', async (t) => {
  const { api, open } = await launch(t);
  const fleet = Array.from({ length: 32 }, (_, i) =>
    open('devices', { name: 'Phone ' + i, deviceId: 'fleet-phone-' + i })
  );
  const initial = await Promise.all(fleet.map((device) => next(device, 'state:sync')));
  assert(initial.every((snapshot) => snapshot.revision === 1 && !snapshot.running));
  const received = fleet.map((device) =>
    Promise.all(['global:start', 'patterns:update', 'global:stop'].map((event) => next(device, event)))
  );
  await api('start', 'POST');
  await api('patterns', 'PUT', { betSize: 500 });
  const { data } = await api('stop', 'POST');
  assert.equal(data.devices.filter((d) => d.online).length, 32);
  for (const [start, update, stop] of await Promise.all(received)) {
    assert(start.running);
    assert.equal(update.betSize, 500);
    assert.deepEqual([start.revision, update.revision, stop.revision], [2, 3, 4]);
    assert.deepEqual(stop, data.control);
    assert.equal(stop.running, false);
  }
});

test('admin credentials are separate, required, and never serialized', async (t) => {
  const { api, open, url } = await launch(t);
  assert.equal((await api('start', 'POST', {}, keys.device)).status, 401);
  assert.equal((await api('state', 'GET', undefined, '')).status, 401);
  assert.equal((await fetch(url + '/server.js')).status, 404);
  for (const [ns, badAuth] of [
    ['devices', { ...auth, token: keys.admin }],
    ['devices', { ...auth, name: '<img src=x>' }],
    ['admin', { token: keys.device }],
  ]) {
    const err = await next(open(ns, badAuth), 'connect_error');
    assert.equal(err.message, 'Unauthorized');
  }
  const snapshot = await next(open('admin'), 'fleet:state');
  assert.equal(snapshot.control.running, false);
  for (const key of Object.values(keys)) assert(!JSON.stringify(snapshot).includes(key));
});

test('two devices receive start, pattern change, and unconditional stop, then resync', async (t) => {
  const { api, open } = await launch(t, { pulseMs: 250 });
  const a = open('devices', auth);
  const b = open('devices', { name: 'Other phone', deviceId: 'phone-0002' });
  const [one, two] = await Promise.all([next(a, 'state:sync'), next(b, 'state:sync')]);
  assert.deepEqual(one, two);
  assert.equal(one.running, false);
  const start = [next(a, 'global:start'), next(b, 'global:start')];
  const started = await api('start', 'POST', { ifRevision: one.revision });
  assert.equal(started.data.control.running, true);
  for (const value of await Promise.all(start)) assert.deepEqual(value, started.data.control);
  const updated = [next(a, 'patterns:update'), next(b, 'patterns:update')];
  const change = await api('patterns', 'PUT', {
    patterns: [{ sequence: 'bbbp', bet: 'tie' }],
    betSize: 23,
  });
  const current = change.data.control;
  assert.equal(current.patterns[0].sequence, 'BBBP');
  assert.equal(current.patterns[0].bet, 'TIE');
  assert.equal(current.running, true);
  for (const value of await Promise.all(updated)) assert.deepEqual(value, current);
  const stop = [next(a, 'global:stop'), next(b, 'global:stop')];
  const stopped = await api('stop', 'POST', { ifRevision: 0 });
  assert.equal(stopped.data.control.running, false);
  for (const value of await Promise.all(stop)) assert.deepEqual(value, stopped.data.control);
  a.close();
  const replacement = open('devices', auth);
  assert.deepEqual(await next(replacement, 'state:sync'), stopped.data.control);
  assert.deepEqual(await next(replacement, 'state:sync'), stopped.data.control);
});

test('configuration validation is atomic and stale edits cannot overwrite newer state', async (t) => {
  const { api } = await launch(t);
  const before = (await api()).data.control;
  const rule = { sequence: 'B', bet: 'PLAYER' };
  for (const payload of [
    {},
    { running: true },
    { patterns: [] },
    { patterns: [rule, rule] },
    { patterns: [{ ...rule, sequence: 'B X' }] },
    { patterns: [{ ...rule, bet: 'ALL' }] },
    { patterns: [{ ...rule, sequence: 'P'.repeat(13) }] },
    { patterns: [null] },
    { betSize: 0 },
    { betSize: 0.25 },
    { betSize: '1' },
    { betSize: 10001 },
    { betSize: null },
  ])
    assert.equal((await api('patterns', 'PUT', payload)).status, 400, JSON.stringify(payload));
  assert.deepEqual((await api()).data.control, before);
  const saved = await api('patterns', 'PUT', { betSize: 1, ifRevision: before.revision });
  assert.deepEqual(saved.data.control.patterns, before.patterns);
  assert.equal(
    (await api('patterns', 'PUT', { patterns: [rule], ifRevision: before.revision })).status,
    409
  );
  assert.equal((await api('start', 'POST', { ifRevision: before.revision })).status, 409);
  assert.deepEqual((await api()).data.control, saved.data.control);
});

test('online, confirmed bets, duplicate connection takeover and offline are visible to admins', async (t) => {
  const { api, open } = await launch(t);
  const admin = open('admin');
  await next(admin, 'fleet:state');
  const first = open('devices', auth);
  await next(first, 'state:sync');
  const lost = next(first, 'disconnect');
  const second = open('devices', auth);
  await Promise.all([lost, next(second, 'state:sync')]);
  const {
    data: { control },
  } = await api('start', 'POST');
  const confirmed = next(admin, 'fleet:state', (s) => s.devices[0]?.lastBet?.result === 'confirmed');
  const revision = control.revision;
  second.emit('device:status', { phase: 'scanning', revision, venue: 'Atlas' });
  second.emit('device:bet', {
    venue: 'Atlas',
    revision,
    round: '04-101',
    betSize: 10,
    ...control.patterns[0],
    result: 'confirmed',
  });
  const state = await confirmed;
  assert.equal(state.devices.length, 1);
  assert.equal(state.devices[0].phase, 'scanning');
  assert.equal(state.devices[0].online, true);
  assert.equal(state.devices[0].lastBet.bet, 'PLAYER');
  const lostDevice = next(admin, 'fleet:state', (s) => !s.devices[0]?.online);
  second.close();
  assert.equal((await lostDevice).devices[0].phase, 'offline');
});

test('a restart retains configuration and known devices but resets run permission', async (t) => {
  const directory = mkdtempSync(join(tmpdir(), 'auto-auto-'));
  const dbPath = join(directory, 'test.sqlite');
  try {
    const { api, open, fleet } = await launch(t, { dbPath });
    const device = open('devices', auth);
    await next(device, 'state:sync');
    await api('patterns', 'PUT', { patterns: [{ sequence: 'TT', bet: 'TIE' }], betSize: 55 });
    const last = (await api('start', 'POST')).data.control;
    await fleet.close();
    const second = await launch(t, { dbPath });
    const { data } = await second.api();
    assert.deepEqual(data.control, { ...last, running: false, revision: last.revision + 1 });
    assert.equal(data.devices[0].online, false);
    await second.fleet.close();
  } finally {
    rmSync(directory, { recursive: true, force: true });
  }
});
