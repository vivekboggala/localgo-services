import { test, expect } from '@playwright/test';
import {
  PROVIDER_URL,
  attachErrorListeners,
  tomorrowDateStr,
} from '../helpers/e2e-utils.mjs';
import {
  apiJson,
  registerApprovedProviderViaApi,
  registerCustomerViaApi,
} from '../helpers/api-fixtures.mjs';

test.describe('Contact Access Expiry (e2e shortened 4s grace)', () => {
  test('provider sees contact immediately after COMPLETED, then contact expires after grace window', async ({ browser }) => {
    const cust = await registerCustomerViaApi('Expiry Customer');
    const prov = await registerApprovedProviderViaApi({ name: `ExpiryPro_${Date.now().toString().slice(-4)}` });
    const exactAddr = '99 Secret Villa, Koramangala';

    const createRes = await apiJson('/api/bookings', {
      method: 'POST',
      token: cust.token,
      body: {
        providerId: prov.providerId,
        serviceId: 'electrician',
        scheduledDate: tomorrowDateStr(),
        scheduledTime: '14:00',
        address: exactAddr,
        description: 'Contact expiry E2E test',
        latitude: 12.9716,
        longitude: 77.5946,
      },
    });
    expect(createRes.status).toBe(200);
    const bookingId = createRes.json.data.id;

    await apiJson(`/api/provider/bookings/${bookingId}/status`, { method: 'PUT', token: prov.token, body: { status: 'ACCEPTED' } });
    await apiJson(`/api/provider/bookings/${bookingId}/status`, { method: 'PUT', token: prov.token, body: { status: 'ON_THE_WAY' } });
    await apiJson(`/api/provider/bookings/${bookingId}/status`, { method: 'PUT', token: prov.token, body: { status: 'ARRIVED' } });
    const detail = await apiJson(`/api/bookings/${bookingId}`, { token: cust.token });
    await apiJson(`/api/provider/bookings/${bookingId}/status`, {
      method: 'PUT',
      token: prov.token,
      body: { status: 'IN_PROGRESS', otp: detail.json.data.startOtp },
    });
    await apiJson(`/api/provider/bookings/${bookingId}/status`, {
      method: 'PUT',
      token: prov.token,
      body: { status: 'COMPLETED' },
    });

    // Immediately after COMPLETED (within 4s grace), contact is still visible
    const freshRead = await apiJson(`/api/bookings/${bookingId}`, { token: prov.token });
    expect(freshRead.status).toBe(200);
    expect(freshRead.json.data.contactExpired).toBe(false);
    expect(freshRead.json.data.address).toBe(exactAddr);

    // Wait past 4s grace period
    await new Promise((r) => setTimeout(r, 5000));

    const expiredRead = await apiJson(`/api/bookings/${bookingId}`, { token: prov.token });
    expect(expiredRead.status).toBe(200);
    expect(expiredRead.json.data.contactExpired).toBe(true);
    expect(expiredRead.json.data.customerPhone).toBeNull();
    expect(expiredRead.json.data.address).toBeNull();

    // Verify provider UI shows "Contact details are no longer available"
    const provCtx = await browser.newContext();
    const provPage = await provCtx.newPage();
    const provGuard = attachErrorListeners(provPage);
    await provPage.goto(`${PROVIDER_URL}/login`, { waitUntil: 'domcontentloaded' });
    await provPage.locator('input[type="email"]').fill(prov.email);
    await provPage.locator('input[type="password"]').fill(prov.password);
    await provPage.getByRole('button', { name: /Sign In|Login|Log In/i }).click();
    await provPage.waitForURL(/\/dashboard/, { timeout: 20_000 });

    await provPage.goto(`${PROVIDER_URL}/jobs/${bookingId}`, { waitUntil: 'domcontentloaded' });
    await expect(provPage.getByText(/Contact details are no longer available/i).first()).toBeVisible({ timeout: 15_000 });
    await expect(provPage.getByText('99 Secret Villa')).toHaveCount(0);

    provGuard.assertNoErrors();
    await provCtx.close();
  });
});
