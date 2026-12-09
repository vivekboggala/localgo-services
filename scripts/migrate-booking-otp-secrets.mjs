#!/usr/bin/env node
/**
 * Idempotent Firestore Migration: Move legacy inline `bookings/{id}.startOtp`
 * into the customer-only subcollection `bookings/{id}/secrets/otp` and delete
 * the plaintext `startOtp` field from the parent `bookings/{id}` document.
 *
 * SAFETY:
 *   - Runs in DRY-RUN mode by default. Pass `--apply --project=<id>` to write changes.
 *   - Supports `--limit=<n>` and `--after=<docId>` for resumable batches.
 *   - Never prints personal data.
 */

import { FieldValue, FieldPath } from 'firebase-admin/firestore';
import { parseMigrationArgs, initMigrationDb } from './migration-utils.mjs';

const BATCH_LIMIT = 400;

async function run() {
  const args = parseMigrationArgs();
  const APPLY = args.apply;
  console.log(`\n=== LocalGo Booking startOtp Secrets Migration (${APPLY ? 'APPLY MODE' : 'DRY-RUN MODE'}) ===\n`);

  const { db } = await initMigrationDb(args);

  let query = db.collection('bookings').orderBy(FieldPath.documentId());
  if (args.after) {
    query = query.startAfter(args.after);
  }
  if (args.limit) {
    query = query.limit(args.limit);
  }

  const bookingsSnap = await query.get();
  console.log(`Documents in query      : ${bookingsSnap.size}\n`);

  let totalScanned = 0;
  let alreadyClean = 0;
  let secretsWritten = 0;
  let inlineDeleted = 0;
  let skippedInvalid = 0;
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

  for (const doc of bookingsSnap.docs) {
    totalScanned += 1;
    lastDocId = doc.id;
    const data = doc.data() || {};
    const legacyOtp = data.startOtp;
    const customerId = data.customerId;

    if (legacyOtp === undefined || legacyOtp === null || String(legacyOtp).trim() === '') {
      if (Object.prototype.hasOwnProperty.call(data, 'startOtp')) {
        if (APPLY) {
          batch.update(doc.ref, { startOtp: FieldValue.delete() });
          batchOps += 1;
          await commitBatchIfNeeded();
        }
        inlineDeleted += 1;
      } else {
        alreadyClean += 1;
      }
      continue;
    }

    if (!customerId) {
      console.warn(`[SKIP] booking ${doc.id} has legacy startOtp but missing customerId.`);
      skippedInvalid += 1;
      continue;
    }

    const secretRef = doc.ref.collection('secrets').doc('otp');
    const secretSnap = await secretRef.get();
    const needsSecretWrite = !secretSnap.exists || !secretSnap.data()?.startOtp;

    if (APPLY) {
      if (needsSecretWrite) {
        batch.set(
          secretRef,
          {
            startOtp: String(legacyOtp),
            customerId: String(customerId),
            migratedAt: FieldValue.serverTimestamp(),
            updatedAt: FieldValue.serverTimestamp(),
          },
          { merge: true }
        );
        batchOps += 1;
      }

      batch.update(doc.ref, { startOtp: FieldValue.delete() });
      batchOps += 1;
      await commitBatchIfNeeded();
    }

    if (needsSecretWrite) secretsWritten += 1;
    inlineDeleted += 1;
    console.log(
      `[${APPLY ? 'MIGRATED' : 'WOULD MIGRATE'}] booking=${doc.id} secretWrite=${needsSecretWrite} inlineDelete=true`
    );
  }

  await commitBatchIfNeeded(true);

  console.log('\n=== Summary ===');
  console.log(`Scanned bookings            : ${totalScanned}`);
  console.log(`Already clean               : ${alreadyClean}`);
  console.log(`secrets/otp ${APPLY ? 'written' : 'to write'}        : ${secretsWritten}`);
  console.log(`Inline startOtp ${APPLY ? 'deleted' : 'to delete'}   : ${inlineDeleted}`);
  console.log(`Skipped (missing customerId): ${skippedInvalid}`);
  if (lastDocId) console.log(`Last processed cursor       : --after=${lastDocId}`);
  console.log(APPLY ? '\nMigration applied cleanly.' : '\nDry-run complete. Re-run with --apply --project=<id> to commit writes.');
}

run().catch((err) => {
  console.error('Migration failed:', err.message || err);
  process.exitCode = 1;
});
