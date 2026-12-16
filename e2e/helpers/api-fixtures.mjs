import { initializeApp, deleteApp } from 'firebase/app';
import { getAuth, connectAuthEmulator, signInWithEmailAndPassword, createUserWithEmailAndPassword } from 'firebase/auth';
import admin from 'firebase-admin';
import { BACKEND_URL, fetchOtpFromE2e, resetRateLimits, uniqueEmail } from './e2e-utils.mjs';

function getAdminApp() {
  process.env.FIRESTORE_EMULATOR_HOST = process.env.FIRESTORE_EMULATOR_HOST || '127.0.0.1:8080';
  process.env.FIREBASE_AUTH_EMULATOR_HOST = process.env.FIREBASE_AUTH_EMULATOR_HOST || '127.0.0.1:9099';
  if (!admin.apps.length) {
    admin.initializeApp({ projectId: 'localgo-test-emulator' });
  }
  return admin.app();
}

export async function signInAndGetToken(email, password) {
  const app = initializeApp({ apiKey: 'fake-e2e-key', projectId: 'localgo-test-emulator' }, `tok-${Date.now()}-${Math.random()}`);
  const fbAuth = getAuth(app);
  connectAuthEmulator(fbAuth, 'http://127.0.0.1:9099', { disableWarnings: true });
  try {
    const cred = await signInWithEmailAndPassword(fbAuth, email, password);
    return { token: await cred.user.getIdToken(), uid: cred.user.uid };
  } finally {
    await deleteApp(app);
  }
}

export async function createOrphanAuthUser(email, password) {
  const app = initializeApp({ apiKey: 'fake-e2e-key', projectId: 'localgo-test-emulator' }, `orphan-${Date.now()}-${Math.random()}`);
  const fbAuth = getAuth(app);
  connectAuthEmulator(fbAuth, 'http://127.0.0.1:9099', { disableWarnings: true });
  try {
    const cred = await createUserWithEmailAndPassword(fbAuth, email, password);
    return { token: await cred.user.getIdToken(), uid: cred.user.uid };
  } finally {
    await deleteApp(app);
  }
}

export async function registerCustomerViaApi(name = 'E2E Customer') {
  await resetRateLimits();
  const email = uniqueEmail('cust_api');
  const password = 'CustPassword@123';
  const sendRes = await fetch(`${BACKEND_URL}/api/auth/send-otp`, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ email, purpose: 'EMAIL_VERIFICATION' }),
  });
  if (!sendRes.ok) throw new Error(`send-otp failed: ${sendRes.status}`);
  const otp = await fetchOtpFromE2e(email);

  const verRes = await fetch(`${BACKEND_URL}/api/auth/verify-email`, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ email, otp, purpose: 'EMAIL_VERIFICATION' }),
  });
  const verJson = await verRes.json();
  if (!verRes.ok || !verJson?.data?.verificationToken) {
    throw new Error(`verify-email failed: ${verRes.status} ${JSON.stringify(verJson)}`);
  }
  const verificationToken = verJson.data.verificationToken;

  const regRes = await fetch(`${BACKEND_URL}/api/auth/register`, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({
      name,
      email,
      password,
      phone: '9800000001',
      otpVerificationToken: verificationToken,
    }),
  });
  if (!regRes.ok) throw new Error(`register customer failed: ${regRes.status} ${await regRes.text()}`);
  const { token, uid } = await signInAndGetToken(email, password);
  return { email, password, token, uid, name };
}

export async function registerApprovedProviderViaApi({ name = 'E2E Provider', lat = 12.9716, lng = 77.5946, online = true } = {}) {
  await resetRateLimits();
  const email = uniqueEmail('prov_api');
  const password = 'ProvPassword@123';
  const sendRes = await fetch(`${BACKEND_URL}/api/auth/send-otp`, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ email, purpose: 'EMAIL_VERIFICATION' }),
  });
  if (!sendRes.ok) throw new Error(`send-otp failed: ${sendRes.status}`);
  const otp = await fetchOtpFromE2e(email);

  const verRes = await fetch(`${BACKEND_URL}/api/auth/verify-email`, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ email, otp, purpose: 'EMAIL_VERIFICATION' }),
  });
  const verJson = await verRes.json();
  if (!verRes.ok || !verJson?.data?.verificationToken) {
    throw new Error(`verify-email failed: ${verRes.status} ${JSON.stringify(verJson)}`);
  }
  const verificationToken = verJson.data.verificationToken;

  const regRes = await fetch(`${BACKEND_URL}/api/auth/register/provider`, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({
      name,
      email,
      password,
      phone: '9800000002',
      otpVerificationToken: verificationToken,
      primaryServiceId: 'electrician',
      serviceIds: ['electrician'],
      description: 'Certified E2E electrician',
      experienceYears: 5,
      startingPrice: 499,
      serviceArea: 'Indiranagar, Bengaluru',
      address: '10th Main, Indiranagar',
      city: 'Bengaluru',
      state: 'Karnataka',
      country: 'India',
      postalCode: '560038',
      latitude: lat,
      longitude: lng,
      serviceRadiusKm: 15,
    }),
  });
  if (!regRes.ok) throw new Error(`register provider failed: ${regRes.status} ${await regRes.text()}`);
  const { token, uid } = await signInAndGetToken(email, password);

  // Approve via Admin SDK (AuthService stores providers/{uid})
  const app = getAdminApp();
  const db = app.firestore();
  const actualProviderId = uid;
  await db.collection('providers').doc(actualProviderId).update({
    verificationStatus: 'VERIFIED',
    available: online,
    manualOffline: !online,
    upiId: 'e2eprov@okicici',
  });
  await db.collection('provider_private').doc(actualProviderId).set({
    upiId: 'e2eprov@okicici',
  }, { merge: true });
  if (online) {
    await db.collection('provider_presence').doc(actualProviderId).set({
      available: true,
      manualOffline: false,
      lastActiveAt: Date.now(),
    });
  }

  return { email, password, token, uid, providerId: actualProviderId, name };
}

export async function apiJson(path, { method = 'GET', token, body } = {}) {
  const headers = { 'Content-Type': 'application/json' };
  if (token) headers.Authorization = `Bearer ${token}`;
  const res = await fetch(`${BACKEND_URL}${path}`, {
    method,
    headers,
    body: body !== undefined ? JSON.stringify(body) : undefined,
  });
  const text = await res.text();
  let json = null;
  try { json = JSON.parse(text); } catch { /* ignore */ }
  return { status: res.status, ok: res.ok, json, text };
}
