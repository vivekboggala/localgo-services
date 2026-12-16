import { test, expect } from '@playwright/test';
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const repoRoot = path.resolve(__dirname, '..', '..');

test.describe('Production build emulator safety', () => {
  for (const appName of ['customer-app', 'provider-app', 'admin-app']) {
    test(`${appName} production dist bundle never references Firebase emulator hosts`, () => {
      const assetsDir = path.join(repoRoot, appName, 'dist', 'assets');
      test.skip(!fs.existsSync(assetsDir), `${appName}/dist/assets not built yet`);

      const jsFiles = fs.readdirSync(assetsDir).filter((f) => f.endsWith('.js'));
      expect(jsFiles.length).toBeGreaterThan(0);

      for (const file of jsFiles) {
        const content = fs.readFileSync(path.join(assetsDir, file), 'utf8');
        expect(content, `${appName}/${file} must not contain Auth emulator URL`).not.toContain('127.0.0.1:9099');
        if (!file.startsWith('firebase-')) {
          expect(content, `${appName}/${file} must not call connectAuthEmulator`).not.toContain('connectAuthEmulator');
          expect(content, `${appName}/${file} must not call connectFirestoreEmulator`).not.toContain('connectFirestoreEmulator');
        }
      }
    });
  }
});
