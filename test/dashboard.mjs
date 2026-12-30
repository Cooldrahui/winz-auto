import assert from 'node:assert/strict';
import { mkdirSync } from 'node:fs';
import { chromium } from 'playwright-core';
import { createFleet } from '../server.js';
import { apiFor, keys, next, connect } from './helpers.js';

const service = createFleet({ keys });
const url = await service.listen();
const api = apiFor(url);
const out = '.test-artifacts';
mkdirSync(out, { recursive: true });
const devices = [];
let browser;
try {
  browser = await chromium.launch(
    process.env.CHROME_PATH ? { executablePath: process.env.CHROME_PATH } : { channel: 'chrome' }
  );
  const page = await browser.newPage({ viewport: { width: 1440, height: 950 } });
  page.setDefaultTimeout(6000);
  const errors = [];
  page.on('pageerror', (e) => errors.push(e.message));
  page.on('console', (e) => {
    if (e.type() === 'error' && !/401|409/.test(e.text())) errors.push(e.text());
  });
  const shot = (name) => page.screenshot({ path: out + '/' + name + '.png', fullPage: true });
  const el = (id) => page.locator('#' + id);
  await page.goto(url);
  await shot('login');
  await el('key').fill('bad-key');
  await el('join').click();
  await el('login-error').getByText('Invalid admin key.').waitFor();
  await el('key').fill(keys.admin);
  await el('join').click();
  await el('console').waitFor();
  await el('empty-title').waitFor();
  await shot('empty');
  for (const [i, name] of ['Pixel 7', 'Galaxy Tab S9', 'Pixel 8 Pro'].entries()) {
    const phone = connect(url, 'devices', { name, deviceId: 'demo-00' + (i + 1) });
    devices.push(phone);
    const ack = (state) =>
      phone.emit('device:status', {
        revision: state.revision,
        phase: state.running ? 'scanning' : 'stopped',
        venue: state.running ? (i === 0 ? 'Atlas' : 'Reef') : null,
      });
    for (const event of ['state:sync', 'patterns:update', 'global:start', 'global:stop'])
      phone.on(event, ack);
    await next(phone, 'state:sync');
  }
  devices[2].close();
  await el('summary')
    .getByText(/2 online.*2 synced.*1 offline/)
    .waitFor();
  await el('filter').selectOption('offline');
  assert.equal(await el('fleet').locator('tr').count(), 1);
  await el('filter').selectOption('all');
  await el('add').click();
  await page.getByLabel('Sequence 4').fill('bbpt');
  await page.getByLabel('Bet on 4').selectOption('TIE');
  await el('size').fill('25');
  assert(await el('start').isDisabled());
  const published = next(devices[0], 'patterns:update');
  await el('save').click();
  assert.equal((await published).patterns[3].bet, 'TIE');
  const start = next(devices[0], 'global:start');
  await el('start').click();
  const control = await start;
  assert.equal(control.betSize, 25);
  for (const i of [0, 1])
    devices[i].emit('device:bet', {
      venue: i === 0 ? 'Atlas' : 'Reef',
      round: '05-100',
      ...control.patterns[i],
      betSize: control.betSize,
      result: 'confirmed',
      revision: control.revision,
    });
  await el('fleet').getByText('Banker · 25 cr').waitFor();
  await el('notice').waitFor({ state: 'hidden' });
  await shot('dashboard');
  for (const width of [320, 390, 768, 890, 1024, 1280]) {
    await page.setViewportSize({ width, height: 900 });
    const overflows = await page.evaluate(
      () => document.documentElement.scrollWidth > window.innerWidth
    );
    assert.equal(overflows, false, 'overflow at ' + width);
    if (width === 390) await shot('dashboard-mobile');
  }
  await page.getByLabel('Remove pattern 4').click();
  await api('patterns', 'PUT', { betSize: 80 });
  await el('edit-warning').waitFor();
  assert(await el('save').isDisabled());
  await el('reload').click();
  assert.equal(await el('size').inputValue(), '80');
  const stopped = next(devices[0], 'global:stop');
  await el('halt').click();
  assert.equal((await stopped).running, false);
  await el('mode').getByText('Stopped').waitFor();
  await el('logout').click();
  await el('key').waitFor();
  assert.equal(await el('key').inputValue(), '');
  assert.deepEqual(errors, []);
  console.log(
    'Dashboard passed: login, fleet, filtering, rule editing, broadcast, conflicts, start, stop, six widths, logout.'
  );
} finally {
  devices.forEach((device) => device.close());
  await browser?.close();
  await service.close();
}
