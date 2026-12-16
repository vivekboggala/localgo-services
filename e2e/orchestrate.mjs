import { spawn } from 'node:child_process';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const repoRoot = path.resolve(__dirname, '..');

const ADMIN_EMAIL = process.env.ADMIN_BOOTSTRAP_EMAIL || 'admin@localgo.e2e.test';
const ADMIN_PASSWORD = process.env.ADMIN_BOOTSTRAP_PASSWORD || 'AdminPass@1234';

const children = [];

function spawnManaged(name, cmd, args, cwd, extraEnv = {}) {
  const proc = spawn(cmd, args, {
    cwd,
    env: { ...process.env, ...extraEnv },
    stdio: 'pipe',
    shell: process.platform === 'win32',
  });
  proc.stdout.on('data', (d) => {
    const line = d.toString().trim();
    if (line) console.log(`[${name}] ${line}`);
  });
  proc.stderr.on('data', (d) => {
    const line = d.toString().trim();
    if (line) console.error(`[${name}:err] ${line}`);
  });
  children.push(proc);
  return proc;
}

function killTree(proc) {
  if (!proc || proc.killed || proc.exitCode !== null) return;
  try {
    if (process.platform === 'win32') {
      spawn('taskkill', ['/pid', String(proc.pid), '/T', '/F'], { stdio: 'ignore' });
    } else {
      proc.kill('SIGTERM');
    }
  } catch {
    // ignore
  }
}

function cleanup() {
  for (const c of children) {
    killTree(c);
  }
}

process.on('SIGINT', () => { cleanup(); process.exit(130); });
process.on('SIGTERM', () => { cleanup(); process.exit(143); });

async function waitForUrl(url, label, timeoutMs = 120_000) {
  const start = Date.now();
  while (Date.now() - start < timeoutMs) {
    try {
      const res = await fetch(url);
      if (res.ok) {
        console.log(`[orchestrate] ${label} is ready at ${url}`);
        return;
      }
    } catch {
      // retry
    }
    await new Promise((r) => setTimeout(r, 1500));
  }
  throw new Error(`Timed out waiting for ${label} at ${url}`);
}

async function main() {
  try {
    console.log('[orchestrate] Starting Spring Boot backend (profile=e2e, port=8081)...');
    spawnManaged(
      'backend',
      'mvn',
      ['-B', '-q', 'spring-boot:run', '-Dspring-boot.run.profiles=e2e'],
      path.join(repoRoot, 'backend'),
      {
        APP_FIREBASE_PROJECT_ID: 'localgo-test-emulator',
        FIRESTORE_EMULATOR_HOST: process.env.FIRESTORE_EMULATOR_HOST || '127.0.0.1:8080',
        FIREBASE_AUTH_EMULATOR_HOST: process.env.FIREBASE_AUTH_EMULATOR_HOST || '127.0.0.1:9099',
        ADMIN_BOOTSTRAP_EMAIL: ADMIN_EMAIL,
        ADMIN_BOOTSTRAP_PASSWORD: ADMIN_PASSWORD,
      }
    );

    const frontendEnv = {
      VITE_USE_EMULATORS: 'true',
      VITE_API_BASE_URL: 'http://127.0.0.1:8081/',
      VITE_FIREBASE_PROJECT_ID: 'localgo-test-emulator',
    };

    console.log('[orchestrate] Starting customer-app (5173), provider-app (5174), admin-app (5175)...');
    spawnManaged('customer-app', 'npm', ['run', 'dev', '--', '--host', '127.0.0.1', '--port', '5173', '--strictPort'], path.join(repoRoot, 'customer-app'), frontendEnv);
    spawnManaged('provider-app', 'npm', ['run', 'dev', '--', '--host', '127.0.0.1', '--port', '5174', '--strictPort'], path.join(repoRoot, 'provider-app'), frontendEnv);
    spawnManaged('admin-app', 'npm', ['run', 'dev', '--', '--host', '127.0.0.1', '--port', '5175', '--strictPort'], path.join(repoRoot, 'admin-app'), frontendEnv);

    await Promise.all([
      waitForUrl('http://127.0.0.1:8081/actuator/health', 'backend', 180_000),
      waitForUrl('http://127.0.0.1:5173', 'customer-app', 90_000),
      waitForUrl('http://127.0.0.1:5174', 'provider-app', 90_000),
      waitForUrl('http://127.0.0.1:5175', 'admin-app', 90_000),
    ]);

    const pwArgs = ['playwright', 'test', ...process.argv.slice(2)];
    console.log(`[orchestrate] Running npx ${pwArgs.join(' ')}...`);
    const pwExit = await new Promise((resolve) => {
      const pw = spawn('npx', pwArgs, {
        cwd: __dirname,
        env: {
          ...process.env,
          ADMIN_BOOTSTRAP_EMAIL: ADMIN_EMAIL,
          ADMIN_BOOTSTRAP_PASSWORD: ADMIN_PASSWORD,
        },
        stdio: 'inherit',
        shell: process.platform === 'win32',
      });
      pw.on('exit', (code) => resolve(code ?? 1));
    });

    process.exitCode = pwExit;
  } finally {
    cleanup();
  }
}

main().catch((err) => {
  console.error('[orchestrate] Fatal error:', err);
  cleanup();
  process.exit(1);
});
