import { randomBytes } from 'node:crypto';
import { io } from 'socket.io-client';

export const keys = {
  admin: randomBytes(24).toString('base64url'),
  device: randomBytes(24).toString('base64url'),
};

export function apiFor(url) {
  return async (path = 'state', method = 'GET', body, key = keys.admin) => {
    const response = await fetch(url + '/api/' + path, {
      method,
      headers: { authorization: 'Bearer ' + key, 'content-type': 'application/json' },
      body: JSON.stringify(body),
    });
    return { status: response.status, data: await response.json() };
  };
}

export function connect(url, namespace = 'devices', auth = {}) {
  return io(url + '/' + namespace, {
    auth: {
      token: namespace === 'devices' ? keys.device : keys.admin,
      ...(namespace === 'devices'
        ? { deviceId: 'test-device-1', name: 'Test Phone', pairCode: 'PAIR-1', role: 'SCOUT' }
        : {}),
      ...auth,
    },
    transports: ['websocket'],
    reconnection: false,
    forceNew: true,
  });
}

export function next(socket, event, filter = () => true, timeout = 4000) {
  return new Promise((resolve, reject) => {
    const timer = setTimeout(() => {
      socket.off(event, handle);
      reject(new Error('Timed out waiting for ' + event));
    }, timeout);
    function handle(value) {
      if (filter(value)) {
        clearTimeout(timer);
        socket.off(event, handle);
        resolve(value);
      }
    }
    socket.on(event, handle);
  });
}
