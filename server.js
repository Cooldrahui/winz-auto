import { randomBytes, timingSafeEqual } from 'node:crypto';
import { mkdirSync, readFileSync, writeFileSync } from 'node:fs';
import { createServer } from 'node:http';
import { homedir } from 'node:os';
import { dirname, join, resolve } from 'node:path';
import { DatabaseSync } from 'node:sqlite';
import { fileURLToPath } from 'node:url';
import express from 'express';
import { Server as SocketServer } from 'socket.io';

const file = fileURLToPath(import.meta.url);
const base = dirname(file);
const defaults = {
  patterns: [
    { sequence: 'BBBP', bet: 'PLAYER' },
    { sequence: 'PPPB', bet: 'BANKER' },
    { sequence: 'BPTP', bet: 'TIE' },
  ],
  betSize: 10,
};
const sides = new Set(['PLAYER', 'BANKER', 'TIE']);
const phases = new Set(['stopped', 'waiting', 'scanning', 'paused', 'error']);
const venues = new Set(['Atlas', 'Reef']);
const isRecord = (value) => !!value && typeof value === 'object' && !Array.isArray(value);
const validSize = (n) => Number.isInteger(n) && n >= 1 && n <= 10000;
const validKey = (key) => typeof key === 'string' && /^[A-Za-z0-9_-]{24,128}$/.test(key);

function matches(key, input) {
  if (typeof input !== 'string' || input.length > 128) return false;
  const candidate = Buffer.from(input);
  return candidate.length === key.length && timingSafeEqual(Buffer.from(key), candidate);
}

function keysFor(directory) {
  if (process.env.AUTO_ADMIN_KEY || process.env.AUTO_DEVICE_KEY) {
    return { admin: process.env.AUTO_ADMIN_KEY, device: process.env.AUTO_DEVICE_KEY };
  }
  const path = join(directory, 'keys.json');
  try {
    writeFileSync(
      path,
      JSON.stringify(
        {
          admin: randomBytes(24).toString('base64url'),
          device: randomBytes(24).toString('base64url'),
        },
        null,
        2
      ),
      { flag: 'wx', mode: 0o600 }
    );
  } catch (error) {
    if (error.code !== 'EEXIST') throw error;
  }
  return JSON.parse(readFileSync(path, 'utf8'));
}

function checkKeys(keys) {
  if (!validKey(keys.admin) || !validKey(keys.device) || keys.admin === keys.device) {
    throw new Error(
      'Use distinct admin and device keys of 24–128 letters, digits, underscores or hyphens.'
    );
  }
}

function validateConfig(input, current) {
  if (
    !isRecord(input) ||
    Object.keys(input).some((k) => !['patterns', 'betSize', 'ifRevision'].includes(k))
  ) {
    throw new Error('Expected patterns, betSize or both.');
  }
  if (!('patterns' in input) && !('betSize' in input)) throw new Error('No settings supplied.');
  const betSize = 'betSize' in input ? input.betSize : current.betSize;
  const rules = 'patterns' in input ? input.patterns : current.patterns;
  if (!validSize(betSize)) throw new Error('Bet size must be a whole number from 1 to 10,000.');
  if (!Array.isArray(rules) || rules.length < 1 || rules.length > 16) {
    throw new Error('Supply 1–16 patterns.');
  }
  const seen = new Set();
  const patterns = rules.map((rule, index) => {
    const sequence = typeof rule?.sequence === 'string' ? rule.sequence.trim().toUpperCase() : '';
    const bet = typeof rule?.bet === 'string' ? rule.bet.trim().toUpperCase() : '';
    if (!/^[BPT]{1,12}$/.test(sequence) || !sides.has(bet)) {
      throw new Error(
        'Pattern ' + (index + 1) + ' needs 1–12 B/P/T results and a Player, Banker or Tie pick.'
      );
    }
    if (seen.has(sequence)) throw new Error('Duplicate pattern ' + sequence + '.');
    seen.add(sequence);
    return { sequence, bet };
  });
  return { patterns, betSize };
}

