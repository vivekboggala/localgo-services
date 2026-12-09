#!/usr/bin/env node
/**
 * Idempotent Firestore Migration: Copy PII & exact location fields
 * (`email`, `phone`, `address`, `upiId`, exact `latitude`/`longitude`/`geohash`)
 * from public `providers/{id}` into `provider_private/{id}`, null sensitive fields
 * on `providers/{id}`, and round public coordinates (~500m) + coarse geohash (len 6).
 *
 * SAFETY:
 *   - Runs in DRY-RUN mode by default. Pass `--apply --project=<id>` to write changes.
 *   - Supports `--limit=<n>` and `--after=<docId>` for resumable batches.
 *   - Never prints personal data.
 */

import { FieldValue, FieldPath } from 'firebase-admin/firestore';
import { parseMigrationArgs, initMigrationDb } from './migration-utils.mjs';

const BATCH_LIMIT = 400;

function hasNonEmptyValue(val) {
  if (val === undefined || val === null) return false;
  if (typeof val === 'string') return val.trim().length > 0;
  return true;
}

function roundApproxCoord(coord) {
  if (typeof coord !== 'number' || !Number.isFinite(coord)) return null;
  return Math.round(coord * 200.0) / 200.0;
}

async function run() {
  const args = parseMigrationArgs();
  const APPLY = args.apply;
  console.log(`\n=== LocalGo Provider Private Fields Migration (${APPLY ? 'APPLY MODE' : 'DRY-RUN MODE'}) ===\n`);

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
  let alreadyClean = 0;
  let privateWritten = 0;
  let publicCleaned = 0;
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
    const data = doc.data() || {};

    const hasEmailKey = Object.prototype.hasOwnProperty.call(data, 'email') && data.email !== null;
    const hasPhoneKey = Object.prototype.hasOwnProperty.call(data, 'phone') && data.phone !== null;
    const hasAddressKey = Object.prototype.hasOwnProperty.call(data, 'address') && data.address !== null;
    const hasUpiKey = Object.prototype.hasOwnProperty.call(data, 'upiId') && data.upiId !== null;
    const hasLongGeohash = typeof data.geohash === 'string' && data.geohash.length > 6;
    const hasExactLat = typeof data.latitude === 'number' && data.latitude !== roundApproxCoord(data.latitude);
    const hasExactLng = typeof data.longitude === 'number' && data.longitude !== roundApproxCoord(data.longitude);

    if (!hasEmailKey && !hasPhoneKey && !hasAddressKey && !hasUpiKey && !hasLongGeohash && !hasExactLat && !hasExactLng) {
      alreadyClean += 1;
      continue;
    }

    const privateRef = db.collection('provider_private').doc(doc.id);
    const privateSnap = await privateRef.get();
    const privateData = privateSnap.exists ? privateSnap.data() || {} : {};

    const privatePatch = {};
    if (hasNonEmptyValue(data.email) && !hasNonEmptyValue(privateData.email)) {
      privatePatch.email = String(data.email).trim();
    }
    if (hasNonEmptyValue(data.phone) && !hasNonEmptyValue(privateData.phone)) {
      privatePatch.phone = String(data.phone).trim();
    }
    if (hasNonEmptyValue(data.address) && !hasNonEmptyValue(privateData.address)) {
      privatePatch.address = String(data.address).trim();
    }
    if (hasNonEmptyValue(data.upiId) && !hasNonEmptyValue(privateData.upiId)) {
      privatePatch.upiId = String(data.upiId).trim();
    }
    if (typeof data.latitude === 'number' && privateData.latitude == null) {
      privatePatch.latitude = data.latitude;
    }
    if (typeof data.longitude === 'number' && privateData.longitude == null) {
      privatePatch.longitude = data.longitude;
    }
    if (hasLongGeohash && !hasNonEmptyValue(privateData.geohash)) {
      privatePatch.geohash = data.geohash;
    }

    const needsPrivateWrite = Object.keys(privatePatch).length > 0;

    if (APPLY) {
      if (needsPrivateWrite) {
        batch.set(
          privateRef,
          {
            id: doc.id,
            ...privatePatch,
            migratedAt: FieldValue.serverTimestamp(),
            updatedAt: FieldValue.serverTimestamp(),
          },
          { merge: true }
        );
        batchOps += 1;
      }

      const publicPatch = {};
      if (hasEmailKey) publicPatch.email = null;
      if (hasPhoneKey) publicPatch.phone = null;
      if (hasAddressKey) publicPatch.address = null;
      if (hasUpiKey) publicPatch.upiId = null;
      if (hasLongGeohash) publicPatch.geohash = data.geohash.slice(0, 6);
      if (hasExactLat) publicPatch.latitude = roundApproxCoord(data.latitude);
      if (hasExactLng) publicPatch.longitude = roundApproxCoord(data.longitude);

      batch.update(doc.ref, publicPatch);
      batchOps += 1;
      await commitBatchIfNeeded();
    }

    if (needsPrivateWrite) privateWritten += 1;
    publicCleaned += 1;
    console.log(
      `[${APPLY ? 'MIGRATED' : 'WOULD MIGRATE'}] provider=${doc.id} privateWrite=${needsPrivateWrite}`
    );
  }

  await commitBatchIfNeeded(true);

  console.log('\n=== Summary ===');
  console.log(`Scanned providers            : ${totalScanned}`);
  console.log(`Already clean                : ${alreadyClean}`);
  console.log(`provider_private ${APPLY ? 'written' : 'to write'}   : ${privateWritten}`);
  console.log(`Public docs ${APPLY ? 'cleaned' : 'to clean'}     : ${publicCleaned}`);
  if (lastDocId) console.log(`Last processed cursor        : --after=${lastDocId}`);
  console.log(APPLY ? '\nMigration applied cleanly.' : '\nDry-run complete. Re-run with --apply --project=<id> to commit writes.');
}

run().catch((err) => {
  console.error('Migration failed:', err.message || err);
  process.exitCode = 1;
});
