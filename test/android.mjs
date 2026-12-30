// End-to-end test exclusively for a disposable AVD named AutoAutoDemoTest.
// Preinstall all three debug APKs and enable Auto Auto demo in Android settings.
import assert from 'node:assert/strict';
import { execFileSync } from 'node:child_process';
import { mkdirSync, mkdtempSync, rmSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { setTimeout as delay } from 'node:timers/promises';
import { createFleet } from '../server.js';
import { apiFor, keys } from './helpers.js';

const serial = process.env.ANDROID_SERIAL;
assert.match(serial || '', /^emulator-\d+$/, 'Set ANDROID_SERIAL to the disposable emulator serial.');
const adbPath = process.env.ANDROID_HOME
  ? join(process.env.ANDROID_HOME, 'platform-tools', process.platform === 'win32' ? 'adb.exe' : 'adb')
  : 'adb';
function adb(...args) {
  return execFileSync(adbPath, ['-s', serial, ...args], {
    windowsHide: true,
    timeout: 20000,
    maxBuffer: 16000000,
  });
}
const shell = (...args) =>
  adb('shell', ...args)
    .toString()
    .trim();
assert.equal(adb('emu', 'avd', 'name').toString().split('\n')[0].trim(), 'AutoAutoDemoTest');
assert.match(
  shell('settings', 'get', 'secure', 'enabled_accessibility_services'),
  /dev\.autoauto\.controller\/.*WinZAccessibilityService/,
  'Enable the demo service manually on the test emulator first.'
);
const artifacts = '.test-artifacts';
mkdirSync(artifacts, { recursive: true });
function picture(name) {
  const bytes = adb('exec-out', 'screencap', '-p');
  assert.equal(bytes.toString('ascii', 1, 4), 'PNG', 'Failed emulator screen capture.');
  writeFileSync(join(artifacts, name + '.png'), bytes);
}

async function launch(pkg) {
  const component = pkg === 'controller' ? '.MainActivity' : 'dev.autoauto.lobby.LobbyActivity';
  const result = shell('am', 'start', '-W', '-n', 'dev.autoauto.' + pkg + '/' + component);
  assert.match(result, /Status: ok/);
  await delay(750);
}

// adb taps are only for the test operator entering the throwaway key in the setup
// screen. The service itself uses Android accessibility actions for all bets.
function setupControls() {
  const xml = adb('exec-out', 'uiautomator', 'dump', '/dev/tty').toString();
  return (id) => {
    const tag = xml
      .split('<node ')
      .find((node) => node.includes('resource-id="dev.autoauto.controller:id/' + id + '"'));
    assert(tag, 'Missing setup control ' + id);
    const [, l, t, r, b] = tag.match(/bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"/).map(Number);
    shell('input', 'tap', String((l + r) >> 1), String((t + b) >> 1));
  };
}

const directory = mkdtempSync(join(tmpdir(), 'auto-auto-device-'));
const dbPath = join(directory, 'fleet.sqlite');
let fleet = createFleet({ keys, dbPath });
const url = await fleet.listen();
const api = apiFor(url);
let reverse = false;
async function until(label, match, timeout = 20000) {
  const end = Date.now() + timeout;
  let state;
  while (Date.now() < end) {
    state = (await api()).data;
    if (match(state)) {
      console.log('PASS', label);
      return state;
    }
    await delay(180);
  }
  throw new Error(
    label +
      ' timed out. ' +
      JSON.stringify({
        devices: state?.devices,
        events: state?.events.slice(0, 8),
        control: state?.control,
      })
  );
}
const phase = (value) =>
  until(value, (s) => s.devices[0]?.phase === value && s.devices[0].revision === s.control.revision);
const receipt = (venue, table, side, amount) =>
  until([venue, table, side, amount].join(' '), (s) => {
    const bet = s.devices[0]?.lastBet;
    return (
      bet?.result === 'confirmed' &&
      bet.venue === venue &&
      bet.round === table + '-1' &&
      bet.bet === side &&
      bet.betSize === amount
    );
  });
try {
  const port = new URL(url).port;
  adb('reverse', '--no-rebind', 'tcp:3000', 'tcp:' + port);
  reverse = true;
  for (const pkg of ['atlas', 'reef'])
    assert.match(shell('pm', 'clear', 'dev.autoauto.' + pkg), /Success/);
  await launch('controller');
  const tap = setupControls();
  tap('key');
  await delay(500);
  shell('input', 'text', keys.device);
  await delay(300);
  shell('input', 'keyevent', 'KEYCODE_BACK');
  await delay(600);
  tap('connect');
  await phase('stopped');
  await delay(450);
  picture('controller');
  await launch('atlas');
  await api('start', 'POST');
  await phase('scanning');
  await receipt('Atlas', '05', 'PLAYER', 10);
  picture('atlas');
  await receipt('Atlas', '07', 'BANKER', 10);
  await receipt('Atlas', '09', 'TIE', 10);
  // Only the first table matches. Getting back there requires a direction reversal.
  await api('patterns', 'PUT', { patterns: [{ sequence: 'PPBTPBBPTBPB', bet: 'BANKER' }], betSize: 37 });
  await receipt('Atlas', '01', 'BANKER', 37);
  shell('input', 'keyevent', 'KEYCODE_HOME');
  await phase('waiting');
  await api('stop', 'POST');
  await phase('stopped');
  await launch('reef');
  const patterns = [
    { sequence: 'BBBP', bet: 'BANKER' },
    { sequence: 'PPPB', bet: 'TIE' },
    { sequence: 'BPTP', bet: 'PLAYER' },
  ];
  await api('patterns', 'PUT', { patterns, betSize: 42 });
  await phase('stopped');
  const stopped = (await api()).data.devices[0].lastBet;
  await delay(1250);
  assert.deepEqual((await api()).data.devices[0].lastBet, stopped);
  await api('start', 'POST');
  await receipt('Reef', '04', 'BANKER', 42);
  picture('reef');
  await receipt('Reef', '06', 'TIE', 42);
  const result = await receipt('Reef', '08', 'PLAYER', 42);
  assert.equal(result.events.filter((e) => e.kind === 'confirmed').length, 7);
  assert.equal(result.events.filter((e) => e.kind === 'failed').length, 0);
  // Restart the real Socket.IO endpoint on the same port while armed.
  await fleet.close();
  fleet = createFleet({ keys, dbPath });
  await fleet.listen(Number(port));
  const rejoined = await phase('stopped');
  assert.equal(rejoined.control.running, false);
  assert.deepEqual(rejoined.control.patterns, patterns);
  assert.equal(rejoined.control.betSize, 42);
  assert.equal(rejoined.devices.length, 1);
  assert.equal(rejoined.devices[0].id, result.devices[0].id);
  assert(rejoined.control.revision > result.control.revision);
  await api('start', 'POST');
  await phase('scanning');
  await delay(8000);
  await api('stop', 'POST');
  const replay = await phase('stopped');
  assert.equal(replay.events.filter((e) => e.kind === 'confirmed').length, 7, 'Duplicate after restart');
  assert.equal(replay.events.filter((e) => e.kind === 'failed').length, 0);
  console.log('PASS automatic reconnect, safe restart, no repeated bets');
  await launch('controller');
  // A second uiautomator dump can transiently suspend the system-bound service.
  // Reuse the setup form's measured button position to test the real disconnect.
  tap('disconnect');
  await until('local disconnect', (s) => s.devices[0]?.online === false);
  await delay(1200);
  assert.equal((await api()).data.devices[0].online, false);
  console.log('Android end-to-end test passed.');
} catch (error) {
  try {
    picture('android-error');
  } catch {}
  throw error;
} finally {
  await api('stop', 'POST').catch(() => {});
  if (reverse) adb('reverse', '--remove', 'tcp:3000');
  await fleet.close();
  rmSync(directory, { recursive: true, force: true });
}
