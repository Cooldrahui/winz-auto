import { execFileSync } from 'node:child_process';
import { createHash } from 'node:crypto';
import { copyFileSync, existsSync, mkdirSync, readdirSync, readFileSync, writeFileSync } from 'node:fs';
import { homedir, tmpdir } from 'node:os';
import { dirname, join, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';

const root = dirname(dirname(fileURLToPath(import.meta.url)));
const windows = process.platform === 'win32';
const sdk =
  process.env.ANDROID_HOME ||
  process.env.ANDROID_SDK_ROOT ||
  (windows
    ? join(homedir(), 'AppData', 'Local', 'Android', 'Sdk')
    : process.platform === 'darwin'
      ? join(homedir(), 'Library', 'Android', 'sdk')
      : join(homedir(), 'Android', 'Sdk'));
const apks = join(root, 'apks');
const artifacts = [
  ['app/outputs/apk/debug/app-debug.apk', 'AutoAuto-debug.apk'],
  ['lobby/outputs/apk/atlas/debug/lobby-atlas-debug.apk', 'Atlas-demo.apk'],
  ['lobby/outputs/apk/reef/debug/lobby-reef-debug.apk', 'Reef-demo.apk'],
];
const digest = (value) => createHash('sha256').update(value).digest('hex');
const sums = () =>
  artifacts.map(([, name]) => digest(readFileSync(join(apks, name))) + '  ' + name + '\n').join('');

function build() {
  // Keep incremental build products out of cloud-synced project folders.
  const outputs = process.env.AUTO_BUILD_DIR
    ? resolve(process.env.AUTO_BUILD_DIR)
    : join(tmpdir(), 'auto-auto-' + digest(root).slice(0, 12));
  const env = { ...process.env, ORG_GRADLE_PROJECT_autoBuildDir: outputs };
  if (existsSync(sdk)) env.ANDROID_HOME = sdk;
  if (!env.JAVA_HOME) {
    const jdks = join(homedir(), '.jdks');
    const candidates = existsSync(jdks) ? readdirSync(jdks).map((name) => join(jdks, name)) : [];
    if (windows)
      candidates.push(
        join(process.env.ProgramFiles || 'C:\\Program Files', 'Android', 'Android Studio', 'jbr')
      );
    const supported = candidates.find(
      (home) =>
        existsSync(join(home, 'release')) &&
        /^JAVA_VERSION="(17|21)[."]/m.test(readFileSync(join(home, 'release'), 'utf8'))
    );
    if (supported) env.JAVA_HOME = supported;
  }
  const tasks = [
    ':app:assembleDebug',
    ':lobby:assembleDebug',
    ':app:testDebugUnitTest',
    ':app:lintDebug',
    ':lobby:lintAtlasDebug',
    ':lobby:lintReefDebug',
    '--console=plain',
  ];
  const command = windows ? 'cmd.exe' : 'sh';
  const args = windows ? ['/d', '/c', 'gradlew.bat', ...tasks] : ['./gradlew', ...tasks];
  execFileSync(command, args, { cwd: join(root, 'android'), env, windowsHide: true, stdio: 'inherit' });
  mkdirSync(apks, { recursive: true });
  for (const [source, name] of artifacts) copyFileSync(join(outputs, source), join(apks, name));
  writeFileSync(join(apks, 'SHA256SUMS'), sums());
  console.log('Verified the build and copied all three APKs to ' + apks);
}

function install() {
  const checksums = join(apks, 'SHA256SUMS');
  if (!existsSync(checksums) || sums() !== readFileSync(checksums, 'utf8').replaceAll('\r\n', '\n')) {
    throw new Error('Missing or mismatched demo APKs. Run npm run android:build first.');
  }
  const localAdb = join(sdk, 'platform-tools', windows ? 'adb.exe' : 'adb');
  const adb = (...args) =>
    execFileSync(existsSync(localAdb) ? localAdb : 'adb', args, {
      encoding: 'utf8',
      windowsHide: true,
    }).trim();
  const serial = process.env.ANDROID_SERIAL || adb('get-serialno');
  if (!serial || serial === 'unknown')
    throw new Error('Connect one authorized device or set ANDROID_SERIAL.');
  const run = (...args) => adb('-s', serial, ...args);
  if (run('get-state') !== 'device') throw new Error('Device is not ready.');
  const port = Number(process.env.PORT || 3000);
  if (!Number.isInteger(port) || port < 1 || port > 65535) throw new Error('Invalid PORT.');
  for (const [, name] of artifacts) {
    console.log(name, run('install', '-r', join(apks, name)));
  }
  const bindings = run('reverse', '--list')
    .split(/\r?\n/)
    .map((row) => row.split(/\s+/));
  const existing = bindings.find((row) => row.at(-2) === 'tcp:3000');
  if (existing && existing.at(-1) !== 'tcp:' + port) {
    throw new Error('Device port 3000 already has a different adb reverse mapping.');
  }
  if (!existing) run('reverse', '--no-rebind', 'tcp:3000', 'tcp:' + port);
  console.log('USB connection ready for ' + serial + '. Open Auto Auto and use http://127.0.0.1:3000.');
}

switch (process.argv[2]) {
  case 'build':
    build();
    break;
  case 'install':
    install();
    break;
  default:
    throw new Error('Choose build or install.');
}
