import { spawn } from 'node:child_process';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const repoRoot = path.resolve(__dirname, '..');

// Safety: unset all live Firebase credential environment variables
const env = { ...process.env };
for (const key of [
  'FIREBASE_CREDENTIALS_JSON',
  'FIREBASE_CREDENTIALS_PATH',
  'GOOGLE_APPLICATION_CREDENTIALS',
  'FIREBASE_SERVICE_ACCOUNT_JSON',
  'APP_FIREBASE_CREDENTIAL_PATH',
]) {
  delete env[key];
}

// Prepend JDK 21 on Windows if present
if (process.platform === 'win32') {
  const jdk21 = 'C:\\Program Files\\Java\\jdk-21\\bin';
  if (!String(env.PATH || '').includes(jdk21)) {
    env.PATH = `${jdk21};${env.PATH || ''}`;
  }
}

const extraArgs = process.argv.slice(2).join(' ');
const innerCmd = extraArgs
  ? `node e2e/orchestrate.mjs ${extraArgs}`
  : `node e2e/orchestrate.mjs`;

const child = spawn(
  'firebase',
  ['emulators:exec', '--only', 'auth,firestore', '--project', 'localgo-test-emulator', `"${innerCmd}"`],
  {
    cwd: repoRoot,
    env,
    stdio: 'inherit',
    shell: process.platform === 'win32',
  }
);

child.on('exit', (code) => {
  process.exit(code ?? 1);
});
