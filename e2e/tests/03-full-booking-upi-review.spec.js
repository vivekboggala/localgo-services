import { test, expect } from '@playwright/test';
import { initializeApp, deleteApp } from 'firebase/app';
import { getAuth, connectAuthEmulator, signInWithEmailAndPassword } from 'firebase/auth';
import { getFirestore, connectFirestoreEmulator, doc, getDoc } from 'firebase/firestore';
import {
  ADMIN_EMAIL,
  ADMIN_PASSWORD,
  ADMIN_URL,
  BACKEND_URL,
  CUSTOMER_URL,
  PROVIDER_URL,
  attachErrorListeners,
  captureVisualAndA11y,
  fetchOtpFromE2e,
  resetRateLimits,
  tomorrowDateStr,
  uniqueEmail,
} from '../helpers/e2e-utils.mjs';

async function createApprovedOnlineProvider(browser) {
  const email = uniqueEmail('prov_flow');
  const password = 'ProvPassword@123';
  const businessName = `VoltFix_${Date.now().toString().slice(-4)}`;

  const ctx = await browser.newContext({
    geolocation: { latitude: 12.9716, longitude: 77.5946 },
    permissions: ['geolocation'],
  });
  const page = await ctx.newPage();
  const guard = attachErrorListeners(page);

  await page.goto(`${PROVIDER_URL}/signup`, { waitUntil: 'domcontentloaded' });
  await page.getByPlaceholder('e.g. Rajesh Electric Works').fill(businessName);
  await page.getByPlaceholder('partner@example.com').fill(email);
  await page.getByPlaceholder('9876543210').fill('9876511111');
  await page.getByPlaceholder('Min 6 characters').fill(password);
  await page.getByPlaceholder('Re-enter password').fill(password);
  await page.getByRole('button', { name: /Next: Service Details/i }).click();
  await page.getByText('Electrician').first().click();
  await page.getByPlaceholder('Describe your certifications, tools, and specialties...').fill('Master electrician for full E2E flow.');
  await page.getByRole('button', { name: /Next: Location/i }).click();
  await page.getByPlaceholder('e.g. Indiranagar / Madanapalle Town').fill('MG Road, Bengaluru');
  await page.getByPlaceholder('Shop / Street / Landmark').fill('42 Church Street');
  await page.getByPlaceholder('City').fill('Bengaluru');
  await page.getByPlaceholder('PIN code').fill('560001');
  await page.getByRole('button', { name: /Verify & Submit/i }).click();
  await page.waitForURL(/\/verify-email/, { timeout: 20_000 });

  const otp = await fetchOtpFromE2e(email);
  const otpInputs = page.locator('input[inputmode="numeric"]');
  for (let i = 0; i < 6; i++) {
    await otpInputs.nth(i).fill(otp[i]);
  }
  await page.getByRole('button', { name: /Go to Partner Dashboard/i }).click({ timeout: 25_000 });
  await page.waitForURL(/\/dashboard/, { timeout: 15_000 });

  // Admin approves
  const adminCtx = await browser.newContext();
  const adminPage = await adminCtx.newPage();
  await adminPage.goto(`${ADMIN_URL}/login`, { waitUntil: 'domcontentloaded' });
  await adminPage.locator('input[type="email"]').fill(ADMIN_EMAIL);
  await adminPage.locator('input[type="password"]').fill(ADMIN_PASSWORD);
  await adminPage.getByRole('button', { name: /Sign In|Login|Log In/i }).click();
  await adminPage.waitForURL(/\/dashboard/, { timeout: 20_000 });
  await adminPage.goto(`${ADMIN_URL}/providers`, { waitUntil: 'domcontentloaded' });
  await adminPage.getByPlaceholder('Search name, email, phone, service...').fill(businessName);
  await adminPage.getByRole('button', { name: /^Approve$/i }).first().click();
  await expect(adminPage.getByText(/VERIFIED/i).first()).toBeVisible({ timeout: 15_000 });
  await adminCtx.close();

  await page.reload({ waitUntil: 'domcontentloaded' });
  await expect(page.getByText(/Verified Partner/i).first()).toBeVisible({ timeout: 15_000 });
  await expect(async () => {
    if (await page.getByText(/Duty Offline/i).first().isVisible().catch(() => false)) {
      await page.getByRole('button', { name: /Go Online/i }).first().click({ timeout: 2_000 }).catch(() => {});
    }
    await expect(page.getByText(/Keep this tab open/i)).toBeVisible({ timeout: 3_000 });
  }).toPass({ timeout: 20_000 });
  // Ensure UPI ID is set in provider profile for UPI payment flow
  await page.goto(`${PROVIDER_URL}/profile`, { waitUntil: 'domcontentloaded' });
  const upiInput = page.locator('input[placeholder*="upi" i], input[name="upiId"]').first();
  if (await upiInput.isVisible().catch(() => false)) {
    await upiInput.fill('voltfix@okicici');
    const saveBtn = page.getByRole('button', { name: /Save/i }).first();
    if (await saveBtn.isVisible().catch(() => false)) {
      await saveBtn.click();
    }
  }
  await page.goto(`${PROVIDER_URL}/dashboard`, { waitUntil: 'domcontentloaded' });

  return { ctx, page, guard, email, password, businessName };
}

