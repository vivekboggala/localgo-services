import { test, expect } from '@playwright/test';
import {
  CUSTOMER_URL,
  PROVIDER_URL,
  attachErrorListeners,
} from '../helpers/e2e-utils.mjs';
import { registerApprovedProviderViaApi } from '../helpers/api-fixtures.mjs';

test.describe('Presence TTL (e2e shortened 8s TTL)', () => {
  test('provider appears in customer nearby when online and disappears after TTL when tab closes', async ({ browser }) => {
    const prov = await registerApprovedProviderViaApi({
      name: `PresencePro_${Date.now().toString().slice(-4)}`,
      online: false,
    });

    // Provider logs in and goes online
    const provCtx = await browser.newContext();
    const provPage = await provCtx.newPage();
    const provGuard = attachErrorListeners(provPage);

    await provPage.goto(`${PROVIDER_URL}/login`, { waitUntil: 'domcontentloaded' });
    await provPage.locator('input[type="email"]').fill(prov.email);
    await provPage.locator('input[type="password"]').fill(prov.password);
    await provPage.getByRole('button', { name: /Sign In|Login|Log In/i }).click();
    await provPage.waitForURL(/\/dashboard/, { timeout: 20_000 });

    await expect(provPage.getByText(/Verified Partner/i).first()).toBeVisible({ timeout: 15_000 });
    await expect(async () => {
      if (await provPage.getByText(/Duty Offline/i).first().isVisible().catch(() => false)) {
        await provPage.getByRole('button', { name: /Go Online/i }).first().click({ timeout: 2_000 }).catch(() => {});
      }
      await expect(provPage.getByText(/Keep this tab open/i)).toBeVisible({ timeout: 3_000 });
    }).toPass({ timeout: 20_000 });

    // Customer checks nearby providers (with online filter / nearby page)
    const custCtx = await browser.newContext({
      geolocation: { latitude: 12.9716, longitude: 77.5946 },
      permissions: ['geolocation'],
    });
    const custPage = await custCtx.newPage();
    const custGuard = attachErrorListeners(custPage);

    await custPage.goto(`${CUSTOMER_URL}/providers/nearby`, { waitUntil: 'domcontentloaded' });
    await expect(custPage.getByText(prov.name).first()).toBeVisible({ timeout: 20_000 });

    // Close provider context (stops heartbeat) and wait past e2e TTL (55s -> wait 56.5s)
    provGuard.assertNoErrors();
    await provCtx.close();

    await custPage.waitForTimeout(56_500);

    // Reload or wait for poll; verify provider is no longer shown as Online
    const onlineRes = await custPage.request.get(
      'http://127.0.0.1:8081/api/providers/nearby?latitude=12.9716&longitude=77.5946&radius=15&available=true'
    );
    expect(onlineRes.ok()).toBeTruthy();
    const nearbyJson = await onlineRes.json();
    const ids = (nearbyJson.data || []).map((p) => p.id);
    expect(ids).not.toContain(prov.providerId);

    custGuard.assertNoErrors();
    await custCtx.close();
  });
});
