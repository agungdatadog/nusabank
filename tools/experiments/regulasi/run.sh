#!/usr/bin/env bash
# Runs the regulasi experiment with keys from Secret Manager (nothing is printed).
#   tools/experiments/regulasi/run.sh --dry-run
#   tools/experiments/regulasi/run.sh               # seed dataset if missing, 2 scopes x 3 runs
# DD_APP_KEY_SECRET selects whose app key creates the dataset and experiments (default: your own).
set -euo pipefail
here="$(cd "$(dirname "$0")" && pwd)"
PY="${EXP_PYTHON:-python3}"
export DD_API_KEY="$(gcloud secrets versions access latest --secret=indowebinar-dd-api-key)"
export DD_APP_KEY="$(gcloud secrets versions access latest --secret="${DD_APP_KEY_SECRET:-indowebinar-dd-app-key-daren}")"
export ANTHROPIC_API_KEY="$(gcloud secrets versions access latest --secret=indowebinar-anthropic-api-key)"
export DEMO_CUSTOMER_PASSWORD="$(gcloud secrets versions access latest --secret=indowebinar-demo-customer-password)"
base="${NUSABANK_BASE_URL:-https://136-69-32-40.sslip.io}"
for s in ACCOUNT PAYMENT LOAN BILLER REWARDS; do export "${s}_SERVICE_URL=$base"; done
# python.org builds ship without a CA store; use certifi's.
export SSL_CERT_FILE="${SSL_CERT_FILE:-$("$PY" -c 'import certifi; print(certifi.where())')}"
exec "$PY" "$here/run.py" "$@"
