import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import admin from 'firebase-admin';

const __dirname = path.dirname(fileURLToPath(import.meta.url));

const SERVICES = [
  { id: 'electrician', name: 'Electrician', description: 'Wiring, switches, MCB & electrical repairs', category: 'Home Repair', icon: 'zap', defaultDurationMins: 60, active: true },
  { id: 'plumber', name: 'Plumber', description: 'Pipe leaks, taps, drainage & bathroom fittings', category: 'Home Repair', icon: 'droplet', defaultDurationMins: 60, active: true },
  { id: 'ac-repair', name: 'AC Repair & Service', description: 'AC servicing, gas refill & installation', category: 'Appliances', icon: 'wind', defaultDurationMins: 90, active: true },
  { id: 'carpenter', name: 'Carpenter', description: 'Furniture repair, doors, hinges & custom woodwork', category: 'Home Repair', icon: 'hammer', defaultDurationMins: 90, active: true },
  { id: 'cleaning', name: 'Home Cleaning', description: 'Deep cleaning for kitchen, bathroom & full home', category: 'Cleaning', icon: 'sparkles', defaultDurationMins: 120, active: true },
  { id: 'painter', name: 'Painter', description: 'Interior & exterior wall painting', category: 'Home Improvement', icon: 'paintbrush', defaultDurationMins: 180, active: true },
  { id: 'appliance-repair', name: 'Appliance Repair', description: 'Washing machine, fridge, microwave & RO service', category: 'Appliances', icon: 'wrench', defaultDurationMins: 60, active: true },
  { id: 'pest-control', name: 'Pest Control', description: 'Cockroach, termite & general pest treatment', category: 'Cleaning', icon: 'shield', defaultDurationMins: 90, active: true },
  { id: 'salon', name: 'Salon at Home', description: 'Haircut, grooming & beauty services at home', category: 'Personal Care', icon: 'scissors', defaultDurationMins: 60, active: true },
  { id: 'car-wash', name: 'Car Wash', description: 'Doorstep interior & exterior car cleaning', category: 'Automotive', icon: 'car', defaultDurationMins: 60, active: true },
];

export default async function globalSetup() {
  const reportsDir = path.join(__dirname, 'reports');
  fs.mkdirSync(reportsDir, { recursive: true });
  fs.writeFileSync(
    path.join(reportsDir, 'a11y.txt'),
    `LocalGo E2E Accessibility Audit (serious & critical @axe-core/playwright violations)\nGenerated: ${new Date().toISOString()}\n========================================================================\n\n`
  );

  for (const appName of ['customer-app', 'provider-app', 'admin-app']) {
    fs.mkdirSync(path.join(__dirname, 'screenshots', appName), { recursive: true });
  }

  process.env.FIRESTORE_EMULATOR_HOST = process.env.FIRESTORE_EMULATOR_HOST || '127.0.0.1:8080';
  process.env.FIREBASE_AUTH_EMULATOR_HOST = process.env.FIREBASE_AUTH_EMULATOR_HOST || '127.0.0.1:9099';

  const projectId = 'localgo-test-emulator';
  if (!admin.apps.length) {
    admin.initializeApp({ projectId });
  }
  const db = admin.firestore();
  const auth = admin.auth();

  // Seed deterministic master services catalog (no DataSeeder demo providers)
  const batch = db.batch();
  for (const svc of SERVICES) {
    batch.set(db.collection('services').doc(svc.id), svc, { merge: true });
  }
  await batch.commit();

  // Seed 1 Admin user from ADMIN_BOOTSTRAP_EMAIL / ADMIN_BOOTSTRAP_PASSWORD
  const adminEmail = process.env.ADMIN_BOOTSTRAP_EMAIL || 'admin@localgo.e2e.test';
  const adminPassword = process.env.ADMIN_BOOTSTRAP_PASSWORD || 'AdminPass@1234';

  let adminUid;
  try {
    const existing = await auth.getUserByEmail(adminEmail);
    adminUid = existing.uid;
  } catch {
    const created = await auth.createUser({
      email: adminEmail,
      password: adminPassword,
      displayName: 'E2E Admin',
      emailVerified: true,
    });
    adminUid = created.uid;
  }

  await db.collection('users').doc(adminUid).set({
    id: adminUid,
    uid: adminUid,
    name: 'E2E Admin',
    email: adminEmail.toLowerCase(),
    phone: '9999999999',
    role: 'ADMIN',
    active: true,
    emailVerified: true,
    createdAt: new Date(),
  }, { merge: true });

  console.log(`[global-setup] Seeded ${SERVICES.length} services and admin ${adminEmail} (${adminUid})`);
}
