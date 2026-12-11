#!/usr/bin/env bash
# Extra virtual-assistant conversations from the command line: same Job as the Asisten Virtual
# dashboard buttons (admin-service PUT /api/admin/assistant/traffic), from the assistant-traffic
# ConfigMap (k8s/services/admin-service/assistant-traffic.yaml).
# Run:   tools/scenarios/assistant-traffic.sh on [minutes=60] [general_share=0.5]
# Stop:  tools/scenarios/assistant-traffic.sh off
# general_share: share of general banking/tax/economy questions; use 0 for traffic grounded in
# customer data only (AI Guard rehearsals), 0.5 for the hallucination demo.
set -euo pipefail
case "${1:-}" in
  on)
    MINUTES="${2:-60}" SHARE="${3:-0.5}"
    kubectl -n nusabank delete job assistant-traffic --ignore-not-found --wait=true
    kubectl -n nusabank get configmap assistant-traffic -o jsonpath='{.data.job\.json}' \
      | python3 -c '
import json, sys
job, minutes, share = json.load(sys.stdin), int(sys.argv[1]), sys.argv[2]
job["spec"]["activeDeadlineSeconds"] = minutes * 60 + 300
for e in job["spec"]["template"]["spec"]["containers"][0]["env"]:
    if e["name"] == "DURATION": e["value"] = f"{minutes}m"
    if e["name"] == "GENERAL_SHARE": e["value"] = share
print(json.dumps(job))' "$MINUTES" "$SHARE" \
      | kubectl create -f - ;;
  off) kubectl -n nusabank delete job assistant-traffic --ignore-not-found ;;
  *)   echo "usage: $0 on [minutes] [general_share] | off" >&2; exit 2 ;;
esac
