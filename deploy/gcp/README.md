# Google Cloud Free-Tier Deployment Guide (Cloud Run Jobs + Gemini Free Tier)

This guide deploys `oss-maintainer-agent` as a scheduled **read-only, dry-run** Cloud Run Job within Google Cloud's Always Free tier and Gemini API Free Tier.

## Cost Separation Principle ($0 Guardrail)

To guarantee **$0 LLM spend**, keep **two cleanly separated concerns**:

1. **LLM API Key Project (UNBILLED):** Create `GOOGLE_API_KEY` inside a Google AI Studio / GCP project that has **no Cloud Billing account linked** and only `generativelanguage.googleapis.com` enabled. Google enforces free-tier limits automatically and cannot bill LLM tokens.
2. **Cloud Run Execution Project (Always Free):** Run the Cloud Run Job (~3,600 vCPU-s/month = **~2%** of the 180,000 vCPU-s Always Free allowance) + 1 Cloud Scheduler job (1 of 3 Always Free jobs/month), storing `GOOGLE_API_KEY` in Secret Manager (`osm-google-api-key`).

> **Note (2026-11-16 Google Cloud policy):** New $300 Welcome Free Trial credits do **not** cover Vertex AI / Gemini API usage. Use the unbilled Gemini API Free Tier key above unless you have confirmed eligible GCP credits for Vertex AI.

## Prerequisites (Operator / Owner Gated Steps)

1. Confirm required APIs are enabled on your Cloud Run project (`run.googleapis.com`, `cloudbuild.googleapis.com`, `artifactregistry.googleapis.com`, `cloudscheduler.googleapis.com`, `secretmanager.googleapis.com`).
2. Create a least-privilege service account (`SERVICE_ACCOUNT`) with only `roles/secretmanager.secretAccessor` on the required secrets and `roles/run.invoker` for Cloud Scheduler.
3. Store your unbilled Gemini Free Tier key in Secret Manager as `osm-google-api-key` (never commit keys to git).
4. **Register a dedicated least-privilege GitHub App** (recommended over PATs — zero long-lived tokens, automatic per-operation permission downscoping, `5,000 req/hr` API quota):
   - Organization Settings → Developer settings → GitHub Apps → **New GitHub App**
   - **Name**: `oss-maintainer-agent` (or org-unique slug), **Homepage URL**: `https://github.com/AIKitLLC/oss-maintainer-agent`, **Webhook**: **Unchecked (disabled)**
   - **Repository permissions** (strict least-privilege; never `Administration`, `Workflows`, or `Secrets`):
     - `Metadata`: **Read-only**
     - `Issues`: **Read & write** (downscoped at runtime to `AIKitLLC/oss-maintainer-agent` only)
     - `Contents`: **Read & write** (downscoped at runtime to `AIKitLLC/embabel-agent` branches only)
     - `Pull requests`: **Read & write** (downscoped at runtime to `AIKitLLC/embabel-agent` only; merge stays human)
     - `Actions`: **Read-only**
   - **Install on**: **Only select repositories** → `AIKitLLC/oss-maintainer-agent` and `AIKitLLC/embabel-agent` ONLY.
   - Generate a Private Key (`.pem`) and store in Secret Manager as `osm-github-app-id`, `osm-github-app-installation-id`, and `osm-github-app-private-key`.
5. **Optional `$0` GitHub-native cache & triage history (`triage-state` orphan branch):**
   - Enable `OSM_PERSIST_STATE=true` and `OSM_STATE_BRANCH=triage-state` on the Cloud Run Job.
   - The agent persists redacted `cache/classifications.json`, `history/latest.json`, and bounded `history/runs.jsonl` on the dedicated orphan branch `triage-state` (`AIKitLLC/oss-maintainer-agent` only; `main` is never touched), cutting warm-run Cloud Run duration and LLM calls by ~90%+.

## Step-by-Step Deployment

Set your project variables locally:

```bash
export PROJECT_ID="your-cloud-run-project-id"
export REGION="us-central1"
export SERVICE_ACCOUNT="osm-triage-sa@${PROJECT_ID}.iam.gserviceaccount.com"
export IMAGE="${REGION}-docker.pkg.dev/${PROJECT_ID}/oss-maintainer/oss-maintainer-agent:latest"
```

### 1. Build and push the container image

```bash
gcloud builds submit . \
  --project="${PROJECT_ID}" \
  --region="${REGION}" \
  --tag="${IMAGE}" \
  --quiet
```

### 2. Render and apply the Cloud Run Job manifest

```bash
sed \
  -e "s|PROJECT_ID|${PROJECT_ID}|g" \
  -e "s|REGION|${REGION}|g" \
  -e "s|SERVICE_ACCOUNT|${SERVICE_ACCOUNT}|g" \
  deploy/gcp/cloud-run-job.yaml > /tmp/oss-maintainer-job.yaml

gcloud run jobs replace /tmp/oss-maintainer-job.yaml \
  --project="${PROJECT_ID}" \
  --region="${REGION}" \
  --quiet
```

### 3. Run one manual dry-run execution to verify logs

```bash
gcloud run jobs execute oss-maintainer-triage \
  --project="${PROJECT_ID}" \
  --region="${REGION}" \
  --wait \
  --quiet
```

### 4. Schedule every 30 minutes (Cloud Scheduler Always Free — 1 of 3 jobs)

```bash
gcloud scheduler jobs create http oss-maintainer-triage-daily \
  --project="${PROJECT_ID}" \
  --location="${REGION}" \
  --schedule="*/30 * * * *" \
  --time-zone="Etc/UTC" \
  --uri="https://${REGION}-run.googleapis.com/apis/run.googleapis.com/v1/namespaces/${PROJECT_ID}/jobs/oss-maintainer-triage:run" \
  --http-method=POST \
  --oauth-service-account-email="${SERVICE_ACCOUNT}" \
  --max-retry-attempts=0 \
  --quiet
```

### 5. Artifact Registry storage hygiene (Always Free `0.5 GB` cap)

Keep only the latest 2 digests (`latest` + 1 rollback) after deploys:

```bash
gcloud artifacts docker images list "${IMAGE%:*}" --include-tags --sort-by="~UPDATE_TIME"
# Delete untagged digests older than the newest 2:
gcloud artifacts docker images delete "${IMAGE%:*}@sha256:<OLD_DIGEST>" --quiet
```

## Emergency Kill Switch

To halt the job immediately without redeploying:

```bash
gcloud run jobs execute oss-maintainer-triage \
  --project="${PROJECT_ID}" \
  --region="${REGION}" \
  --update-env-vars="OSM_KILL=1" \
  --quiet
```

Or pause the Cloud Scheduler job.
