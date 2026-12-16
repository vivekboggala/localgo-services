import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import { expect } from '@playwright/test';
import AxeBuilder from '@axe-core/playwright';

const __dirname = path.dirname(fileURLToPath(import.meta.url));

export const BACKEND_URL = 'http://127.0.0.1:8081';
export const CUSTOMER_URL = 'http://127.0.0.1:5173';
export const PROVIDER_URL = 'http://127.0.0.1:5174';
export const ADMIN_URL = 'http://127.0.0.1:5175';

export const ADMIN_EMAIL = process.env.ADMIN_BOOTSTRAP_EMAIL || 'admin@localgo.e2e.test';
export const ADMIN_PASSWORD = process.env.ADMIN_BOOTSTRAP_PASSWORD || 'AdminPass@1234';

// Explicit allow-list of external/benign network or console patterns with justification
const ALLOWED_NETWORK_PATTERNS = [
  // OpenStreetMap tile servers may be unreachable or rate-limited in headless CI
  /tile\.openstreetmap\.org/,
  // Google Fonts CDN may be blocked in offline CI sandboxes
  /fonts\.googleapis\.com|fonts\.gstatic\.com/,
  // External fallback avatar service
  /ui-avatars\.com/,
  // Local Vite HMR / favicon
  /favicon\.ico/,
];

const ALLOWED_CONSOLE_PATTERNS = [
  // React / Leaflet / Vite dev warnings that are not runtime errors
  /Download the React DevTools/,
  // Leaflet tile loading failures in offline environments
  /tile\.openstreetmap\.org/,
  // Chromium suspends background tab long-lived connections (Vite HMR / Firestore Listen) when switching contexts
  /net::ERR_NETWORK_IO_SUSPENDED/,
];

export function attachErrorListeners(page, options = {}) {
  const errors = [];
  let allowExpectedHttp = Boolean(options.allowExpectedHttp);

  page.on('pageerror', (err) => {
    errors.push(`PAGEERROR: ${err.message}`);
  });

  page.on('console', (msg) => {
    if (msg.type() === 'error') {
      const text = msg.text();
      if (ALLOWED_CONSOLE_PATTERNS.some((re) => re.test(text))) return;
      if (allowExpectedHttp && /status of 4\d\d|AxiosError|Request failed/.test(text)) return;
      errors.push(`CONSOLE_ERROR: ${text}`);
    }
  });

  page.on('requestfailed', (req) => {
    const url = req.url();
    if (ALLOWED_NETWORK_PATTERNS.some((re) => re.test(url))) return;
    // Ignore aborted requests on page navigation or suspended background tab connections
    const errText = req.failure()?.errorText || '';
    if (errText === 'net::ERR_ABORTED' || errText === 'net::ERR_NETWORK_IO_SUSPENDED') return;
    errors.push(`REQUEST_FAILED: ${req.method()} ${url} (${req.failure()?.errorText})`);
  });

  page.on('response', (res) => {
    const status = res.status();
    const url = res.url();
    if (ALLOWED_NETWORK_PATTERNS.some((re) => re.test(url))) return;
    if (status >= 500) {
      errors.push(`HTTP_${status}: ${res.request().method()} ${url}`);
    } else if (!allowExpectedHttp && status >= 400) {
      errors.push(`UNEXPECTED_HTTP_${status}: ${res.request().method()} ${url}`);
    }
  });

  return {
    setAllowExpectedHttp(val) {
      allowExpectedHttp = val;
    },
    assertNoErrors() {
      expect(errors, `Unexpected console/network errors:\n${errors.join('\n')}`).toEqual([]);
    },
  };
}

export async function resetRateLimits() {
  const res = await fetch(`${BACKEND_URL}/api/e2e/reset-rate-limits`, { method: 'POST' });
  if (!res.ok) {
    throw new Error(`Failed to reset rate limits: ${res.status}`);
  }
}

export async function fetchOtpFromE2e(email, timeoutMs = 15_000) {
  const start = Date.now();
  while (Date.now() - start < timeoutMs) {
    const res = await fetch(`${BACKEND_URL}/api/e2e/otp?email=${encodeURIComponent(email)}`);
    if (res.ok) {
      const body = await res.json();
      if (body?.otp) return body.otp;
    }
    await new Promise((r) => setTimeout(r, 400));
  }
  throw new Error(`Timed out waiting for E2E OTP for ${email}`);
}

const SCREENSHOT_WIDTHS = [
  { width: 1440, height: 900 },
  { width: 1024, height: 768 },
  { width: 768, height: 1024 },
  { width: 390, height: 844 },
];

export async function captureVisualAndA11y(page, appName, pageName) {
  const e2eRoot = path.resolve(__dirname, '..');
  const outDir = path.join(e2eRoot, 'screenshots', appName);
  fs.mkdirSync(outDir, { recursive: true });

  // Run axe-core at desktop viewport (1440x900)
  await page.setViewportSize({ width: 1440, height: 900 });
  await page.waitForTimeout(250);
  const axeResults = await new AxeBuilder({ page }).analyze();
  const severe = axeResults.violations.filter(
    (v) => v.impact === 'serious' || v.impact === 'critical'
  );
  const a11yFile = path.join(e2eRoot, 'reports', 'a11y.txt');
  const header = `[${appName}] ${pageName} (${page.url()})\n`;
  if (severe.length === 0) {
    fs.appendFileSync(a11yFile, `${header}  0 serious/critical violations\n\n`);
  } else {
    const lines = severe.map(
      (v) => `  - [${v.impact.toUpperCase()}] ${v.id}: ${v.help} (${v.nodes.length} nodes)`
    );
    fs.appendFileSync(a11yFile, `${header}${lines.join('\n')}\n\n`);
  }

  // Capture screenshots & assert no horizontal overflow at 1440, 1024, 768, 390
  for (const vp of SCREENSHOT_WIDTHS) {
    await page.setViewportSize(vp);
    await page.waitForTimeout(200);
    const overflow = await page.evaluate(() => {
      return document.documentElement.scrollWidth - window.innerWidth;
    });
    expect(
      overflow,
      `Horizontal scroll detected on ${appName}/${pageName} at ${vp.width}px (overflow=${overflow}px)`
    ).toBeLessThanOrEqual(2);
    await page.screenshot({
      path: path.join(outDir, `${pageName}-${vp.width}.png`),
      fullPage: true,
    });
  }

  // Restore desktop viewport
  await page.setViewportSize({ width: 1440, height: 900 });
}

export function uniqueEmail(prefix) {
  const rand = `${Date.now()}_${Math.random().toString(36).slice(2, 7)}`;
  return `${prefix}_${rand}@localgo.e2e.test`;
}

export function tomorrowDateStr() {
  const d = new Date(Date.now() + 24 * 60 * 60 * 1000);
  return d.toISOString().slice(0, 10);
}
