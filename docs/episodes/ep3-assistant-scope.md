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
