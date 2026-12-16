# LocalGo Services — Staging Rehearsal & Production Rollout Runbook

This runbook covers:
1. Staging rehearsal on an isolated Firebase staging project (`localgo-staging`, never `localgo-824dd`)
2. Safe production rollout order (solving the Render/Vercel/Firestore coupling problem)
3. Per-step rollback procedures and go/no-go checklist
4. Complete Render environment variable reference (including failure/warning behavior if missing)

---

## 1. Staging Rehearsal (Isolated Firebase Project)

### 1.1 Create & Prepare Staging Firebase Project
> **Manual Console / CLI step (you run this):**
```bash
# 1. Create a separate Firebase / GCP project (e.g. localgo-staging)
firebase projects:create localgo-staging --display-name "LocalGo Staging"
gcloud config set project localgo-staging

# 2. Enable Firestore (Native mode) and Firebase Auth (Email/Password) in Firebase Console
# 3. Create a GCS bucket for Firestore export/import if one does not exist
gsutil mb -p localgo-824dd -l asia-south1 gs://localgo-prod-backups
```

### 1.2 Export Production & Import into Staging
> **Important Notes:**
> - `gcloud firestore export` requires the Firebase **Blaze plan** and a Cloud Storage bucket in the **same region/location** as the Firestore database (e.g. `asia-south1`).
> - **If there are NO real users in production yet**, you may skip the export/import steps and start staging completely empty (`APP_SEED_ENABLED=false`), creating fresh test accounts directly in staging.

```bash
# Export production Firestore (read-only snapshot; requires Blaze plan + same-region GCS bucket)
gcloud firestore export gs://localgo-prod-backups/staging-seed-$(date +%Y%m%d) \
  --project=localgo-824dd

# Grant staging service account read access to the backup bucket if needed, then import into staging
gcloud firestore import gs://localgo-prod-backups/staging-seed-$(date +%Y%m%d) \
  --project=localgo-staging
```

### 1.3 Run All Four Migrations on Staging (Dry-Run First, Then `--apply`)
Always unset live credential env vars for `localgo-824dd` and point `FIREBASE_CREDENTIALS_PATH` to a staging service account key stored outside the repo (e.g. `~/.localgo/staging-sa.json`).
```bash
cd scripts
npm install
export FIREBASE_CREDENTIALS_PATH="$HOME/.localgo/staging-sa.json"

# 1. Booking OTP secrets
node migrate-booking-otp-secrets.mjs
node migrate-booking-otp-secrets.mjs --apply --project=localgo-staging

# 2. Provider private fields (email, phone, exact coords, address, upiId)
node migrate-provider-private-fields.mjs
node migrate-provider-private-fields.mjs --apply --project=localgo-staging

# 3. Booking private contact fields (customerPhone, address -> bookings/{id}/private/contact)
node migrate-booking-contact-private.mjs
node migrate-booking-contact-private.mjs --apply --project=localgo-staging

# 4. Mark legacy DataSeeder demo providers with isDemo=true
node mark-demo-providers.mjs
node mark-demo-providers.mjs --apply --project=localgo-staging
```

### 1.4 Deploy Rules & Indexes to Staging and Verify Every Query
```bash
firebase deploy --only firestore:rules,firestore:indexes --project=localgo-staging

# Verify every backend query against staging (refuses PROD_PROJECT_IDS)
STAGING_PROJECT_ID=localgo-staging FIREBASE_CREDENTIALS_PATH="$HOME/.localgo/staging-sa.json" \
  node scripts/verify-indexes-staging.mjs
```

### 1.5 Staging Backend & Frontend Smoke Test
- **Staging Backend (Render)**:
  - Set `APP_FIREBASE_PROJECT_ID=localgo-staging`
  - Set `APP_CORS_ALLOW_PREVIEW=true` (required so Vercel preview URLs `https://*.vercel.app` can call the staging backend), OR set `CORS_ALLOWED_ORIGINS` to the exact comma-separated staging frontend origins.
  - Set `APP_SEED_ENABLED=false`, `APP_DEMO_VISIBLE=false`, `DEV_OTP_LOGGING=false`.
- **Smoke Test**:
  - `curl -f https://<staging-backend>/actuator/health` -> `{"status":"UP"}`
  - `curl -f https://<staging-backend>/api/services` -> `200`
  - Sign up a test customer + provider on staging frontends, approve provider in staging admin-app, complete 1 booking + payment + review.

---

## 2. Production Rollout Order (Solving Auto-Deploy Coupling)

