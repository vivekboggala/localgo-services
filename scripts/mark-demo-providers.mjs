#!/usr/bin/env node
/**
 * Idempotent Firestore Migration: Deterministically mark the 22 seeded demo
 * providers (from DataSeeder.java) with `isDemo: true`, and report counts of
 * any bookings that reference them (without printing personal data).
 *
 * SAFETY:
 *   - Runs in DRY-RUN mode by default. Pass `--apply --project=<id>` to write changes.
 *   - Supports `--limit=<n>` and `--after=<docId>` for resumable batches.
 *   - Never prints personal data.
 */

import { FieldPath } from 'firebase-admin/firestore';
import { parseMigrationArgs, initMigrationDb } from './migration-utils.mjs';

const BATCH_LIMIT = 400;

// Exact deterministic list of seeded provider IDs from DataSeeder.java
export const SEEDED_DEMO_PROVIDER_IDS = new Set([
  'demo-prov-blr-elec-1',
  'demo-prov-blr-elec-2',
  'demo-prov-blr-ac-1',
  'demo-prov-blr-plumb-1',
  'demo-prov-blr-clean-1',
  'demo-prov-blr-tech-1',
  'demo-prov-blr-app-1',
  'demo-prov-blr-auto-1',
  'demo-prov-hyd-1',
  'demo-prov-hyd-2',
  'demo-prov-chn-1',
  'demo-prov-mpl-1',
  'demo-prov-mpl-2',
  'demo-prov-mpl-3',
  'demo-prov-mpl-4',
  'demo-prov-mpl-5',
  'demo-prov-plmnr-1',
  'demo-prov-plmnr-2',
  'demo-prov-plmnr-3',
  'demo-prov-plmnr-4',
  'demo-prov-bom-1',
  'demo-prov-del-1',
]);

async function run() {
  const args = parseMigrationArgs();
  const APPLY = args.apply;
  console.log(`\n=== LocalGo Mark Demo Providers Migration (${APPLY ? 'APPLY MODE' : 'DRY-RUN MODE'}) ===\n`);

  const { db } = await initMigrationDb(args);

  let query = db.collection('providers').orderBy(FieldPath.documentId());
  if (args.after) {
    query = query.startAfter(args.after);
  }
  if (args.limit) {
    query = query.limit(args.limit);
  }

  const providersSnap = await query.get();
  console.log(`Documents in query      : ${providersSnap.size}\n`);

  let totalScanned = 0;
  let demoMatched = 0;
  let alreadyMarked = 0;
  let toMark = 0;
  let totalReferencingBookings = 0;
  let lastDocId = null;

  let batch = db.batch();
  let batchOps = 0;

  const commitBatchIfNeeded = async (force = false) => {
    if (!APPLY || batchOps === 0) return;
    if (force || batchOps >= BATCH_LIMIT) {
      await batch.commit();
      batch = db.batch();
      batchOps = 0;
    }
  };

  for (const doc of providersSnap.docs) {
    totalScanned += 1;
    lastDocId = doc.id;
    if (!SEEDED_DEMO_PROVIDER_IDS.has(doc.id)) {
      continue;
    }
    demoMatched += 1;
    const data = doc.data() || {};

    const bookingsSnap = await db.collection('bookings').where('providerId', '==', doc.id).get();
    const bookingCount = bookingsSnap.size;
    totalReferencingBookings += bookingCount;

    if (data.isDemo === true) {
      alreadyMarked += 1;
      console.log(`[ALREADY MARKED] provider=${doc.id} referencingBookings=${bookingCount}`);
      continue;
    }

    if (APPLY) {
      batch.update(doc.ref, { isDemo: true });
      batchOps += 1;
      await commitBatchIfNeeded();
    }

    toMark += 1;
    console.log(`[${APPLY ? 'MARKED' : 'WOULD MARK'}] provider=${doc.id} isDemo=true referencingBookings=${bookingCount}`);
  }

  await commitBatchIfNeeded(true);

  console.log('\n=== Summary ===');
  console.log(`Scanned providers            : ${totalScanned}`);
  console.log(`Seeded demo providers matched: ${demoMatched}`);
  console.log(`Already isDemo=true          : ${alreadyMarked}`);
  console.log(`Providers ${APPLY ? 'marked' : 'to mark'}          : ${toMark}`);
  console.log(`Referencing bookings (total) : ${totalReferencingBookings}`);
  if (lastDocId) console.log(`Last processed cursor        : --after=${lastDocId}`);
  console.log(APPLY ? '\nMigration applied cleanly.' : '\nDry-run complete. Re-run with --apply --project=<id> to commit writes.');
}

run().catch((err) => {
  console.error('Migration failed:', err.message || err);
  process.exitCode = 1;
});
