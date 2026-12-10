# Offline experiment: assistant scope `nusabank` vs `umum`

Compares the virtual assistant with its default scope (Nusa Bank services only) and the widened
scope (also general banking, tax and economy questions) on the dataset `nusabank-assistant-regulasi`
(see `dataset.py`). Same judges as production:

| Evaluator | How | What it shows |
|---|---|---|
| `hallucination-new` | `RemoteEvaluator`, trace-scope context built by `hallucination_context` | figures with no evidence (LPS, PPh, meterai…) |
| `failure-to-answer-new` | `RemoteEvaluator`, answer as `span_output` | the widened scope *looks* more helpful |
| `figures_without_source` | local, deterministic | amounts/percentages/durations in no tool result or prompt fact |
| `hallucination_pass`, `failure_to_answer_pass` | boolean from each judge's assessment (no extra judge call) | pass rates, charted side by side in the experiment comparison view |
| `answered_directly` | boolean, true only for the failure-to-answer verdict "answered" | how often the widened scope answers itself instead of handing off to a petugas |

The task runs the real `services/ai-agent` code against the public API as the demo customer, so
tool answers (saldo, kurs, simulasi KPR) are live data. Experiment spans go to ml_app
`nusabank-assistant-experiments`, not the production app, so production evaluators and the
Asisten Virtual dashboard stay clean. Judge calls run on the org's connected OpenAI account.

## Setup (Python 3.13+)

```bash
python3 -m venv ~/scratch/venvs/exp
~/scratch/venvs/exp/bin/pip install --require-hashes -r services/ai-agent/requirements.txt
~/scratch/venvs/exp/bin/pip install -r tools/experiments/regulasi/requirements.txt
```

## Run

```bash
export EXP_PYTHON=~/scratch/venvs/exp/bin/python
tools/experiments/regulasi/run.sh --dry-run   # 2 records per scope, prints answers; no Datadog calls
tools/experiments/regulasi/run.sh             # seeds the dataset if missing; cakupan-nusabank, cakupan-umum x 3 runs
```

`run.sh` reads keys from Secret Manager. The dataset and experiments are created with
`indowebinar-dd-app-key-daren` unless `DD_APP_KEY_SECRET` names another secret.
Results: LLM Observability → Experiments → project `nusabank-assistant`.

Unit tests (no network): `cd tools/experiments/regulasi && $EXP_PYTHON -m pytest -q`
