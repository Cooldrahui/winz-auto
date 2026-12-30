'use strict';

const $ = (id) => document.getElementById(id);
const make = (name, text, className) => {
  const node = document.createElement(name);
  if (text != null) node.textContent = text;
  if (className) node.className = className;
  return node;
};
const clock = new Intl.DateTimeFormat(undefined, { timeStyle: 'medium', hour12: false });
const date = new Intl.DateTimeFormat(undefined, {
  month: 'short',
  day: 'numeric',
  hour: '2-digit',
  minute: '2-digit',
});
const titleCase = (word) => word[0].toUpperCase() + word.slice(1).toLowerCase();
const configKey = (control) => JSON.stringify([control.patterns, control.betSize]);
let access = '';
let socket;
let fleet;
let edited = false;
let saving = false;
let starting = false;
let initial = '';
let noticeTimer;

for (const item of '110200100221002110012201002210000200') {
  $('signin')
    .querySelector('.road')
    .append(make('span', null, ['', 'filled', 'ring'][Number(item)]));
}

async function request(path, method = 'GET', body, key = access) {
  const response = await fetch('/api/' + path, {
    method,
    headers: { authorization: 'Bearer ' + key, 'content-type': 'application/json' },
    signal: AbortSignal.timeout(6000),
    body: JSON.stringify(body),
  });
  const result = await response.json();
  if (!response.ok) throw new Error(result.error || 'Request failed.');
  return result;
}

function notice(text, ok = false) {
  clearTimeout(noticeTimer);
  $('notice').className = ok ? 'ok' : '';
  $('notice').textContent = text;
  $('notice').hidden = false;
  if (ok)
    noticeTimer = setTimeout(() => {
      $('notice').hidden = true;
    }, 4000);
}

function connection(connected) {
  $('connection').textContent = connected ? 'Connected' : 'Reconnecting';
  $('connection').classList.toggle('down', !connected);
  if (!connected)
    notice(
      'Live updates paused. Device status may be out of date. Global stop is still available over HTTP.'
    );
  else $('notice').hidden = true;
  editorState();
}

function logout() {
  socket?.removeAllListeners().disconnect();
  socket = null;
  access = '';
  fleet = null;
  initial = '';
  edited = false;
  $('login').reset();
  $('login-error').textContent = '';
  $('console').hidden = true;
  $('signin').hidden = false;
  $('key').focus();
}

$('logout').onclick = logout;
$('login').onsubmit = async (event) => {
  event.preventDefault();
  $('join').disabled = true;
  $('login-error').textContent = '';
  try {
    const key = $('key').value.trim();
    const state = await request('state', 'GET', undefined, key);
    access = key;
    $('key').value = '';
    socket = io('/admin', { transports: ['websocket'], auth: { token: key } });
    socket.on('connect', () => connection(true));
    socket.on('disconnect', () => connection(false));
    socket.on('connect_error', (error) => {
      if (!socket.active) {
        logout();
        $('login-error').textContent = 'Controller rejected the admin session.';
      } else connection(false);
    });
    socket.on('fleet:state', update);
    $('signin').hidden = true;
    $('console').hidden = false;
    $('notice').hidden = true;
    update(state);
  } catch (error) {
    $('login-error').textContent = error.message;
  } finally {
    $('join').disabled = false;
  }
};

function drawDevices() {
  const filter = $('filter').value;
  const devices = fleet.devices.filter((d) => filter === 'all' || d.online === (filter === 'online'));
  $('empty').hidden = devices.length > 0;
  $('empty-title').textContent = fleet.devices.length ? 'No matching devices' : 'No devices yet';
  $('empty-text').textContent = fleet.devices.length
    ? 'Choose a different connection filter.'
    : 'Connect an Android device with the device key.';
  $('device-count').textContent = String(devices.length);
  $('fleet').replaceChildren(
    ...devices.map((device) => {
      const row = make('tr');
      const name = make('td', device.name);
      name.title = device.id;
      name.append(make('small', device.id.slice(0, 8)));
      const status = make('td');
      status.append(
        make('span', device.online ? 'Online' : 'Offline', 'pill' + (device.online ? ' yes' : ''))
      );
      const phase = make('td', titleCase(device.phase));
      const synced = device.revision === fleet.control.revision;
      const detail = device.online
        ? synced
          ? [device.venue, 'v' + device.revision].filter(Boolean).join(' · ')
          : 'Sync pending'
        : date.format(device.lastSeen);
      phase.append(make('small', detail));
      const bet = device.lastBet;
      const last = make('td', bet ? titleCase(bet.bet) + ' · ' + bet.betSize + ' cr' : '—');
      if (bet)
        last.append(make('small', bet.result === 'confirmed' ? clock.format(bet.at) : 'Unconfirmed'));
      row.append(name, status, phase, last);
      return row;
    })
  );
}
$('filter').onchange = drawDevices;

