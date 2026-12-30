# Controller API and verification

[Quick start](../README.md)

## HTTP

Send the admin key in `Authorization: Bearer <admin-key>` and JSON requests as `application/json`. All successful API calls return a snapshot with `control`, `devices` and `events`. `GET /healthz` returns only liveness and requires no key.

| Method and path | Behavior |
| --- | --- |
| `GET /api/state` | Read control revision, device state and 40 recent events |
| `PUT /api/patterns` | Replace patterns, change bet size, or apply both together |
| `POST /api/start` | Start all connected devices and arm future connections |
| `POST /api/stop` | Stop the fleet without requiring the caller’s revision to be current |

~~~json
{
  "patterns": [
    { "sequence": "BBBP", "bet": "PLAYER" },
    { "sequence": "PPPB", "bet": "BANKER" },
    { "sequence": "BPTP", "bet": "TIE" }
  ],
  "betSize": 10
}
~~~

The server accepts 1–16 unique patterns with 1–12 results each. The bet size is an integer from 1 to 10,000. A missing field keeps its saved value. Invalid updates return HTTP 400 without changing state. Pass the current numeric `ifRevision` to updates or start requests to reject stale edits with HTTP 409. Invalid credentials return HTTP 401.

### PowerShell example

~~~powershell
$base = 'http://127.0.0.1:3000/api'
$headers = @{ Authorization = 'Bearer ' + $env:AUTO_ADMIN_KEY }
$state = Invoke-RestMethod "$base/state" -Headers $headers
$body = @{
    ifRevision = $state.control.revision
    patterns = @(@{ sequence = 'BBBP'; bet = 'PLAYER' })
    betSize = 25
} | ConvertTo-Json -Depth 4
Invoke-RestMethod "$base/patterns" -Method Put -Headers $headers -ContentType 'application/json' -Body $body
Invoke-RestMethod "$base/start" -Method Post -Headers $headers
Invoke-RestMethod "$base/stop" -Method Post -Headers $headers
~~~

Set `AUTO_ADMIN_KEY` in the **calling terminal** to the admin key shown by `npm run keys`. If injecting credentials into the server environment instead of generating them, supply both `AUTO_ADMIN_KEY` and `AUTO_DEVICE_KEY`. Each must be 24–128 URL-safe characters using letters, digits, hyphens and underscores.

## Socket.IO

The Java client uses [Socket.IO namespace authentication](https://socketio.github.io/socket.io-client-java/initialization.html) with WebSocket transport. The dashboard receives `fleet:state` on `/admin`. The Android service joins `/devices` with `token`, `deviceId` and `name` in its auth payload. The device key cannot issue admin commands.

Every `state:sync`, `global:start`, `global:stop` and `patterns:update` includes the full control state. A sync is sent on connection and every 2.5 seconds. The service rejects older revisions and requires a fresh running state within eight seconds. Disconnecting cancels queued actions. A reconnection adopts the server’s current state. Restarting the server preserves settings, advances the revision and always starts stopped.

A device responds with `device:status` including the applied revision, phase and current lobby if available. A matching revision is shown as synced. A device with no valid status for more than 15 seconds is dropped on a subsequent heartbeat. A new connection with the same ID replaces the old socket.

## Execution behavior

- The service restricts events to the Atlas and Reef packages, checks the active window and requires a matching signing certificate. Android protects binding through `BIND_ACCESSIBILITY_SERVICE`.
- A main-looper handler owns all scan state. The service requests [view IDs](https://developer.android.com/reference/android/view/accessibility/AccessibilityNodeInfo#findAccessibilityNodeInfosByViewId(java.lang.String)), reads one table at a time, uses exact text matches when appropriate and changes direction at the end of the list.
- It sets the stake with `ACTION_SET_TEXT` and checks the field again before `ACTION_CLICK`. It rereads the same table’s receipt. A missing confirmation permits one retry if the table, history, stake and command are unchanged. A stop or window change cancels the pending action.
- Each lobby independently rejects duplicate bets for a table and round. A successful receipt or exhausted retry emits `device:bet` with the venue, table/round identifier, matched rule, pick, credits, revision and outcome. No screenshots or full UI trees are sent. The event stream is for demonstration telemetry. Interrupted receipts may be absent after a disconnect.

## Runtime and storage

One server process owns the SQLite file and live sockets. `PORT` defaults to 3000. `AUTO_DATA_DIR` defaults to `.auto-auto` under `LOCALAPPDATA` on Windows or the home directory elsewhere. Local files contain generated keys, settings, known device IDs and names, last-seen times and up to 120 activity events. Keep that directory private. The phone encrypts its connection profile with Android Keystore. The dashboard holds credentials in memory until sign-out or page reload.

The Android client permits plain HTTP only for loopback, localhost and the emulator host alias. For a private HTTPS deployment, forward HTTP and WebSocket upgrades from a trusted TLS endpoint to the loopback server, preserve the Host header and enter the HTTPS origin on the phone. The included demo was exercised over a local ADB reverse tunnel.

## Verification

| Command | Coverage |
| --- | --- |
| `npm test` | Seven backend tests, including generated keys, roles, 32 simultaneous clients, updates, stale revisions, device takeover and persistence |
| `npm run test:ui` | Headless Chrome sign-in, live fleet, filtering, editing, broadcast, conflict handling, commands, logout and six viewport widths. Set `CHROME_PATH` for a nonstandard Chrome installation. |
| `npm run android:build` | Eight JVM tests covering matching, validation, lease expiry, stop, retry and duplicate prevention, plus Android lint and three APKs |
| `npm run test:android` | Dedicated emulator only. Exercises all three picks in both venues, reverse scrolling, a live stake change, foreground checks, server restart, duplicate prevention and local disconnect. |

Use a fresh disposable emulator named `AutoAutoDemoTest` with `ANDROID_SERIAL` set, all three APKs installed, the service enabled manually and the default controller URL. Remove its port 3000 mapping with `adb reverse --remove tcp:3000` before the end-to-end test. That test clears **only the two emulator lobby histories**, enters a temporary device key, uses a temporary server and removes its own mapping on exit. It writes screenshots to `.test-artifacts/`. It refuses physical devices and differently named emulators.

The packaged demo was checked on Windows with Node.js 26.15.1, JDK 17 and an API 37 x86_64 Android emulator. The 32-client test uses Socket.IO clients. The Android test uses one virtual phone.