Because backend dual-read/dual-write, Firestore migrations, `firestore.rules`, and frontend changes are coupled, **auto-deploys must be paused BEFORE merging to `main`**.

### Step 0: Disable Auto-Deploys (Manual Console Action — YOU ONLY)
1. **Render Dashboard**:
   - Open the `localgo-services` web service -> **Settings** -> **Build & Deploy** -> set **Auto-Deploy** to **No**.
2. **Vercel Dashboard** (repeat for `customer-app`, `provider-app`, `admin-app`):
   - Open Project -> **Settings** -> **Git** -> **Ignored Build Step** -> set to **Custom** with command `exit 0` (this skips automatic builds on `main` push until you set it back to **Automatic** in Step 7).

### Step 1: Merge PR to `main`
- Merge the tested branch into `main` only after Step 0 is confirmed.

### Step 2: Backup & Enable PITR (Manual Console / CLI — YOU ONLY)
```bash
gcloud firestore export gs://localgo-prod-backups/pre-rollout-$(date +%Y%m%d-%H%M) \
  --project=localgo-824dd
```
- In **GCP Console -> Firestore -> Backups / Point-in-time recovery**, verify **PITR** is enabled.
- **Rollback**: `gcloud firestore import gs://localgo-prod-backups/pre-rollout-... --project=localgo-824dd`.

### Step 3: Set Required Environment Variables on Render (Manual Console — YOU ONLY)
Set all required variables in Render Dashboard -> **Environment** (see Section 3 table below). Specifically verify:
- `CORS_ALLOWED_ORIGINS=https://<customer-domain>.vercel.app,https://<provider-domain>.vercel.app,https://<admin-domain>.vercel.app` (comma-separated exact origins, no trailing slash)
- `APP_CORS_ALLOW_PREVIEW=false`
- `APP_SEED_ENABLED=false`
- `APP_DEMO_VISIBLE=false`
- `DEV_OTP_LOGGING=false`
- `ADMIN_BOOTSTRAP_EMAIL` / `ADMIN_BOOTSTRAP_PASSWORD` (only if bootstrapping a new admin; existing admin docs are untouched)
- **Rollback**: Revert env var values in Render Dashboard and redeploy.

### Step 4: Deploy Backend Manually on Render (Manual Console — YOU ONLY)
- In Render Dashboard -> **Manual Deploy** -> **Deploy latest commit**.
- Wait for `/actuator/health` -> `200 {"status":"UP"}` and `/api/services` -> `200`.
- The backend supports dual-read/dual-write for both legacy and migrated Firestore shapes during this window.
- **Rollback**: Render Dashboard -> **Events / Deploys** -> **Rollback to previous healthy deploy**.

### Step 5: Run All Four Migrations Against Production (Dry-Run First)
```bash
cd scripts
export FIREBASE_CREDENTIALS_PATH="$HOME/.localgo/prod-sa.json"

node migrate-booking-otp-secrets.mjs
node migrate-booking-otp-secrets.mjs --apply --project=localgo-824dd

node migrate-provider-private-fields.mjs
node migrate-provider-private-fields.mjs --apply --project=localgo-824dd

node migrate-booking-contact-private.mjs
node migrate-booking-contact-private.mjs --apply --project=localgo-824dd

node mark-demo-providers.mjs
node mark-demo-providers.mjs --apply --project=localgo-824dd
```
- **Rollback**: Scripts write additive/migrated subdocuments (`secrets/otp`, `private/contact`, `provider_private`) and mark `isDemo=true`; restore from Step 2 backup if needed.

### Step 6: Deploy Firestore Rules & Indexes (AFTER Migrations Complete)
```bash
firebase deploy --only firestore:rules,firestore:indexes --project=localgo-824dd
```
- **Rollback**: `git checkout <prev-commit> -- firestore.rules firestore.indexes.json && firebase deploy --only firestore:rules,firestore:indexes --project=localgo-824dd`.

### Step 7: Deploy All Three Vercel Frontends Manually (Manual Console / CLI — YOU ONLY)
- In Vercel Dashboard -> **Settings -> Git -> Ignored Build Step**, change back from `exit 0` to **Automatic** for `customer-app`, `provider-app`, and `admin-app`.
- Trigger a manual production redeploy for each of the three projects (confirm `VITE_USE_EMULATORS` is NOT set and `VITE_API_BASE_URL` points to Render).
- Re-enable Render **Auto-Deploy -> Yes** once verified.
- **Rollback**: Vercel Dashboard -> **Deployments** -> **Promote to Production** on the previous healthy deployment.

