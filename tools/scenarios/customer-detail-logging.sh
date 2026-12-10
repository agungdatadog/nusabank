#!/usr/bin/env bash
# Demo scenario (OFF by default): auth-service logs customers' personal data (name, phone, email,
# address on login/profile; NIK, birth date, mother's maiden name on e-KYC) under "customer.*".
# Sensitive Data Scanner finds it (group "Nusa Bank - Data Nasabah"); the dashboard
# "[Nusa Bank] Perlindungan Data Nasabah" then redacts it in Datadog, then at the Agent.
# Same switch as the dashboard's button 0 (admin-service PUT /api/admin/diagnostics/customer-detail-logging).
# Run:   tools/scenarios/customer-detail-logging.sh on
# Stop:  tools/scenarios/customer-detail-logging.sh off
# Either way is a rolling restart of auth-service (~1 min), recorded as a deployment in Change Tracking.
# e-KYC is rare in the load mix (~20/hour): tools/scenarios/ekyc-burst.sh adds some on cue.
set -euo pipefail
case "${1:-}" in
  on)  kubectl -n nusabank set env deployment/auth-service LOG_CUSTOMER_DETAILS=true ;;
  off) kubectl -n nusabank set env deployment/auth-service LOG_CUSTOMER_DETAILS- ;;
  *)   echo "usage: $0 on|off" >&2; exit 2 ;;
esac
kubectl -n nusabank rollout status deployment/auth-service --timeout=5m