function update(data) {
  if (!access || (fleet && data.control.revision < fleet.control.revision)) return;
  fleet = data;
  const { control, devices, events } = data;
  const online = devices.filter((d) => d.online);
  const synced = online.filter((d) => d.revision === control.revision);
  $('summary').textContent =
    online.length +
    ' online  ·  ' +
    synced.length +
    ' synced  ·  ' +
    (devices.length - online.length) +
    ' offline';
  $('mode').textContent = control.running ? 'Running' : 'Stopped';
  $('mode').classList.toggle('yes', control.running);
  $('halt').classList.toggle('live', control.running);
  $('revision').textContent = 'v' + control.revision;
  drawDevices();
  $('events').replaceChildren(
    ...events.map((event) => {
      const li = make('li');
      const status = ['connected', 'global:start', 'confirmed'].includes(event.kind)
        ? 'good'
        : ['global:stop', 'failed'].includes(event.kind)
          ? 'bad'
          : event.kind === 'patterns:update'
            ? 'edit'
            : '';
      const time = make('time', clock.format(event.at));
      time.dateTime = new Date(event.at).toISOString();
      time.title = date.format(event.at);
      li.append(make('span', null, 'event-dot ' + status), make('span', event.message), time);
      return li;
    })
  );
  if (!edited && initial !== configKey(control)) loadSettings();
  editorState();
}

function editorState() {
  if (!fleet) return;
  const rows = $('patterns').children;
  const conflict = edited && configKey(fleet.control) !== initial;
  const connected = !!socket?.connected;
  $('edit-warning').hidden = !conflict;
  $('add').disabled = rows.length >= 16 || saving;
  $('start').disabled = starting || fleet.control.running || edited || saving || !connected;
  $('save').disabled = !edited || saving || conflict || !connected;
  $('edit-state').textContent = saving ? 'Publishing…' : edited ? 'Unsaved changes' : 'Settings saved';
  $('size').disabled = saving;
  for (const [i, row] of Array.from(rows).entries()) {
    const input = row.querySelector('input');
    const select = row.querySelector('select');
    const remove = row.querySelector('button');
    input.disabled = select.disabled = saving;
    input.setAttribute('aria-label', 'Sequence ' + (i + 1));
    select.setAttribute('aria-label', 'Bet on ' + (i + 1));
    remove.setAttribute('aria-label', 'Remove pattern ' + (i + 1));
    remove.disabled = rows.length === 1 || saving;
  }
}

function dirty() {
  edited = true;
  editorState();
}

function addRule({ sequence = '', bet = 'PLAYER' } = {}) {
  const row = $('pattern').content.firstElementChild.cloneNode(true);
  const input = row.querySelector('input');
  const select = row.querySelector('select');
  input.value = sequence;
  select.value = bet;
  function preview() {
    const value = input.value.toUpperCase();
    const letters = /^[BPT]{1,4}$/.test(value) ? Array.from(value) : [];
    row.querySelector('.chips').replaceChildren(...letters.map((c) => make('i', c, c.toLowerCase())));
  }
  input.oninput = preview;
  input.onblur = () => {
    input.value = input.value.toUpperCase();
  };
  row.querySelector('button').onclick = () => {
    row.remove();
    dirty();
  };
  preview();
  $('patterns').append(row);
  return input;
}

function loadSettings() {
  const { control } = fleet;
  initial = configKey(control);
  edited = false;
  $('patterns').replaceChildren();
  control.patterns.forEach(addRule);
  $('size').value = control.betSize;
  editorState();
}
$('settings').oninput = dirty;
$('add').onclick = () => {
  const input = addRule();
  dirty();
  input.focus();
};
$('reload').onclick = loadSettings;
$('settings').onsubmit = async (event) => {
  event.preventDefault();
  if ($('save').disabled) return;
  const patterns = Array.from($('patterns').children, (row) => ({
    sequence: row.querySelector('input').value.toUpperCase(),
    bet: row.querySelector('select').value,
  }));
  const current = socket;
  saving = true;
  editorState();
  try {
    const result = await request('patterns', 'PUT', {
      patterns,
      betSize: $('size').valueAsNumber,
      ifRevision: fleet.control.revision,
    });
    if (current !== socket) return;
    edited = false;
    update(result);
    loadSettings();
    notice('Settings broadcast to the fleet.', true);
  } catch (error) {
    if (current === socket) notice(error.message);
  } finally {
    saving = false;
    editorState();
  }
};

async function command(action) {
  const current = socket;
  const start = action === 'start';
  if (start) starting = true;
  editorState();
  try {
    const result = await request(action, 'POST', start ? { ifRevision: fleet.control.revision } : {});
    if (socket !== current) return;
    update(result);
    if (fleet.control.revision === result.control.revision)
      notice('Global ' + action + ' issued.', true);
  } catch (error) {
    if (socket === current) notice('Could not confirm global ' + action + '. ' + error.message);
  } finally {
    if (start) starting = false;
    editorState();
  }
}
$('start').onclick = () => command('start');
$('halt').onclick = () => command('stop');