---

## 2.5 Zero-Downtime Firebase Service Account Key Rotation (Manual Console — YOU ONLY)
If you ever need to replace/rotate the Firebase service account key on Render without downtime:
1. **Generate the new key first**: In GCP Console / Firebase Console -> **Project Settings -> Service Accounts -> Generate new private key** (do **not** delete the old key yet!).
2. **Update Render Secret File**: In Render Dashboard -> `localgo-services` -> **Environment -> Secret Files**, replace the `/etc/secrets/*.json` file (e.g. `/etc/secrets/firebase-service-account.json`) with the new JSON content (or update `FIREBASE_CREDENTIALS_JSON`).
3. **Manual Deploy & Verify**: Trigger **Manual Deploy** on Render. Confirm `/actuator/health` returns `200 {"status":"UP"}` and `/api/services` returns `200`.
4. **Delete the old key**: Only after the new Render deployment is healthy and serving traffic, return to GCP Console -> **IAM & Admin -> Service Accounts -> Keys** and delete the old key ID.

### Step 8: Production Smoke Test & Go/No-Go Checklist
- [ ] `GET /actuator/health` returns `200 {"status":"UP"}` (no details leaked)
- [ ] `GET /api/e2e/otp` returns `401` (not registered in production)
- [ ] `GET /api/providers/nearby` returns NO demo providers (`isDemo=true` excluded) and NO exact `address`/`upiId`/`email`/`phone`
- [ ] Customer login + nearby discovery + booking creation works
- [ ] Provider login + `REQUESTED` booking hides phone & exact address; `ACCEPTED` reveals contact
- [ ] Admin login + dashboard + review moderation works
- [ ] External uptime ping (UptimeRobot / cron-job.org) configured for `GET /actuator/health` every 10-14 min

---

## 3. Render Backend Environment Variable Reference

| Variable | Default | Missing Behavior in Prod |
|---|---|---|
| `FIREBASE_CREDENTIALS_PATH` / `FIREBASE_CREDENTIALS_JSON` | *(none)* | **FAILS** startup (`IllegalStateException` in `FirebaseConfig`) |
| `APP_FIREBASE_PROJECT_ID` | `localgo-824dd` | Defaults to `localgo-824dd` |
| `CORS_ALLOWED_ORIGINS` | *(empty)* | **WARNS** at startup (`CorsConfig`) & **blocks browser calls** from Vercel |
| `APP_CORS_ALLOW_PREVIEW` | `false` | Vercel preview URLs (`*.vercel.app`) blocked unless `true` |
| `APP_SEED_ENABLED` | `false` | Safe default; must stay `false` in prod |
| `APP_DEMO_VISIBLE` | `false` | Safe default; demo providers hidden unless `true` |
| `DEV_OTP_LOGGING` | `false` | Safe default; OTPs never logged in prod |
| `BREVO_API_KEY` / `RESEND_API_KEY` / `MAIL_USERNAME`+`MAIL_PASSWORD` | *(empty)* | **SILENTLY MISBEHAVES** (OTP emails fail to send if all unset) |
| `ADMIN_BOOTSTRAP_EMAIL` / `ADMIN_BOOTSTRAP_PASSWORD` | *(empty)* | Skips admin bootstrap safely (logs info) |
| `APP_DISPATCH_ENABLED` | `false` | Scheduler stays off (safe default) |
| `APP_STUCK_MONITOR_ENABLED` | `false` | Scheduler stays off (safe default) |
| `APP_PROVIDER_STATS_ENABLED` | `false` | Scheduler stays off (safe default) |
| `APP_BOOKING_MAX_EXTRA_PAISE` | `5000000` | Uses ₹50,000 cap default |
| `APP_BOOKING_MAX_CONCURRENT_REQUESTED` | `3` | Uses max 3 concurrent REQUESTED bookings default |
| `APP_BOOKING_MAX_CANCELLATIONS_24H` | `5` | Uses max 5 cancellations / 24h default |
| `APP_BOOKING_CONTACT_GRACE_SECONDS` | `86400` | Uses 24h contact access grace after `COMPLETED` |
| `APP_PRESENCE_TTL_SECONDS` | `150` | Uses 150s server-side presence TTL |
| `APP_PAYMENT_UTR_REGEX` | `^[A-Za-z0-9]{12}$` | Uses 12-char alphanumeric UTR validation |