// The controller is intentionally single-process. Only configuration survives as
// an instruction. A restart always advances the revision and disarms the fleet.
export function createFleet({ keys, dbPath = ':memory:', pulseMs = 2500 }) {
  checkKeys(keys);
  const db = new DatabaseSync(dbPath);
  db.exec(
    'PRAGMA journal_mode=WAL; PRAGMA busy_timeout=3000;' +
      'CREATE TABLE IF NOT EXISTS config (id INTEGER PRIMARY KEY, revision INTEGER, value TEXT);' +
      'CREATE TABLE IF NOT EXISTS devices (id TEXT PRIMARY KEY, name TEXT, seen INTEGER);' +
      'CREATE TABLE IF NOT EXISTS events (id INTEGER PRIMARY KEY AUTOINCREMENT, at INTEGER, kind TEXT, message TEXT);'
  );
  const saved = db.prepare('SELECT revision, value FROM config WHERE id=1').get();
  let control = {
    ...(saved ? validateConfig(JSON.parse(saved.value), defaults) : defaults),
    revision: (saved?.revision ?? 0) + 1,
    running: false,
  };
  const store = db.prepare('INSERT OR REPLACE INTO config VALUES (1, ?, ?)');
  function save({ revision, patterns, betSize }) {
    store.run(revision, JSON.stringify({ patterns, betSize }));
  }
  save(control);
  const recordDevice = db.prepare('INSERT OR REPLACE INTO devices VALUES (?, ?, ?)');
  const listDevices = db.prepare('SELECT * FROM devices ORDER BY seen DESC, id');
  const addEvent = db.prepare('INSERT INTO events (at, kind, message) VALUES (?, ?, ?)');
  const trimEvents = db.prepare('DELETE FROM events WHERE id <= (SELECT MAX(id) - 120 FROM events)');
  const recent = db.prepare('SELECT * FROM events ORDER BY id DESC LIMIT 40');
  const live = new Map();
  const app = express();
  const http = createServer(app);
  const io = new SocketServer(http, {
    transports: ['websocket'],
    maxHttpBufferSize: 8192,
    pingInterval: 5000,
    pingTimeout: 5000,
    connectTimeout: 8000,
    allowRequest(req, allow) {
      // Native clients can omit Origin. Browsers must be same-origin.
      try {
        const origin = req.headers.origin;
        allow(null, !origin || new URL(origin).host === req.headers.host);
      } catch {
        allow(null, false);
      }
    },
  });
  const admins = io.of('/admin');
  const devices = io.of('/devices');
  let closing = false;
  let pending = null;
  function audit(kind, message) {
    addEvent.run(Date.now(), kind, message);
    trimEvents.run();
  }
  function snapshot() {
    const rows = listDevices.all().map(({ id, name, seen }) => {
      const client = live.get(id);
      return {
        id,
        name,
        online: !!client,
        lastSeen: client?.seen ?? seen,
        phase: client?.phase ?? 'offline',
        revision: client?.revision ?? null,
        venue: client?.venue ?? null,
        lastBet: client?.lastBet ?? null,
        pairCode: client?.pairCode ?? null,
        role: client?.role ?? null,
        lastStrike: client?.lastStrike ?? null,
      };
    });
    rows.sort((a, b) => Number(b.online) - Number(a.online) || b.lastSeen - a.lastSeen);
    return { control, devices: rows, events: recent.all() };
  }
  function publish() {
    if (pending || closing) return;
    pending = setTimeout(() => {
      pending = null;
      if (admins.sockets.size) admins.emit('fleet:state', snapshot());
    }, 45);
  }
  const deny = (next) => next(new Error('Unauthorized'));
  admins.use((socket, next) => {
    if (!matches(keys.admin, socket.handshake.auth?.token)) return deny(next);
    next();
  });
  admins.on('connection', (socket) => socket.emit('fleet:state', snapshot()));
  devices.use((socket, next) => {
    const { token, deviceId, name, pairCode, role } = socket.handshake.auth ?? {};
    if (
      !matches(keys.device, token) ||
      typeof deviceId !== 'string' ||
      !/^[a-zA-Z0-9_-]{8,64}$/.test(deviceId) ||
      typeof name !== 'string' ||
      !/^[a-zA-Z0-9][a-zA-Z0-9 ._-]{0,39}$/.test(name) ||
      typeof pairCode !== 'string' ||
      !/^[A-Za-z0-9_-]{3,32}$/.test(pairCode) ||
      !['SCOUT', 'EXECUTOR'].includes(role)
    )
      return deny(next);
    socket.data.deviceId = deviceId;
    socket.data.name = name;
    socket.data.pairCode = pairCode;
    socket.data.role = role;
    next();
  });
  devices.on('connection', (socket) => {
    const { deviceId: id, name, pairCode, role } = socket.data;
    const prior = live.get(id);
    const client = { socket, seen: Date.now(), phase: 'syncing', revision: null, venue: null, pairCode, role };
    live.set(id, client);
    prior?.socket.disconnect(true);
    recordDevice.run(id, name, client.seen);
    audit('connected', name + ' connected.');
    socket.emit('state:sync', control);
    publish();

    let savedAt = client.seen;
    let windowStart = client.seen;
    let messages = 0;
    socket.use((_packet, next) => {
      if (Date.now() - windowStart > 1000) {
        windowStart = Date.now();
        messages = 0;
      }
      if (live.get(id) !== client || ++messages > 32) return socket.disconnect(true);
      next();
    });
    socket.on('device:status', (data) => {
      if (
        !isRecord(data) ||
        !phases.has(data.phase) ||
        data.revision !== control.revision ||
        (data.venue != null && !venues.has(data.venue))
      )
        return;
      const changed =
        client.phase !== data.phase ||
        client.revision !== data.revision ||
        client.venue !== (data.venue ?? null);
      Object.assign(client, {
        seen: Date.now(),
        phase: data.phase,
        revision: data.revision,
        venue: data.venue ?? null,
      });
      if (client.seen - savedAt >= 30000) {
        recordDevice.run(id, name, client.seen);
        savedAt = client.seen;
      }
      if (changed) publish();
    });
    // SCOUT -> server -> EXECUTOR (same pairCode, other role)
    socket.on('device:strike', (data) => {
      if (role !== 'SCOUT' || !control.running || !isRecord(data) ||
          data.revision !== control.revision ||
          typeof data.tableId !== 'string' || !/^[A-Za-z0-9_-]{1,32}$/.test(data.tableId) ||
          !control.patterns.some((p) => p.sequence === data.sequence && p.bet === data.bet) ||
          data.betSize !== control.betSize) return;
      client.lastStrike = { ...data, from: name, at: Date.now() };
      for (const other of live.values()) {
        if (other.pairCode === pairCode && other.role === 'EXECUTOR' && other !== client) {
          other.socket.emit('pair:strike', { ...data, revision: control.revision,
            pairCode, scout: name, at: Date.now() });
          audit('strike', name + ' struck ' + data.sequence + ' → ' + data.bet + ' @ ' + data.tableId + '.');
          publish();
        }
      }
    });
    socket.on('device:bet', (data) => {
      if (
        !isRecord(data) ||
        !control.running ||
        data.revision !== control.revision ||
        !venues.has(data.venue) && data.venue !== 'SexyBac' ||
        typeof data.round !== 'string' ||
        !/^\d{2}-\d{1,12}$|^live-\d+$/.test(data.round) ||
        data.betSize !== control.betSize ||
        !control.patterns.some((p) => p.sequence === data.sequence && p.bet === data.bet) ||
        !['confirmed', 'failed'].includes(data.result)
      )
        return;
      const { venue, round, bet, sequence, betSize, result } = data;
      client.lastBet = { venue, round, bet, sequence, betSize, result, at: Date.now() };
      audit(
        result,
        name +
          ' · ' +
          venue +
          ' ' +
          round.split('-')[0] +
          ' · ' +
          sequence +
          ' → ' +
          bet +
          ' · ' +
          betSize +
          ' cr ' +
          (result === 'confirmed' ? 'confirmed.' : 'unconfirmed after retry.')
      );
      publish();
    });
    socket.on('disconnect', () => {
      if (live.get(id) !== client) return;
      live.delete(id);
      recordDevice.run(id, name, Date.now());
      audit('disconnected', name + ' disconnected.');
      publish();
    });
  });

  const heartbeat = setInterval(() => {
    for (const client of live.values()) {
      if (Date.now() - client.seen > 15000) client.socket.disconnect(true);
    }
    devices.emit('state:sync', control);
  }, pulseMs);
  heartbeat.unref();

  app.disable('x-powered-by');
  app.use((_req, res, next) => {
    res.set({
      'Cache-Control': 'no-store',
      'Content-Security-Policy':
        "default-src 'self'; connect-src 'self'; object-src 'none'; frame-ancestors 'none'; base-uri 'none'; form-action 'self'",
      'X-Content-Type-Options': 'nosniff',
      'Referrer-Policy': 'no-referrer',
    });
    next();
  });
  app.get(['/', '/admin.html'], (_req, res) => res.sendFile(join(base, 'admin.html')));
  for (const asset of ['admin.css', 'admin.js', 'mark.svg']) {
    app.get('/' + asset, (_req, res) => res.sendFile(join(base, asset)));
  }
  app.get('/healthz', (_req, res) => res.json({ ok: true }));
  app.use('/api', (req, res, next) => {
    const authorization = req.get('authorization') ?? '';
    if (!authorization.startsWith('Bearer ') || !matches(keys.admin, authorization.slice(7))) {
      return res.status(401).json({ error: 'Invalid admin key.' });
    }
    next();
  });
  app.use('/api', express.json({ limit: '8kb', strict: true }));
  app.get('/api/state', (_req, res) => res.json(snapshot()));

  function apply(change, event, description, res) {
    const next = { ...control, ...change, revision: control.revision + 1 };
    // Stop takes effect even if persistence has become unavailable.
    if (event === 'global:stop') {
      control = next;
      devices.emit(event, control);
    }
    save(next);
    if (event !== 'global:stop') {
      control = next;
      devices.emit(event, control);
    }
    audit(event, description);
    publish();
    res.json(snapshot());
  }
  function fresh(req, res, next) {
    if (req.body?.ifRevision !== undefined && req.body.ifRevision !== control.revision) {
      return res.status(409).json({ error: 'Settings changed elsewhere. Reload the latest version.' });
    }
    next();
  }
  app.put('/api/patterns', fresh, (req, res) => {
    let change;
    try {
      change = validateConfig(req.body, control);
    } catch (error) {
      return res.status(400).json({ error: error.message });
    }
    apply(
      change,
      'patterns:update',
      'Published ' + change.patterns.length + ' patterns at ' + change.betSize + ' cr.',
      res
    );
  });
  app.post('/api/start', fresh, (_req, res) => {
    apply({ running: true }, 'global:start', 'Global start issued.', res);
  });
  app.post('/api/stop', (_req, res) => {
    apply({ running: false }, 'global:stop', 'Global stop issued.', res);
  });
  app.use((_req, res) => res.status(404).json({ error: 'Unknown endpoint.' }));
  app.use((error, _req, res, _next) => {
    const status = error.status ?? 500;
    if (status >= 500) console.error('Controller error:', error.code ?? error.name);
    res
      .status(status)
      .json({
        error:
          status === 413 ? 'Request too large.' : status === 400 ? 'Invalid JSON.' : 'Request failed.',
      });
  });
  audit('ready', 'Controller started with betting stopped.');
  return {
    http,
    listen(port = 0) {
      return new Promise((resolveListen, reject) => {
        http.once('error', reject);
        http.listen(port, process.env.HOST ?? '127.0.0.1', () => {
          http.off('error', reject);
          resolveListen('http://' + http.address().address + ':' + http.address().port);
        });
      });
    },
    async close() {
      if (closing) return;
      closing = true;
      clearTimeout(pending);
      clearInterval(heartbeat);
      devices.emit('global:stop', { ...control, running: false, revision: control.revision + 1 });
      await io.close();
      db.close();
    },
  };
}

if (process.argv[1] && resolve(process.argv[1]) === file) {
  const directory =
    process.env.AUTO_DATA_DIR || join(process.env.LOCALAPPDATA || homedir(), '.auto-auto');
  mkdirSync(directory, { recursive: true, mode: 0o700 });
  const keys = keysFor(directory);
  checkKeys(keys);
  if (process.argv.includes('--keys')) {
    console.log('Admin key:  ' + keys.admin + '\nDevice key: ' + keys.device);
  } else {
    const port = Number(process.env.PORT ?? 3000);
    if (!Number.isInteger(port) || port < 1 || port > 65535) throw new Error('Invalid PORT.');
    const fleet = createFleet({ keys, dbPath: join(directory, 'fleet.sqlite') });
    console.log('Auto Auto · ' + (await fleet.listen(port)));
    console.log('Run npm run keys in a separate terminal to view local keys.');
    for (const signal of ['SIGTERM', 'SIGINT']) process.once(signal, () => void fleet.close());
  }
}
