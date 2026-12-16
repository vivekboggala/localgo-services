import { test, expect } from '@playwright/test';
import {
  ADMIN_EMAIL,
  ADMIN_PASSWORD,
  ADMIN_URL,
  PROVIDER_URL,
  attachErrorListeners,
  captureVisualAndA11y,
  fetchOtpFromE2e,
  resetRateLimits,
  uniqueEmail,
} from '../helpers/e2e-utils.mjs';

test.describe('Provider Onboarding & Admin Approval', () => {
  test('provider signs up with OTP, admin approves in admin-app, provider logs in and goes online', async ({ browser }) => {
    await resetRateLimits();

    const providerEmail = uniqueEmail('prov_onboard');
    const providerPassword = 'ProvPassword@123';
    const businessName = `SparkPro_${Date.now().toString().slice(-4)}`;

    // 1. Provider signup in provider-app
    const provContext = await browser.newContext({
      geolocation: { latitude: 12.9716, longitude: 77.5946 },
      permissions: ['geolocation'],
    });
    const provPage = await provContext.newPage();
    const provGuard = attachErrorListeners(provPage);

    await provPage.goto(`${PROVIDER_URL}/signup`, { waitUntil: 'domcontentloaded' });
    await provPage.getByPlaceholder('e.g. Rajesh Electric Works').fill(businessName);
    await provPage.getByPlaceholder('partner@example.com').fill(providerEmail);
    await provPage.getByPlaceholder('9876543210').fill('9876500001');
    await provPage.getByPlaceholder('Min 6 characters').fill(providerPassword);
    await provPage.getByPlaceholder('Re-enter password').fill(providerPassword);
    await provPage.getByRole('button', { name: /Next: Service Details/i }).click();

    // Select a service (Electrician)
    await provPage.getByText('Electrician').first().click();
    await provPage.getByPlaceholder('Describe your certifications, tools, and specialties...').fill('Licensed electrician with 6 years experience in residential wiring.');
    await provPage.getByRole('button', { name: /Next: Location/i }).click();

    await provPage.getByPlaceholder('e.g. Indiranagar / Madanapalle Town').fill('Indiranagar, Bengaluru');
    await provPage.getByPlaceholder('Shop / Street / Landmark').fill('12th Main Road, HAL 2nd Stage');
    await provPage.getByPlaceholder('City').fill('Bengaluru');
    await provPage.getByPlaceholder('PIN code').fill('560038');

    await provPage.getByRole('button', { name: /Verify & Submit/i }).click();
    await provPage.waitForURL(/\/verify-email/, { timeout: 20_000 });

    const otp = await fetchOtpFromE2e(providerEmail);
    const otpInputs = provPage.locator('input[inputmode="numeric"]');
    await expect(otpInputs).toHaveCount(6);
    for (let i = 0; i < 6; i++) {
      await otpInputs.nth(i).fill(otp[i]);
    }

    await provPage.getByRole('button', { name: /Go to Partner Dashboard/i }).click({ timeout: 25_000 });
    await provPage.waitForURL(/\/dashboard/, { timeout: 15_000 });
    await expect(provPage.getByText(/Pending/i).first()).toBeVisible();

    // 2. Admin approves in admin-app
    const adminContext = await browser.newContext();
    const adminPage = await adminContext.newPage();
    const adminGuard = attachErrorListeners(adminPage);

    await adminPage.goto(`${ADMIN_URL}/login`, { waitUntil: 'domcontentloaded' });
    await adminPage.locator('input[type="email"]').fill(ADMIN_EMAIL);
    await adminPage.locator('input[type="password"]').fill(ADMIN_PASSWORD);
    await adminPage.getByRole('button', { name: /Sign In|Login|Log In/i }).click();
    await adminPage.waitForURL(/\/dashboard/, { timeout: 20_000 });

    await captureVisualAndA11y(adminPage, 'admin-app', 'dashboard');

    await adminPage.goto(`${ADMIN_URL}/providers`, { waitUntil: 'domcontentloaded' });
    await adminPage.getByPlaceholder('Search name, email, phone, service...').fill(businessName);
    await expect(adminPage.getByText(businessName).first()).toBeVisible();
    await captureVisualAndA11y(adminPage, 'admin-app', 'providers');

    await adminPage.getByRole('button', { name: /^Approve$/i }).first().click();
    await expect(adminPage.getByText(/VERIFIED/i).first()).toBeVisible({ timeout: 15_000 });

    adminGuard.assertNoErrors();
    await adminContext.close();

    // 3. Provider reloads / logs in and goes online
    await provPage.reload({ waitUntil: 'domcontentloaded' });
    await captureVisualAndA11y(provPage, 'provider-app', 'dashboard');

    // Toggle online availability
    const goOnlineBtn = provPage.getByRole('button', { name: /Go Online/i }).first();
    if (await goOnlineBtn.isVisible().catch(() => false)) {
      await goOnlineBtn.click();
      await expect(provPage.getByText(/Keep this tab open/i)).toBeVisible({ timeout: 15_000 });
    }

    await provPage.goto(`${PROVIDER_URL}/profile`, { waitUntil: 'domcontentloaded' });
    await captureVisualAndA11y(provPage, 'provider-app', 'profile');

    provGuard.assertNoErrors();
    await provContext.close();
  });
});
