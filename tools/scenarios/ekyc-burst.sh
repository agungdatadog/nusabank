#!/usr/bin/env bash
# Sends N account-opening e-KYC submissions (default 20) through the public API, ~3 s apart, so NIK,
# birth date and mother's maiden name show up in auth-service logs on cue while
# customer-detail-logging.sh is on. Synthetic applicants (Jakarta Selatan NIK prefix 3174), same shape
# as the load generator's onboarding journey; they count in the onboarding funnel like its traffic.
# Run:   tools/scenarios/ekyc-burst.sh [count]
set -euo pipefail
N="${1:-20}"
BASE="${NUSABANK_BASE_URL:-https://136-69-32-40.sslip.io}"
UA="nusabank-ep3-check/1.0"
applicant() {
  python3 - <<'PY'
import json, random
mothers = ["Sri Wahyuni", "Siti Aminah", "Endang Lestari", "Rina Marlina", "Dewi Sartika", "Nur Hasanah", "Yuliani Putri", "Kartini Rahayu"]
y, m, d = random.randint(1970, 2002), random.randint(1, 12), random.randint(1, 28)
print(json.dumps({"product_type": "SAVINGS", "full_name": "Calon Nasabah", "email": f"calon{random.randint(0, 999999)}@mail.example",
                  "phone": f"+62812{random.randint(10_000_000, 99_999_999)}"}))
print(json.dumps({"nik": f"3174{random.randint(1, 10):02d}{d:02d}{m:02d}{y % 100:02d}{random.randint(1, 9999):04d}",
                  "birth_date": f"{y}-{m:02d}-{d:02d}", "mother_maiden_name": random.choice(mothers)}))
PY
}
for i in $(seq 1 "$N"); do
  { read -r start; read -r ekyc; } < <(applicant)
  app=$(curl -fsS -A "$UA" -H 'Content-Type: application/json' -X POST "$BASE/api/onboarding/applications" -d "$start" \
    | python3 -c 'import json,sys; print(json.load(sys.stdin)["id"])') || { echo "e-KYC $i/$N: start failed"; continue; }
  code=$(curl -sS -o /dev/null -w '%{http_code}' -A "$UA" -H 'Content-Type: application/json' -X POST \
    "$BASE/api/onboarding/applications/$app/ekyc" -d "$ekyc")
  echo "e-KYC $i/$N: HTTP $code"
  sleep 3
done
