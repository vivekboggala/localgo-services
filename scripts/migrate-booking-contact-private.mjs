#!/usr/bin/env node
/**
 * Idempotent Firestore Migration: Move `customerPhone`, exact `address`,
 * `latitude`, and `longitude` from `bookings/{id}` into `bookings/{id}/private/contact`,
 * keeping only coarse `areaLabel` and `approximateDistanceKm` on the main doc.
 *
 * SAFETY:
 *   - Runs in DRY-RUN mode by default. Pass `--apply --project=<id>` to write changes.
 *   - Supports `--limit=<n>` and `--after=<docId>` for resumable batches.
 *   - Never prints personal data (phone numbers, addresses, coordinates).
 */

import { FieldValue, FieldPath } from 'firebase-admin/firestore';
import { parseMigrationArgs, initMigrationDb } from './migration-utils.mjs';

const BATCH_LIMIT = 400;

function hasNonEmptyValue(val) {
  if (val === undefined || val === null) return false;
  if (typeof val === 'string') return val.trim().length > 0;
  return true;
}

function buildCoarseAreaLabel(data) {
  if (hasNonEmptyValue(data.areaLabel)) return String(data.areaLabel).trim();
  if (hasNonEmptyValue(data.city)) {
    return hasNonEmptyValue(data.state)
      ? `${String(data.city).trim()}, ${String(data.state).trim()}`
      : String(data.city).trim();
  }
  if (hasNonEmptyValue(data.address)) {
    const parts = String(data.address).split(',').map((s) => s.trim()).filter(Boolean);
    if (parts.length >= 2) {
      return `${parts[parts.length - 2]}, ${parts[parts.length - 1]}`;
    }
  }
  return 'Nearby service area';
}

function roundApproxCoord(coord) {
  if (typeof coord !== 'number' || !Number.isFinite(coord)) return null;
  return Math.round(coord * 200.0) / 200.0;
}

async function run() {
  const args = parseMigrationArgs();
  const APPLY = args.apply;
  console.log(`\n=== LocalGo Booking Private Contact Migration (${APPLY ? 'APPLY MODE' : 'DRY-RUN MODE'}) ===\n`);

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
  let privateWritten = 0;
  let publicMasked = 0;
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

    const hasPhone = hasNonEmptyValue(data.customerPhone);
    const hasAddress = hasNonEmptyValue(data.address);

    if (!hasPhone && !hasAddress) {
      alreadyClean += 1;
      continue;
    }

    const contactRef = doc.ref.collection('private').doc('contact');
    const contactSnap = await contactRef.get();
    const existingContact = contactSnap.exists ? contactSnap.data() || {} : {};

    const contactPatch = {};
    if (data.customerId) contactPatch.customerId = String(data.customerId);
    if (data.providerId) contactPatch.providerId = String(data.providerId);
    if (hasPhone && !hasNonEmptyValue(existingContact.customerPhone)) {
      contactPatch.customerPhone = String(data.customerPhone).trim();
    }
    if (hasAddress && !hasNonEmptyValue(existingContact.address)) {
      contactPatch.address = String(data.address).trim();
    }
    if (typeof data.latitude === 'number' && existingContact.latitude == null) {
      contactPatch.latitude = data.latitude;
    }
    if (typeof data.longitude === 'number' && existingContact.longitude == null) {
      contactPatch.longitude = data.longitude;
    }

    const needsPrivateWrite = Object.keys(contactPatch).length > 0;
    const areaLabel = buildCoarseAreaLabel(data);

    if (APPLY) {
      if (needsPrivateWrite) {
        batch.set(
          contactRef,
          {
            ...contactPatch,
            migratedAt: FieldValue.serverTimestamp(),
            updatedAt: FieldValue.serverTimestamp(),
          },
          { merge: true }
        );
        batchOps += 1;
      }

      const mainPatch = {
        customerPhone: null,
        address: null,
        areaLabel,
      };
      if (typeof data.latitude === 'number') mainPatch.latitude = roundApproxCoord(data.latitude);
      if (typeof data.longitude === 'number') mainPatch.longitude = roundApproxCoord(data.longitude);

      batch.update(doc.ref, mainPatch);
      batchOps += 1;
      await commitBatchIfNeeded();
    }

    if (needsPrivateWrite) privateWritten += 1;
    publicMasked += 1;
    console.log(
      `[${APPLY ? 'MIGRATED' : 'WOULD MIGRATE'}] booking=${doc.id} hasPhone=${hasPhone} hasAddress=${hasAddress}`
    );
  }

  await commitBatchIfNeeded(true);

  console.log('\n=== Summary ===');
  console.log(`Scanned bookings            : ${totalScanned}`);
  console.log(`Already clean               : ${alreadyClean}`);
  console.log(`private/contact ${APPLY ? 'written' : 'to write'}    : ${privateWritten}`);
  console.log(`Main docs ${APPLY ? 'masked' : 'to mask'}         : ${publicMasked}`);
  if (lastDocId) console.log(`Last processed cursor       : --after=${lastDocId}`);
  console.log(APPLY ? '\nMigration applied cleanly.' : '\nDry-run complete. Re-run with --apply --project=<id> to commit writes.');
}

run().catch((err) => {
  console.error('Migration failed:', err.message || err);
  process.exitCode = 1;
});
