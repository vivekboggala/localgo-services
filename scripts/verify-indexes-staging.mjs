import { createRequire } from 'node:module';

const require = createRequire(import.meta.url);
const admin = require('./node_modules/firebase-admin');

const DEFAULT_PROD_IDS = ['localgo-824dd'];

function getArgValue(name) {
  const prefix = `--${name}=`;
  const found = process.argv.find((a) => a.startsWith(prefix));
  return found ? found.slice(prefix.length).trim() : null;
}

const projectId = process.env.STAGING_PROJECT_ID || getArgValue('project');
if (!projectId) {
  console.error('ERROR: STAGING_PROJECT_ID environment variable (or --project=<id>) is required.');
  process.exit(1);
}

const prodIdsRaw = process.env.PROD_PROJECT_IDS || DEFAULT_PROD_IDS.join(',');
const prodIds = new Set(
  prodIdsRaw
    .split(',')
    .map((s) => s.trim())
    .filter(Boolean)
);

if (prodIds.has(projectId)) {
  console.error(`REFUSING TO RUN: "${projectId}" is in PROD_PROJECT_IDS (${[...prodIds].join(', ')}). Staging only!`);
  process.exit(1);
}

if (!admin.apps.length) {
  admin.initializeApp({ projectId });
}

const db = admin.firestore();

const QUERIES = [
  {
    name: 'users by email',
    run: () => db.collection('users').where('email', '==', 'probe@example.com').limit(1).get(),
  },
  {
    name: 'users by role ordered by __name__',
    run: () => db.collection('users').where('role', '==', 'CUSTOMER').orderBy('__name__').limit(1).get(),
  },
  {
    name: 'bookings by customerId ordered by createdAt DESC',
    run: () => db.collection('bookings').where('customerId', '==', 'probe-cust').orderBy('createdAt', 'desc').limit(1).get(),
  },
  {
    name: 'bookings by providerId ordered by createdAt DESC',
    run: () => db.collection('bookings').where('providerId', '==', 'probe-prov').orderBy('createdAt', 'desc').limit(1).get(),
  },
  {
    name: 'bookings by providerId + scheduledDate',
    run: () => db.collection('bookings').where('providerId', '==', 'probe-prov').where('scheduledDate', '==', '2026-12-31').limit(1).get(),
  },
  {
    name: 'bookings by status + expiresAt (stale REQUESTED expiry)',
    run: () => db.collection('bookings').where('status', '==', 'REQUESTED').where('expiresAt', '<', new Date()).limit(1).get(),
  },
  {
    name: 'bookings by customerId + status',
    run: () => db.collection('bookings').where('customerId', '==', 'probe-cust').where('status', '==', 'REQUESTED').limit(1).get(),
  },
  {
    name: 'bookings by status ordered by __name__',
    run: () => db.collection('bookings').where('status', '==', 'COMPLETED').orderBy('__name__').limit(1).get(),
  },
  {
    name: 'bookings ordered by createdAt DESC',
    run: () => db.collection('bookings').orderBy('createdAt', 'desc').limit(1).get(),
  },
  {
    name: 'bookings by scheduledDate >=',
    run: () => db.collection('bookings').where('scheduledDate', '>=', '2026-01-01').limit(1).get(),
  },
  {
    name: 'bookings by serviceId',
    run: () => db.collection('bookings').where('serviceId', '==', 'electrician').limit(1).get(),
  },
  {
    name: 'providers by verificationStatus + available',
    run: () => db.collection('providers').where('verificationStatus', '==', 'VERIFIED').where('available', '==', true).limit(1).get(),
  },
  {
    name: 'providers by geohash range',
    run: () => db.collection('providers').where('geohash', '>=', 'tdr1').where('geohash', '<=', 'tdr1\uf8ff').limit(1).get(),
  },
  {
    name: 'providers by userId',
    run: () => db.collection('providers').where('userId', '==', 'probe-user').limit(1).get(),
  },
  {
    name: 'reviews by providerId + hidden ordered by createdAt DESC',
    run: () => db.collection('reviews').where('providerId', '==', 'probe-prov').where('hidden', '==', false).orderBy('createdAt', 'desc').limit(1).get(),
  },
  {
    name: 'reviews by bookingId',
    run: () => db.collection('reviews').where('bookingId', '==', 'probe-booking').limit(1).get(),
  },
  {
    name: 'notifications by userId ordered by createdAt DESC',
    run: () => db.collection('notifications').where('userId', '==', 'probe-user').orderBy('createdAt', 'desc').limit(1).get(),
  },
  {
    name: 'notifications by userId + read',
    run: () => db.collection('notifications').where('userId', '==', 'probe-user').where('read', '==', false).limit(1).get(),
  },
  {
    name: 'favorites by customerId',
    run: () => db.collection('favorites').where('customerId', '==', 'probe-cust').limit(1).get(),
  },
];

async function main() {
  console.log(`Verifying Firestore indexes against STAGING project: ${projectId}`);
  let failed = 0;

  for (const q of QUERIES) {
    try {
      await q.run();
      console.log(`  [OK]   ${q.name}`);
    } catch (err) {
      failed++;
      const msg = String(err?.message || err);
      console.error(`  [FAIL] ${q.name}`);
      console.error(`         ${msg}`);
    }
  }

  console.log(`\nSummary: ${QUERIES.length - failed}/${QUERIES.length} queries succeeded.`);
  if (failed > 0) {
    console.error('One or more queries failed (check FAILED_PRECONDITION index links above).');
    process.exit(1);
  }
}

main().catch((err) => {
  console.error('Fatal error:', err);
  process.exit(1);
});
