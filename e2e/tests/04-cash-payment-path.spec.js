import { test, expect } from '@playwright/test';
import {
  CUSTOMER_URL,
  PROVIDER_URL,
  attachErrorListeners,
  tomorrowDateStr,
} from '../helpers/e2e-utils.mjs';
import {
  apiJson,
  registerApprovedProviderViaApi,
  registerCustomerViaApi,
} from '../helpers/api-fixtures.mjs';

test.describe('Cash Payment Path', () => {
  test('provider confirms cash received and review is allowed only after confirmation', async ({ browser }) => {
    const cust = await registerCustomerViaApi('Cash Customer');
    const prov = await registerApprovedProviderViaApi({ name: `CashPro_${Date.now().toString().slice(-4)}` });

    // Create booking via API for speed, then drive cash + review via real UI
    const createRes = await apiJson('/api/bookings', {
      method: 'POST',
      token: cust.token,
      body: {
        providerId: prov.providerId,
        serviceId: 'electrician',
        scheduledDate: tomorrowDateStr(),
        scheduledTime: '11:00',
        address: '15 Residency Road, Bengaluru',
        latitude: 12.9716,
        longitude: 77.5946,
        description: 'Switchboard repair for cash path test',
        paymentMethod: 'UPI',
      },
    });
    expect(createRes.status).toBe(200);
    const bookingId = createRes.json.data.id;

    // Transition to ACCEPTED -> ON_THE_WAY -> ARRIVED -> IN_PROGRESS -> COMPLETED
    await apiJson(`/api/provider/bookings/${bookingId}/status`, { method: 'PUT', token: prov.token, body: { status: 'ACCEPTED' } });
    await apiJson(`/api/provider/bookings/${bookingId}/status`, { method: 'PUT', token: prov.token, body: { status: 'ON_THE_WAY' } });
    await apiJson(`/api/provider/bookings/${bookingId}/status`, { method: 'PUT', token: prov.token, body: { status: 'ARRIVED' } });

    const custDetail = await apiJson(`/api/bookings/${bookingId}`, { token: cust.token });
    const startOtp = custDetail.json.data.startOtp;
    await apiJson(`/api/provider/bookings/${bookingId}/status`, { method: 'PUT', token: prov.token, body: { status: 'IN_PROGRESS', otp: startOtp } });
    await apiJson(`/api/provider/bookings/${bookingId}/status`, { method: 'PUT', token: prov.token, body: { status: 'COMPLETED', workSummary: 'Fixed switchboard' } });

    // Log in customer in UI and select CASH
    const custCtx = await browser.newContext();
    const custPage = await custCtx.newPage();
    const custGuard = attachErrorListeners(custPage);
    await custPage.goto(`${CUSTOMER_URL}/login`, { waitUntil: 'domcontentloaded' });
    await custPage.locator('input[type="email"]').fill(cust.email);
    await custPage.locator('input[type="password"]').fill(cust.password);
    await custPage.getByRole('button', { name: /Sign In|Login|Log In/i }).click();
    await custPage.waitForURL(/\/dashboard/, { timeout: 20_000 });

    await custPage.goto(`${CUSTOMER_URL}/bookings/${bookingId}`, { waitUntil: 'domcontentloaded' });
    await custPage.getByRole('button', { name: /Cash Pay directly to pro/i }).click();
    await custPage.getByRole('button', { name: /Confirm Cash Payment/i }).click();
    await expect(custPage.getByText(/Awaiting provider cash confirmation/i).first()).toBeVisible({ timeout: 15_000 });

    // Review MUST be blocked before cash is confirmed
    const prematureReview = await apiJson('/api/reviews', {
      method: 'POST',
      token: cust.token,
      body: { bookingId, rating: 5, comment: 'Too early review' },
    });
    expect([400, 409]).toContain(prematureReview.status);

    // Log in provider in UI and confirm cash received
    const provCtx = await browser.newContext();
    const provPage = await provCtx.newPage();
    const provGuard = attachErrorListeners(provPage);
    await provPage.goto(`${PROVIDER_URL}/login`, { waitUntil: 'domcontentloaded' });
    await provPage.locator('input[type="email"]').fill(prov.email);
    await provPage.locator('input[type="password"]').fill(prov.password);
    await provPage.getByRole('button', { name: /Sign In|Login|Log In/i }).click();
    await provPage.waitForURL(/\/dashboard/, { timeout: 20_000 });

    await provPage.goto(`${PROVIDER_URL}/jobs/${bookingId}`, { waitUntil: 'domcontentloaded' });
    await provPage.getByRole('button', { name: /Confirm Cash Received|Collect Cash/i }).click();
    await expect(provPage.getByText(/PAID/i).first()).toBeVisible({ timeout: 15_000 });

    // Now customer can submit review
    await custPage.reload({ waitUntil: 'domcontentloaded' });
    await custPage.getByRole('button', { name: /^Rate$/i }).first().click({ timeout: 15_000 });
    await custPage.locator('textarea').first().fill('Smooth cash payment experience!');
    await custPage.getByRole('button', { name: /Submit Review/i }).click();
    await expect(custPage.getByText(/Thank you|Review submitted|5\.0/i).first()).toBeVisible({ timeout: 15_000 });

    custGuard.assertNoErrors();
    provGuard.assertNoErrors();
    await custCtx.close();
    await provCtx.close();
  });
});
