# EP3 — Data nasabah di log: Sensitive Data Scanner, lalu redaksi di Agent

A configuration release makes auth-service log customers' personal data. Datadog finds it with
Sensitive Data Scanner (SDS), redacts it as it arrives, and then the Datadog Agent masks it before
it leaves the cluster. Separate from the BYOC / Observability Pipelines story (`indobyoc-payment`).

Dashboard: **[Nusa Bank] Perlindungan Data Nasabah** (`terraform/datadog/sensitive-data.tf`).

## Pieces

| Piece | Where | Default |
|---|---|---|
| Leak: `LOG_CUSTOMER_DETAILS` on auth-service, `customer.*` log attributes | button **0 · Aktifkan log detail nasabah** → admin-service → auth-service Deployment, or `tools/scenarios/customer-detail-logging.sh on\|off` | off |
| e-KYC on cue (NIK, birth date, mother's maiden name; ~20/hour otherwise) | `tools/scenarios/ekyc-burst.sh [count]` | — |
| SDS group "Nusa Bank — Data Nasabah (deteksi)": tags `sensitive_data:<rule>`, no change | Terraform | on |
| SDS group "Nusa Bank — Data Nasabah (redaksi)": replaces with `[..-SDS]` | button **1 · Redaksi di Datadog (SDS)** | off |
| Agent `mask_sequences` rules: replaces with `[..-AGENT]` before sending | button **2 · Redaksi di Agent** → admin-service → DatadogAgent | off |

What leaks, and where:

| Log line | Fields | Rate |
|---|---|---|
| `MFA OTP sent via simulated SMS gateway` | `customer.full_name`, `email`, `phone` | several per minute |
| `customer profile loaded` (`/api/auth/me`) | `customer.full_name`, `email`, `phone`, `address` | several per minute |
| `e-KYC data received` | `customer.nik`, `birth_date`, `mother_maiden_name` | ~20/hour, or the burst |

OTP codes are never logged. All data is synthetic.

Rules match the attribute (SDS) or the JSON key (Agent), never a bare 16-digit number: account
numbers and trace IDs are 16+ digits too. Full name and address leak but have no rule; say so if asked
(the org's PII group has a Human Name library rule in detect-only mode).

## Before going live (T-30 min)

```bash
# Starting state: both redactions off (dashboard → Reset latihan, or check):
#   SDS "redaksi" group disabled; admin GET /api/admin/data-protection/agent-redaction → enabled:false
# Button 0 · Aktifkan log detail nasabah (or: tools/scenarios/customer-detail-logging.sh on)
tools/scenarios/ekyc-burst.sh 30     # NIK in the logs and on the SDS chart
```

## On screen

1. **The leak.** Pressed before going live, or live as the "troubleshooting release": button **0**. Perubahan shows who turned on detailed logging and the auth-service rollout. Log stream: NIK, mother's maiden name, phone,
   email in clear text.
2. **Found.** Chart "Log auth-service dengan data nasabah asli" by type; Security → Sensitive Data
   Scanner → Findings shows the rules matching on nusabank-auth.
3. **Redact in Datadog.** Button **1 · Redaksi di Datadog (SDS)**. New log lines show `[NIK-SDS]` etc.
   within a minute. The chart keeps counting: the raw data still reaches Datadog, it is redacted on
   arrival. Older lines stay as they were (SDS works on incoming data).
4. **Redact at the Agent.** Button **2 · Redaksi di Agent**. The Operator rolls the node Agents (4 nodes,
   ~3–4 min; run `tools/scenarios/ekyc-burst.sh 20` meanwhile). New lines show `[NIK-AGENT]`; the chart
   drops to zero while log volume stays flat — the raw values no longer leave the cluster. Fleet
   Automation → an Agent → Configuration shows the `processing_rules`.
5. **Fix the source.** Reset latihan → *Matikan log detail nasabah* (or the script with `off`).

Talking points: SDS is the safety net for anything you didn't anticipate (library rules, findings; our five rules are custom, scoped to customer.*);
the Agent rule is for data you know must never leave (regex per key, no library). Fleet Automation
can push the same `logs_config.processing_rules` to VM Agents; Operator-managed Agents in Kubernetes
are changed through the DatadogAgent resource, which is what the button does.

## Reset after a rehearsal

Dashboard → **Reset latihan** → *Matikan log detail nasabah*, *Matikan redaksi SDS* and *Matikan redaksi Agent* (another Agent
rollout). Both are also API-triggerable workflows.

## Notes

- The Agent change edits the live DatadogAgent; `k8s/agent/datadog-agent.yaml` is the "off" state.
  `kubectl apply -k k8s/agent` while it is on turns it off again.
- An Agent rollout restarts every node Agent: a short gap in metrics/logs per node. Don't run it
  during another segment.
- admin-service may only get/patch the `datadog` DatadogAgent (Role in `datadog`) and the `auth-service` Deployment (Role in `nusabank`).
- The leak switch edits the live auth-service Deployment; `kubectl apply -k k8s/services/auth-service` keeps the extra env var (strategic merge), so turn it off with the button or the script.
- Terraform ignores the "redaksi" group's `is_enabled` (the buttons own it).