test.describe('Full Booking Journey + Privacy + OTP + UPI + Review + Admin Moderation', () => {
  test('end-to-end booking lifecycle with Firestore security assertions', async ({ browser }) => {
    test.setTimeout(240_000);
    await resetRateLimits();
    const prov = await createApprovedOnlineProvider(browser);

    const custEmail = uniqueEmail('cust_flow');
    const custPass = 'CustPassword@123';
    const custPhone = '9812345678';
    const exactAddress = 'Flat 404, Emerald Residency, 100ft Road';

    const custCtx = await browser.newContext({
      geolocation: { latitude: 12.9716, longitude: 77.5946 },
      permissions: ['geolocation'],
    });
    const custPage = await custCtx.newPage();
    const custGuard = attachErrorListeners(custPage);

    // Customer signup
    await custPage.goto(`${CUSTOMER_URL}/signup`, { waitUntil: 'domcontentloaded' });
    await custPage.getByPlaceholder('e.g. Rahul Sharma').fill('Priya Customer');
    await custPage.getByPlaceholder('rahul@example.com').fill(custEmail);
    await custPage.getByPlaceholder('9876543210').fill(custPhone);
    await custPage.getByPlaceholder('Minimum 6 characters').fill(custPass);
    await custPage.getByPlaceholder('Re-enter password').fill(custPass);
    await custPage.getByRole('button', { name: /Continue & Verify Email/i }).click();
    await custPage.waitForURL(/\/verify-email/, { timeout: 20_000 });
    const custOtp = await fetchOtpFromE2e(custEmail);
    const otpInputs = custPage.locator('input[inputmode="numeric"]');
    for (let i = 0; i < 6; i++) {
      await otpInputs.nth(i).fill(custOtp[i]);
    }
    await custPage.waitForURL(/\/dashboard/, { timeout: 25_000 });

    // Refresh provider presence heartbeat right before customer discovers nearby providers
    await prov.page.goto(`${PROVIDER_URL}/dashboard`, { waitUntil: 'domcontentloaded' });
    await expect(prov.page.getByText(/Verified Partner/i).first()).toBeVisible({ timeout: 15_000 });
    await expect(async () => {
      if (await prov.page.getByText(/Duty Offline/i).first().isVisible().catch(() => false)) {
        await prov.page.getByRole('button', { name: /Go Online/i }).first().click({ timeout: 2_000 }).catch(() => {});
      }
      await expect(prov.page.getByText(/Keep this tab open/i)).toBeVisible({ timeout: 3_000 });
    }).toPass({ timeout: 20_000 });

    // Customer discovers provider on /providers/nearby
    await custPage.goto(`${CUSTOMER_URL}/providers/nearby`, { waitUntil: 'domcontentloaded' });
    await expect(custPage.getByText(prov.businessName).first()).toBeVisible({ timeout: 20_000 });
    await captureVisualAndA11y(custPage, 'customer-app', 'nearby-providers');

    await custPage.getByText(prov.businessName).first().click();
    await custPage.waitForURL(/\/providers\//, { timeout: 15_000 });
    await captureVisualAndA11y(custPage, 'customer-app', 'provider-detail');

    await custPage.getByRole('button', { name: /Book now/i }).first().click();
    await custPage.waitForURL(/\/book\//, { timeout: 15_000 });

    // Step 1: Service & Problem Description
    const descField = custPage.locator('textarea').first();
    await expect(descField).toBeVisible({ timeout: 15_000 });
    await descField.fill('Install ceiling fan and check MCB');
    await custPage.getByRole('button', { name: /^Continue$/i }).first().click();

    // Step 2: Date & Time (pick tomorrow date chip so all slots are enabled)
    await expect(custPage.getByRole('heading', { name: /Pick a date/i })).toBeVisible({ timeout: 10_000 });
    await custPage.locator('button:has(span.font-display)').nth(1).click();
    await custPage.locator('button:not([disabled]):has-text("AM"), button:not([disabled]):has-text("PM")').first().click();
    await custPage.getByRole('button', { name: /^Continue$/i }).first().click();

    // Step 3: Doorstep Address & Confirm
    await custPage.getByPlaceholder('Flat/Door No, Building, Street, Landmark...').fill(exactAddress);
    await captureVisualAndA11y(custPage, 'customer-app', 'booking-flow');

    // Keep provider presence fresh after multi-viewport screenshot captures without resetting state
    await prov.page.evaluate(() => document.dispatchEvent(new Event('visibilitychange')));
    await prov.page.waitForTimeout(500);

    const [bookRes] = await Promise.all([
      custPage.waitForResponse((r) => r.url().endsWith('/api/bookings') && r.request().method() === 'POST'),
      custPage.getByRole('button', { name: /Confirm Booking/i }).first().click(),
    ]);
    expect(bookRes.status(), await bookRes.text()).toBe(200);
    await custPage.getByRole('button', { name: /Track booking/i }).click({ timeout: 20_000 });
    await custPage.waitForURL(/\/bookings\//, { timeout: 20_000 });

    const bookingId = custPage.url().split('/bookings/')[1]?.split('?')[0];
    expect(bookingId).toBeTruthy();

    // SECURITY CHECK 1: Before acceptance (REQUESTED), provider UI shows NO phone or exact address,
    // AND direct Firestore read of bookings/{id}/private/contact with provider token is DENIED.
    await prov.page.goto(`${PROVIDER_URL}/requests`, { waitUntil: 'domcontentloaded' });
    await captureVisualAndA11y(prov.page, 'provider-app', 'requests');
    await prov.page.goto(`${PROVIDER_URL}/jobs/${bookingId}`, { waitUntil: 'domcontentloaded' });

    await expect(prov.page.getByText(custPhone)).toHaveCount(0);
    await expect(prov.page.getByText('Flat 404')).toHaveCount(0);
    await expect(prov.page.getByText(/available on acceptance/i).first()).toBeVisible();

    const fbApp = initializeApp({ apiKey: 'fake-e2e-key', projectId: 'localgo-test-emulator' }, `e2e-sec-${Date.now()}`);
    const fbAuth = getAuth(fbApp);
    const fbDb = getFirestore(fbApp);
    connectAuthEmulator(fbAuth, 'http://127.0.0.1:9099', { disableWarnings: true });
    connectFirestoreEmulator(fbDb, '127.0.0.1', 8080);

    try {
      await signInWithEmailAndPassword(fbAuth, prov.email, prov.password);
      await expect(
        getDoc(doc(fbDb, 'bookings', bookingId, 'private', 'contact'))
      ).rejects.toThrow(/permission-denied|Missing or insufficient permissions|false for 'get'/i);

      // Accept -> ON_THE_WAY -> ARRIVED
      await prov.page.getByRole('button', { name: /Accept Request/i }).click();
      await expect(prov.page.getByRole('button', { name: /Start Trip & Open Maps/i })).toBeVisible({ timeout: 15_000 });
      await prov.page.getByRole('button', { name: /Start Trip & Open Maps/i }).click();
      await expect(prov.page.getByRole('button', { name: /I've Arrived/i })).toBeVisible({ timeout: 15_000 });
      await prov.page.getByRole('button', { name: /I've Arrived/i }).click();
      await expect(prov.page.getByRole('button', { name: /Verify OTP & Start Job/i })).toBeVisible({ timeout: 15_000 });

      // Customer sees Start OTP on /bookings/:id
      await custPage.reload({ waitUntil: 'domcontentloaded' });
      await captureVisualAndA11y(custPage, 'customer-app', 'booking-detail-arrived');

      // SECURITY CHECK 2: Direct Firestore read of bookings/{id}/secrets/otp with provider token is DENIED
      await expect(
        getDoc(doc(fbDb, 'bookings', bookingId, 'secrets', 'otp'))
      ).rejects.toThrow(/permission-denied|Missing or insufficient permissions|false for 'get'/i);
    } finally {
      await deleteApp(fbApp);
    }

    // Read Start OTP from the 4 yellow digit boxes on customer UI
    const otpBoxLocator = custPage.locator('div.grid-cols-4 div.bg-brand-yellow');
    await expect(otpBoxLocator).toHaveCount(4, { timeout: 15_000 });
    const startOtp = (await otpBoxLocator.allInnerTexts()).map((s) => s.trim()).join('');
    expect(startOtp).toMatch(/^\d{4}$/);

    // Provider enters Start OTP, starts job, adds extra charges, and completes
    const provOtpInputs = prov.page.locator('input[inputmode="numeric"]');
    for (let i = 0; i < 4; i++) {
      await provOtpInputs.nth(i).fill(startOtp[i]);
    }
    await prov.page.getByRole('button', { name: /Verify OTP & Start Job/i }).click();
    await expect(prov.page.getByRole('button', { name: /Complete Job/i })).toBeVisible({ timeout: 15_000 });

    // Add extra charges (150) & work summary if inputs exist
    const extraInput = prov.page.locator('input[type="number"]').first();
    if (await extraInput.isVisible().catch(() => false)) {
      await extraInput.fill('150');
    }
    const summaryInput = prov.page.locator('textarea').first();
    if (await summaryInput.isVisible().catch(() => false)) {
      await summaryInput.fill('Installed fan and replaced faulty MCB');
    }
    await prov.page.getByRole('button', { name: /Complete Job/i }).click();
    await expect(prov.page.getByText(/COMPLETED/i).first()).toBeVisible({ timeout: 15_000 });
    await captureVisualAndA11y(prov.page, 'provider-app', 'job-detail-completed');

    // Customer pays via UPI with valid 12-char UTR
    await custPage.reload({ waitUntil: 'domcontentloaded' });
    const utrInput = custPage.getByPlaceholder('e.g. 412345678901');
    await expect(utrInput).toBeVisible({ timeout: 15_000 });
    await utrInput.fill('UTR123456789');
    await custPage.getByRole('button', { name: /Submit UTR for Verification/i }).click();
    await expect(custPage.getByText(/PAID/i).first()).toBeVisible({ timeout: 15_000 });

    // Customer submits review
    await custPage.getByRole('button', { name: /^Rate$/i }).first().click({ timeout: 15_000 });
    const reviewTextarea = custPage.locator('textarea').first();
    await reviewTextarea.fill('Great punctual electrician service!');
    await custPage.getByRole('button', { name: /Submit Review/i }).click();
    await expect(custPage.getByText(/Thank you|Review submitted|5\.0/i).first()).toBeVisible({ timeout: 15_000 });

    // Admin sees booking and hides/unhides review
    const adminCtx = await browser.newContext();
    const adminPage = await adminCtx.newPage();
    const adminGuard = attachErrorListeners(adminPage);
    await adminPage.goto(`${ADMIN_URL}/login`, { waitUntil: 'domcontentloaded' });
    await adminPage.locator('input[type="email"]').fill(ADMIN_EMAIL);
    await adminPage.locator('input[type="password"]').fill(ADMIN_PASSWORD);
    await adminPage.getByRole('button', { name: /Sign In|Login|Log In/i }).click();
    await adminPage.waitForURL(/\/dashboard/, { timeout: 20_000 });

    await adminPage.goto(`${ADMIN_URL}/bookings`, { waitUntil: 'domcontentloaded' });
    await expect(adminPage.getByText(prov.businessName).first()).toBeVisible({ timeout: 15_000 });
    await captureVisualAndA11y(adminPage, 'admin-app', 'bookings');

    await adminPage.goto(`${ADMIN_URL}/reviews`, { waitUntil: 'domcontentloaded' });
    await adminPage.getByPlaceholder('Search comment, customer, provider...').fill('Great punctual electrician service!');
    await expect(adminPage.getByText('Great punctual electrician service!').first()).toBeVisible();
    await captureVisualAndA11y(adminPage, 'admin-app', 'reviews');

    await adminPage.getByRole('button', { name: /^Hide$/i }).first().click();
    await expect(adminPage.getByRole('button', { name: /^Restore$/i }).first()).toBeVisible({ timeout: 15_000 });
    await adminPage.getByRole('button', { name: /^Restore$/i }).first().click();
    await expect(adminPage.getByRole('button', { name: /^Hide$/i }).first()).toBeVisible({ timeout: 15_000 });

    adminGuard.assertNoErrors();
    custGuard.assertNoErrors();
    prov.guard.assertNoErrors();
    await adminCtx.close();
    await custCtx.close();
    await prov.ctx.close();
  });
});
