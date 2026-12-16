import { test, expect } from '@playwright/test';
import {
  CUSTOMER_URL,
  attachErrorListeners,
  captureVisualAndA11y,
  fetchOtpFromE2e,
  resetRateLimits,
  uniqueEmail,
} from '../helpers/e2e-utils.mjs';

test.describe('Customer Auth Flow (Signup with OTP, Logout, Login)', () => {
  test('customer signs up via OTP, views dashboard, logs out, and logs back in', async ({ page }) => {
    await resetRateLimits();
    const guard = attachErrorListeners(page);

    const email = uniqueEmail('cust_auth');
    const password = 'CustPassword@123';

    await page.goto(`${CUSTOMER_URL}/signup`, { waitUntil: 'domcontentloaded' });
    await page.getByPlaceholder('e.g. Rahul Sharma').fill('Aarav Customer');
    await page.getByPlaceholder('rahul@example.com').fill(email);
    await page.getByPlaceholder('9876543210').fill('9876543210');
    await page.getByPlaceholder('Minimum 6 characters').fill(password);
    await page.getByPlaceholder('Re-enter password').fill(password);

    await page.getByRole('button', { name: /Continue & Verify Email/i }).click();
    await page.waitForURL(/\/verify-email/, { timeout: 20_000 });

    const otp = await fetchOtpFromE2e(email);
    const otpInputs = page.locator('input[inputmode="numeric"]');
    await expect(otpInputs).toHaveCount(6);
    for (let i = 0; i < 6; i++) {
      await otpInputs.nth(i).fill(otp[i]);
    }

    // onComplete triggers verification automatically; click fallback only if still on verify page
    await page.waitForURL(/\/dashboard/, { timeout: 25_000 });
    await expect(page.getByText(/Aarav/i).first()).toBeVisible();

    await captureVisualAndA11y(page, 'customer-app', 'dashboard');

    // Logout via profile page + ConfirmDialog
    await page.goto(`${CUSTOMER_URL}/profile`, { waitUntil: 'domcontentloaded' });
    await expect(page.getByText(/Logout/i).first()).toBeVisible({ timeout: 15_000 });
    await captureVisualAndA11y(page, 'customer-app', 'profile');
    await page.getByRole('button', { name: /Logout/i }).first().click();
    await page.getByRole('button', { name: /^Logout$/i }).last().click();

    await page.waitForURL((url) => url.pathname === '/' || url.pathname === '/login', { timeout: 15_000 });

    // Login back in
    await page.goto(`${CUSTOMER_URL}/login`, { waitUntil: 'domcontentloaded' });
    await page.locator('input[type="email"]').fill(email);
    await page.locator('input[type="password"]').fill(password);
    await page.getByRole('button', { name: /Sign In|Login|Log In/i }).click();

    await page.waitForURL(/\/(dashboard|profile)/, { timeout: 20_000 });
    if (!page.url().includes('/dashboard')) {
      await page.goto(`${CUSTOMER_URL}/dashboard`, { waitUntil: 'domcontentloaded' });
    }
    await expect(page.getByText(/Aarav/i).first()).toBeVisible();

    guard.assertNoErrors();
  });
});
