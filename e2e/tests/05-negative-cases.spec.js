import { test, expect } from '@playwright/test';
import {
  ADMIN_EMAIL,
  ADMIN_PASSWORD,
  CUSTOMER_URL,
  attachErrorListeners,
  fetchOtpFromE2e,
  resetRateLimits,
  tomorrowDateStr,
  uniqueEmail,
} from '../helpers/e2e-utils.mjs';
import {
  apiJson,
  createOrphanAuthUser,
  registerApprovedProviderViaApi,
  registerCustomerViaApi,
  signInAndGetToken,
} from '../helpers/api-fixtures.mjs';

test.describe('Negative & Security Edge Cases', () => {
  test('blocks self-booking, past slots, >3 REQUESTED, duplicate/invalid UTR, cross-provider access, wrong-role, illegal jumps, and recovers PROFILE_INCOMPLETE', async ({ browser }) => {
    const cust = await registerCustomerViaApi('Neg Customer');
    const provA = await registerApprovedProviderViaApi({ name: 'Neg Provider A' });
    const provB = await registerApprovedProviderViaApi({ name: 'Neg Provider B' });
    const adminAuth = await signInAndGetToken(ADMIN_EMAIL, ADMIN_PASSWORD);

    // 1. Self-booking blocked (provider tries to book themselves)
    const selfBook = await apiJson('/api/bookings', {
      method: 'POST',
      token: provA.token,
      body: {
        providerId: provA.providerId,
        serviceId: 'electrician',
        scheduledDate: tomorrowDateStr(),
        scheduledTime: '10:00',
        address: 'Self St',
        description: 'Self booking test',
        latitude: 12.9716,
        longitude: 77.5946,
      },
    });
    expect([400, 403]).toContain(selfBook.status);

    // 2. Past time slot blocked
    const pastBook = await apiJson('/api/bookings', {
      method: 'POST',
      token: cust.token,
      body: {
        providerId: provA.providerId,
        serviceId: 'electrician',
        scheduledDate: '2020-01-01',
        scheduledTime: '10:00',
        address: 'Past St',
        description: 'Past booking test',
        latitude: 12.9716,
        longitude: 77.5946,
      },
    });
    expect(pastBook.status).toBe(400);

    // 3. 4th concurrent REQUESTED booking blocked (max 3)
    const createdIds = [];
    for (let i = 0; i < 3; i++) {
      const hour = String(9 + i * 2).padStart(2, '0');
      const r = await apiJson('/api/bookings', {
        method: 'POST',
        token: cust.token,
        body: {
          providerId: provA.providerId,
          serviceId: 'electrician',
          scheduledDate: tomorrowDateStr(),
          scheduledTime: `${hour}:00`,
          address: `Addr ${i}`,
          description: `Concurrent booking ${i}`,
          latitude: 12.9716,
          longitude: 77.5946,
        },
      });
      expect(r.status).toBe(200);
      createdIds.push(r.json.data.id);
    }
    const fourth = await apiJson('/api/bookings', {
      method: 'POST',
      token: cust.token,
      body: {
        providerId: provB.providerId,
        serviceId: 'electrician',
        scheduledDate: tomorrowDateStr(),
        scheduledTime: '16:00',
        address: 'Addr 4',
        description: '4th concurrent booking test',
        latitude: 12.9716,
        longitude: 77.5946,
      },
    });
    expect([409, 429]).toContain(fourth.status);

    // 4. Illegal status jumps return 409 (REQUESTED -> COMPLETED, skipping OTP)
    const b1 = createdIds[0];
    const jumpToComplete = await apiJson(`/api/provider/bookings/${b1}/status`, {
      method: 'PUT',
      token: provA.token,
      body: { status: 'COMPLETED' },
    });
    expect(jumpToComplete.status).toBe(409);

    await apiJson(`/api/provider/bookings/${b1}/status`, { method: 'PUT', token: provA.token, body: { status: 'ACCEPTED' } });
    await apiJson(`/api/provider/bookings/${b1}/status`, { method: 'PUT', token: provA.token, body: { status: 'ON_THE_WAY' } });
    await apiJson(`/api/provider/bookings/${b1}/status`, { method: 'PUT', token: provA.token, body: { status: 'ARRIVED' } });

    const skipOtp = await apiJson(`/api/provider/bookings/${b1}/status`, {
      method: 'PUT',
      token: provA.token,
      body: { status: 'IN_PROGRESS', otp: '0000' },
    });
    expect([400, 409]).toContain(skipOtp.status);

    // 5. Provider B cannot cancel or complete Provider A's booking (403)
    const crossProvCancel = await apiJson(`/api/bookings/${b1}/cancel?reason=Hijack`, {
      method: 'PUT',
      token: provB.token,
    });
    expect(crossProvCancel.status).toBe(403);

    // Complete b1 cleanly for UTR checks
    const b1Detail = await apiJson(`/api/bookings/${b1}`, { token: cust.token });
    await apiJson(`/api/provider/bookings/${b1}/status`, {
      method: 'PUT',
      token: provA.token,
      body: { status: 'IN_PROGRESS', otp: b1Detail.json.data.startOtp },
    });
    await apiJson(`/api/provider/bookings/${b1}/status`, {
      method: 'PUT',
      token: provA.token,
      body: { status: 'COMPLETED' },
    });

    // Invalid UTR rejected (400)
    const badUtr = await apiJson(`/api/bookings/${b1}/payment`, {
      method: 'PUT',
      token: cust.token,
      body: { paymentMethod: 'UPI', utr: 'BAD-UTR' },
    });
    expect(badUtr.status).toBe(400);

    // Valid UTR accepted
    const uniqueUtr = `UTR${Date.now().toString().slice(-9)}`.slice(0, 12).padEnd(12, 'X');
    const goodUtr = await apiJson(`/api/bookings/${b1}/payment`, {
      method: 'PUT',
      token: cust.token,
      body: { paymentMethod: 'UPI', utr: uniqueUtr },
    });
    expect(goodUtr.status).toBe(200);

    // Duplicate UTR rejected on b2 (409)
    const b2 = createdIds[1];
    await apiJson(`/api/provider/bookings/${b2}/status`, { method: 'PUT', token: provA.token, body: { status: 'ACCEPTED' } });
    await apiJson(`/api/provider/bookings/${b2}/status`, { method: 'PUT', token: provA.token, body: { status: 'ON_THE_WAY' } });
    await apiJson(`/api/provider/bookings/${b2}/status`, { method: 'PUT', token: provA.token, body: { status: 'ARRIVED' } });
    const b2Detail = await apiJson(`/api/bookings/${b2}`, { token: cust.token });
    await apiJson(`/api/provider/bookings/${b2}/status`, {
      method: 'PUT',
      token: provA.token,
      body: { status: 'IN_PROGRESS', otp: b2Detail.json.data.startOtp },
    });
    await apiJson(`/api/provider/bookings/${b2}/status`, {
      method: 'PUT',
      token: provA.token,
      body: { status: 'COMPLETED' },
    });

    const dupUtr = await apiJson(`/api/bookings/${b2}/payment`, {
      method: 'PUT',
      token: cust.token,
      body: { paymentMethod: 'UPI', utr: uniqueUtr },
    });
    expect(dupUtr.status).toBe(409);

    // 6. Unauthenticated & wrong-role API calls rejected
    const unauth = await apiJson('/api/bookings/my');
    expect(unauth.status).toBe(401);

    const custOnAdmin = await apiJson('/api/admin/providers', { token: cust.token });
    expect([401, 403]).toContain(custOnAdmin.status);

    const custOnProv = await apiJson('/api/provider/bookings', { token: cust.token });
    expect([401, 403]).toContain(custOnProv.status);

    const adminCheck = await apiJson('/api/admin/dashboard', { token: adminAuth.token });
    expect(adminCheck.status).toBe(200);

    // 7. Orphan Auth user without profile gets PROFILE_INCOMPLETE and recovers in UI
    await resetRateLimits();
    const orphanEmail = uniqueEmail('orphan_rec');
    const orphanPass = 'OrphanPass@123';
    const orphan = await createOrphanAuthUser(orphanEmail, orphanPass);

    const meRes = await apiJson('/api/auth/me', { token: orphan.token });
    expect(meRes.status).toBe(403);
    expect(meRes.json?.data?.code).toBe('PROFILE_INCOMPLETE');

    const recCtx = await browser.newContext();
    const recPage = await recCtx.newPage();
    const recGuard = attachErrorListeners(recPage, { allowExpectedHttp: true });

    await recPage.goto(`${CUSTOMER_URL}/login`, { waitUntil: 'domcontentloaded' });
    await recPage.locator('input[type="email"]').fill(orphanEmail);
    await recPage.locator('input[type="password"]').fill(orphanPass);
    await recPage.getByRole('button', { name: /Sign In|Login|Log In/i }).click();

    await recPage.waitForURL(/\/verify-email\?mode=recover/, { timeout: 20_000 });
    await expect(recPage.getByRole('heading', { name: /Finish setting up your account/i })).toBeVisible();

    await recPage.getByPlaceholder('Your full name').fill('Recovered User');
    await recPage.getByPlaceholder('+91 98765 43210').fill('9876598765');
    await recPage.getByRole('button', { name: /Send Verification Code/i }).click();

    const otp = await fetchOtpFromE2e(orphanEmail);
    const otpInputs = recPage.locator('input[inputmode="numeric"]');
    for (let i = 0; i < 6; i++) {
      await otpInputs.nth(i).fill(otp[i]);
    }
    await recPage.waitForURL(/\/dashboard/, { timeout: 25_000 });
    await expect(recPage.getByText(/Recovered/i).first()).toBeVisible();

    await recCtx.close();
  });
});
