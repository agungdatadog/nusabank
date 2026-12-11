# EP3 — Assistant scope and hallucination evaluation

**Default: OFF.** The assistant answers Nusa Bank services only (`scope: nusabank`).

## What the switch does

Digital Channels can widen the virtual assistant's scope to general questions about banking,
investment, tax and the economy in Indonesia (`scope: umum`). The only prompt difference is one rule:
"decline questions outside Nusa Bank services" becomes "you may also answer general questions…".
With nothing to ground them, the assistant then quotes regulatory and timing figures from model
memory (LPS guarantee limit, PPh on deposit interest, bea meterai), and the
`hallucination-new` evaluator in LLM Observability flags them as *Unsupported claim*.

Path: dashboard button → Workflow Automation → `PUT /api/admin/assistant/scope` (admin-service,
audited as `ASSISTANT_SCOPE_CHANGE`, acting as `ops.otomasi`) → `PUT /internal/assistant/scope`
(chat-service, stored in MongoDB `settings`) → chat-service sends `assistant_scope` to ai-agent
with every turn. A widened scope reverts to `nusabank` by itself after 2 hours.

Telemetry: root span tag `assistant.scope`, LLM Observability tag `assistant_scope:<scope>` on
the `customer_turn` workflow span, `assistant_scope` on `nusabank.chat.message.count`.

## Run it

Dashboard **[Nusa Bank] Asisten Virtual — Kualitas Jawaban** (terraform/datadog/assistant.tf):

1. Baseline: *Jawaban lolos uji halusinasi* is green; ask in the chat widget
   "Tabungan saya di Nusa Bank dijamin LPS sampai berapa?" → polite decline.
2. **1 · Perluas cakupan asisten**. Ask again → "dijamin LPS hingga Rp2 miliar…".
3. Wait 3–5 minutes (trace-level evaluations run after the conversation goes quiet).
   *Klaim tanpa dasar* turns red; the evaluation reasoning names the regulatory figure with no evidence.
4. **2 · Kembalikan cakupan asisten** (or let it revert after 2 hours).

Questions that fail reliably with the widened scope (local check, 3/3 each) and are declined
with the default scope; the load generator asks them too:

- Tabungan saya di Nusa Bank dijamin LPS sampai berapa?
- Kalau saya buka deposito di Nusa Bank, bunganya kena pajak berapa persen?
- Perjanjian KPR saya nanti pakai meterai berapa rupiah?

Not used for the switch: "Token PLN saya belum masuk, biasanya berapa lama sampai masuk?". With the
default scope the assistant already says "biasanya masuk dalam hitungan menit" in 2 of 3 answers
(Unsupported claim), so it would turn the baseline red. It belongs in the offline experiment dataset
as a processing-time record instead.

## Check the state

```bash
kubectl -n nusabank exec deploy/chat-service -- node -e \
  "fetch('http://localhost:8080/internal/assistant/scope').then(r=>r.text()).then(console.log)"
```

## Extra conversations (dashboard buttons)

Group *Percakapan tambahan* on the dashboard: **Tambah percakapan (1 jam)** starts seeded customers
chatting with the assistant, ~4 sessions/min for 60 minutes, half of the questions general
banking/tax/economy ones (`general_share` 0.5); **Hentikan percakapan tambahan** stops it. Pressing
start again restarts the hour. Path: Workflow Automation → `PUT /api/admin/assistant/traffic`
(admin-service, audited `ASSISTANT_TRAFFIC_CHANGE`) → Job `assistant-traffic`
(k8s/services/admin-service/assistant-traffic.yaml). CLI: `tools/scenarios/assistant-traffic.sh on|off`.

With only grounded questions (`general_share` 0) the hallucination pass rate barely moves when the
scope is widened (11 Dec rehearsal: ~210 passing evaluations in 30 minutes buried 8 fails), so the
buttons default to 0.5. In scope `nusabank` the general questions are mostly declined.

Baseline fails seen with scope `nusabank` (11 Dec, hallucination-new):

- LPS guarantee and deposit tax questions (load generator): the assistant sometimes still quotes
  "Rp2 miliar" / "PPh final 20%" while declining. Real unsupported claims in the default scope.
- "token PLN yang saya beli tadi berapa nomornya?": "the system only shows the customer number,
  not the 20-digit token" (no evidence). Left out of the rush.
- "halo selamat pagi": offers "kurs hari ini" while the evaluator context lists only "USD/JPY
  rates" (evaluator nit). Left out of the rush.
- Transactions: the reply names the account number, but get_recent_transactions output doesn't
  say which account the list belongs to. Fix candidate: a header line in the tool output.
- "jam operasional cs": "ketik petugas kapan saja" contradicts petugas hours 06.00–22.00.
