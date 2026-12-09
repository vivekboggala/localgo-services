import { execFileSync } from 'node:child_process';
import { initMigrationDb } from './migration-utils.mjs';

async function main() {
  const { db } = await initMigrationDb({ apply: false });
  await db.collection('bookings').doc('b_legacy').set({
    customerId: 'c1',
    providerId: 'p1',
    customerPhone: '+910000000000',
    address: '123 Old St, Indiranagar, Bengaluru',
    latitude: 12.9716,
    longitude: 77.5946,
    startOtp: '4829',
  });
  await db.collection('bookings').doc('b_clean').set({
    customerId: 'c1',
    providerId: 'p1',
    areaLabel: 'Bengaluru',
  });
  await db.collection('providers').doc('p_legacy').set({
    name: 'Legacy Pro',
    email: 'legacy@example.com',
    phone: '+919999999999',
    address: '45 Exact Rd',
    upiId: 'pro@ybl',
    latitude: 12.9716,
    longitude: 77.5946,
    geohash: 'tdr1y1234567',
  });
  await db.collection('providers').doc('p_clean').set({
    name: 'Clean Pro',
    email: null,
    phone: null,
    address: null,
    upiId: null,
    latitude: 12.97,
    longitude: 77.595,
    geohash: 'tdr1y1',
  });

  await db.collection('providers').doc('demo-prov-blr-elec-1').set({
    name: 'Demo Pro Seeded',
    email: null,
    phone: null,
    address: null,
    upiId: null,
    latitude: 12.97,
    longitude: 77.595,
    geohash: 'tdr1y1',
  });
  await db.collection('bookings').doc('b_demo_ref').set({
    customerId: 'c1',
    providerId: 'demo-prov-blr-elec-1',
    areaLabel: 'Bengaluru',
  });

  const scripts = [
    'migrate-booking-otp-secrets.mjs',
    'migrate-provider-private-fields.mjs',
    'migrate-booking-contact-private.mjs',
    'mark-demo-providers.mjs',
  ];

  for (const script of scripts) {
    const out = execFileSync(process.execPath, [script, '--limit=10'], {
      cwd: new URL('.', import.meta.url),
      encoding: 'utf8',
    });
    console.log(out);
  }
}

main().catch((err) => {
  console.error(err);
  process.exitCode = 1;
});
