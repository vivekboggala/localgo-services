import fs from 'node:fs';
import path from 'node:path';
import process from 'node:process';
import { initializeApp, cert, applicationDefault, getApps } from 'firebase-admin/app';
import { getFirestore } from 'firebase-admin/firestore';

export function parseMigrationArgs(argv = process.argv.slice(2)) {
  const apply = argv.includes('--apply');
  let projectArg = null;
  let limit = null;
  let after = null;

  for (const arg of argv) {
    if (arg === '--apply') continue;
    if (arg.startsWith('--project=')) {
      projectArg = arg.slice('--project='.length).trim();
    } else if (arg.startsWith('--limit=')) {
      const parsed = Number.parseInt(arg.slice('--limit='.length).trim(), 10);
      if (!Number.isFinite(parsed) || parsed <= 0) {
        throw new Error(`Invalid --limit value: ${arg}`);
      }
      limit = parsed;
    } else if (arg.startsWith('--after=')) {
      after = arg.slice('--after='.length).trim();
    } else if (arg.startsWith('--')) {
      console.warn(`[WARN] Unknown flag ignored: ${arg} (use --apply, --project=<id>, --limit=<n>, --after=<docId>)`);
    }
  }

  return { apply, projectArg, limit, after };
}

export function loadCredential() {
  const inlineJson = process.env.FIREBASE_CREDENTIALS_JSON;
  if (inlineJson && inlineJson.trim()) {
    return cert(JSON.parse(inlineJson));
  }

  const credPath =
    process.env.FIREBASE_CREDENTIALS_PATH ||
    process.env.GOOGLE_APPLICATION_CREDENTIALS ||
    process.env.APP_FIREBASE_CREDENTIAL_PATH;

  if (credPath && credPath.trim()) {
    const resolved = path.resolve(credPath);
    if (!fs.existsSync(resolved)) {
      throw new Error(`Firebase credentials file not found: ${resolved}`);
    }
    return cert(JSON.parse(fs.readFileSync(resolved, 'utf8')));
  }

  return applicationDefault();
}

export async function initMigrationDb({ apply, projectArg }) {
  const resolvedProjectId =
    projectArg ||
    process.env.APP_FIREBASE_PROJECT_ID ||
    process.env.GOOGLE_CLOUD_PROJECT ||
    process.env.GCLOUD_PROJECT ||
    undefined;

  if (apply && !projectArg) {
    throw new Error('SAFETY GUARD: --project=<id> is required when running with --apply.');
  }

  if (getApps().length === 0) {
    const emulatorHost = process.env.FIRESTORE_EMULATOR_HOST;
    if (emulatorHost && emulatorHost.trim()) {
      initializeApp({
        projectId: resolvedProjectId || 'localgo-test-emulator',
      });
    } else {
      initializeApp({
        credential: loadCredential(),
        projectId: resolvedProjectId,
      });
    }
  }

  const app = getApps()[0];
  const targetProject = app.options.projectId || resolvedProjectId || '(default)';

  if (apply && projectArg && targetProject !== projectArg) {
    throw new Error(`SAFETY GUARD: --project=${projectArg} does not match initialized project ${targetProject}.`);
  }

  console.log(`Target Firebase project : ${targetProject}`);
  console.log(`Emulator mode           : ${process.env.FIRESTORE_EMULATOR_HOST ? process.env.FIRESTORE_EMULATOR_HOST : 'OFF (live)'}`);

  if (apply) {
    console.log(`\n[WARNING] --apply enabled for project '${targetProject}'. Starting in 5 seconds (Ctrl+C to abort)...`);
    await new Promise((resolve) => setTimeout(resolve, 5000));
  }

  return { db: getFirestore(), targetProject };
}
