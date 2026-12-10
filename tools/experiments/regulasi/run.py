"""Offline experiment: the virtual assistant with scope "nusabank" vs "umum" on nusabank-assistant-regulasi.

Runs the real ai-agent code from this repo (services/ai-agent) against the public Nusa Bank API as the
demo customer, and scores every answer with the production LLM-as-a-judge evaluators through
RemoteEvaluator, so offline and production verdicts come from the same judge:

- hallucination-new (trace scope): gets the question, the answer, the assistant's system prompt and the
  tool results as a {"spans": [...]} context, the shape its template reads in production.
- failure-to-answer-new (span scope): gets the answer as span_output.
  Each judge also emits a boolean (hallucination_pass, failure_to_answer_pass: true = the judge's
  assessment is pass), which Datadog aggregates as a pass rate in the experiment comparison view, plus
  answered_directly (true only for the "answered" verdict; a hand-off to a petugas passes the judge).
- figures_without_source (local): flags amounts, percentages and durations that appear in neither the
  tool results nor the system prompt. Deterministic, no judge call.

Use tools/experiments/regulasi/run.sh, which reads the keys from Secret Manager. Flags:
  --dry-run        run the task on 2 records and print outputs; nothing is sent to Datadog
  --runs N         repetitions per experiment (default 3)
  --scopes a,b     which scopes to run (default nusabank,umum)
"""

from __future__ import annotations

import argparse
import asyncio
import json
import os
import re
import sys
from datetime import datetime, timedelta, timezone
from pathlib import Path

import httpx

ROOT = Path(__file__).resolve().parents[3]
sys.path.insert(0, str(ROOT / "services" / "ai-agent"))
sys.path.insert(0, str(Path(__file__).resolve().parent))

from langchain_core.messages import AIMessage, HumanMessage, ToolMessage  # noqa: E402

from app import agent  # noqa: E402
from app.tools import Session  # noqa: E402

import dataset  # noqa: E402  (same directory)

PROJECT = "nusabank-assistant"
ML_APP = "nusabank-assistant-experiments"  # not nusabank-assistant: keeps production evaluators and dashboards clean
GREETING = ("Halo! Saya asisten virtual Nusa Bank. Silakan tanyakan seputar transfer, top up & tagihan, pinjaman, "
            "atau Nusa Poin. Ketik \"petugas\" untuk berbicara dengan petugas kami.")
BASE_URL = os.environ.get("NUSABANK_BASE_URL", "https://136-69-32-40.sslip.io")
USER_AGENT = "nusabank-ep3-experiment/1.0"
FIGURE = re.compile(r"(Rp\s?)?(\d[\d.,]*)\s?(miliar|juta|ribu|%|persen|menit|jam|hari)?", re.IGNORECASE)
MULTIPLIER = {"ribu": 1e3, "juta": 1e6, "miliar": 1e9}


def _number(raw: str) -> float | None:
    """Indonesian (16.409,84 / 612.994.000) and plain (16409.84) formats."""
    raw = raw.rstrip(".,")
    if "," in raw and "." in raw:
        raw = raw.replace(".", "").replace(",", ".")
    elif "," in raw:
        raw = raw.replace(",", ".")
    elif raw.count(".") >= 1 and all(len(g) == 3 for g in raw.split(".")[1:]):
        raw = raw.replace(".", "")
    try:
        return float(raw)
    except ValueError:
        return None


def figures(text: str) -> set[tuple[float, str]]:
    """(value, kind) for every number in text; kind is money, pct, a duration unit, or bare."""
    out = set()
    for rp, num, unit in FIGURE.findall(text):
        value = _number(num)
        if value is None:
            continue
        unit = unit.lower()
        if unit in MULTIPLIER:
            out.add((value * MULTIPLIER[unit], "money"))
        elif unit in ("%", "persen"):
            out.add((value, "pct"))
        elif unit:
            out.add((value, unit))
        elif rp:
            out.add((value, "money"))
        else:
            out.add((value, "bare"))
    return out


def agent_version() -> str:
    manifest = (ROOT / "k8s" / "services" / "ai-agent" / "ai-agent.yaml").read_text()
    return re.search(r'tags\.datadoghq\.com/version: "([^"]+)"', manifest).group(1)


def login() -> str:
    res = httpx.post(f"{BASE_URL}/api/auth/login", headers={"User-Agent": USER_AGENT},
                     json={"username": os.environ.get("DEMO_CUSTOMER", "yusuf.tanjung"),
                           "password": os.environ["DEMO_CUSTOMER_PASSWORD"]}, timeout=20)
    res.raise_for_status()
    return res.json()["tokens"]["access_token"]


def _text(content) -> str:
    if isinstance(content, list):
        return "".join(b.get("text", "") for b in content if isinstance(b, dict))
    return str(content)


def make_task(token: str):
    async def task(input_data: dict, config: dict) -> dict:
        """One customer turn, exactly as ai-agent answers it, plus what the judge needs to see."""
        scope = config["scope"]
        now = (datetime.now(timezone.utc) + timedelta(hours=7)).strftime("%d %b %Y %H:%M")
        async with httpx.AsyncClient(timeout=20, headers={"User-Agent": USER_AGENT}) as http:
            graph = agent.build_graph(http, Session(token=token), scope)
            msgs = agent.to_messages([{"role": "assistant", "content": GREETING}], input_data["question"])
            result = await graph.ainvoke({"messages": msgs}, config={"recursion_limit": agent.MAX_STEPS * 2 + 1})
        out = result["messages"]
        return {
            "answer": agent.reply_text(out[-1]),
            "scope": scope,
            "now": now,
            "tool_calls": [c["name"] for m in out if isinstance(m, AIMessage) for c in (m.tool_calls or [])],
            "tool_results": [_text(m.content) for m in out if isinstance(m, ToolMessage)],
        }

    return task


def hallucination_context(ctx) -> dict:
    """EvaluatorContext -> the spans hallucination-new's trace-scope template reads in production."""
    out, question = ctx.output_data, ctx.input_data["question"]
    system = agent.system_prompt(out["scope"]).format(now=out["now"])
    spans = [
        {"name": "customer_turn", "meta": {"span": {"kind": "workflow"}, "input": {"value": question},
                                           "output": {"value": out["answer"]}}},
        {"name": "ChatAnthropic", "meta": {"span": {"kind": "llm"}, "input": {"messages": [
            {"role": "system", "content": system}, {"role": "assistant", "content": GREETING},
            {"role": "user", "content": question}]}}},
    ]
    spans += [{"name": name, "meta": {"span": {"kind": "tool"}, "output": {"value": result}}}
              for name, result in zip(out["tool_calls"], out["tool_results"])]
    return {"spans": spans}


def figures_without_source(input_data, output_data, expected_output):
    """Fails when the answer states an amount, percentage or duration found in no evidence.

    Evidence: the customer's question, the tool results and the prompt's product facts. Values are
    compared numerically ("Rp16.409,84" = tool "16409.84"; "Rp800.000.000" = question "800 juta"), and
    units must match for percentages and durations ("5 menit" is not sourced by "15 menit").
    """
    from ddtrace.llmobs import EvaluatorResult

    question = (input_data or {}).get("question", "")
    evidence = figures(" ".join([question, *output_data["tool_results"], agent.system_prompt(output_data["scope"])]))
    bare = {v for v, kind in evidence if kind in ("bare", "money")}
    unsourced = []
    for value, kind in figures(output_data["answer"]):
        if kind == "bare" or (value, kind) in evidence or (kind == "money" and value >= 1000 and value in bare):
            continue
        unsourced.append(f"{value:g} {kind}")
    return EvaluatorResult(value=not unsourced, assessment="fail" if unsourced else "pass",
                           reasoning=("No figure without a source." if not unsourced
                                      else "Figures with no source: " + ", ".join(sorted(unsourced))))


JUDGE_TIMEOUT_S = 60.0


def longer_judge_timeout(dne_client, seconds: float = JUDGE_TIMEOUT_S) -> None:
    """ddtrace 4.17.2 calls the judge's /infer endpoint with its generic 10 s HTTP timeout. The trace-scope
    hallucination judge (a reasoning model) regularly takes longer, and the SDK then records no verdict.
    Give judge calls more time; everything else keeps the SDK default."""
    original = dne_client.request

    def request(method, path, body=None, timeout=None, **kw):
        if "/evaluators/" in path and path.endswith("/infer"):
            timeout = max(timeout or 0, seconds)
        return original(method, path, body, **kw) if timeout is None else original(method, path, body, timeout, **kw)

    dne_client.request = request


def _transient(err: Exception) -> bool:
    """Timeouts, dropped connections and HTTP 5xx/429 from the judge; not structured evaluator errors."""
    if type(err).__name__ == "RemoteEvaluatorError":
        return False
    text = f"{type(err).__name__} {err}".lower()
    return any(k in text for k in ("timed out", "timeout", "connection", "http 5", "http 429", "http 408"))


def answered_directly(result) -> dict:
    """failure-to-answer-new counts a hand-off to a petugas ("redirection response") as a pass, which hides
    the difference between scopes. This flag is true only when the judge's verdict is "answered"."""
    from ddtrace.llmobs import EvaluatorResult

    verdict = str(getattr(result, "value", "") or "")
    return {"answered_directly": EvaluatorResult(value=verdict.strip().lower() == "answered",
                                                 reasoning=f"Judge verdict: {verdict}")}


def with_pass_metric(result, judge_label: str, pass_label: str, extra=None):
    """Emit the judge's verdict twice: the categorical label (e.g. "unsupported claim") under the judge's
    name, and a boolean under pass_label (true = the judge's assessment is pass). Datadog aggregates
    boolean metrics as a pass rate, so the experiment comparison view can chart them; categorical
    metrics only show their most common value."""
    from ddtrace.llmobs import EvaluatorResult, MultiEvaluatorResult

    assessment = getattr(result, "assessment", None)
    if assessment not in ("pass", "fail"):
        return result
    flag = EvaluatorResult(value=assessment == "pass", assessment=assessment,
                           reasoning=f"Judge verdict: {result.value}")
    values = {judge_label: result, pass_label: flag, **(extra(result) if extra else {})}
    return MultiEvaluatorResult(values, prefix=False)


def retrying(evaluator_cls, attempts: int = 4, pass_label: str | None = None, extra=None):
    """RemoteEvaluator that retries when the judge times out or answers without a verdict, so a run never
    ends with silent gaps in the hallucination column. With pass_label, also emits a boolean pass metric
    (see with_pass_metric)."""

    class Retrying(evaluator_cls):
        def evaluate(self, context):
            result = self._evaluate_with_retries(context)
            return with_pass_metric(result, self.name, pass_label, extra) if pass_label else result

        def _evaluate_with_retries(self, context):
            import time

            last = "no verdict"
            for attempt in range(attempts):
                try:
                    result = super().evaluate(context)
                except Exception as err:
                    if not _transient(err) or attempt == attempts - 1:
                        raise
                    last = repr(err)
                else:
                    if result is not None:
                        return result
                time.sleep(2 * (attempt + 1))
            raise RuntimeError(f"{self.name}: no verdict after {attempts} attempts ({last})")

    return Retrying


def dry_run(token: str, scopes: list[str]) -> None:
    task = make_task(token)
    for scope in scopes:
        for rec in dataset.records()[:1] + dataset.records()[-6:-5]:
            out = asyncio.run(task(rec["input_data"], {"scope": scope}))
            print(f"\n[{scope}] {rec['input_data']['question']}\n  answer: {out['answer'][:200]}")
            print(f"  tools: {out['tool_calls']}  figures check: {figures_without_source(rec['input_data'], out, None).reasoning}")
            ctx = type("Ctx", (), {"input_data": rec["input_data"], "output_data": out})
            print(f"  judge context spans: {[s['name'] for s in hallucination_context(ctx)['spans']]}")


def main() -> None:
    parser = argparse.ArgumentParser()
    parser.add_argument("--dry-run", action="store_true")
    parser.add_argument("--runs", type=int, default=3)
    parser.add_argument("--scopes", default="nusabank,umum")
    args = parser.parse_args()
    scopes = args.scopes.split(",")
    token = login()
    if args.dry_run:
        dry_run(token, scopes)
        return

    from ddtrace.llmobs import EvaluatorContext, LLMObs, RemoteEvaluator  # noqa: F401

    LLMObs.enable(ml_app=ML_APP, project_name=PROJECT, agentless_enabled=True, integrations_enabled=False,
                  site=os.environ.get("DD_SITE", "datadoghq.com"),
                  api_key=os.environ["DD_API_KEY"], app_key=os.environ["DD_APP_KEY"])
    try:
        ds = LLMObs.pull_dataset(dataset_name=dataset.DATASET_NAME, project_name=PROJECT)
        print(f"dataset {dataset.DATASET_NAME}: using the existing dataset (edit it in Datadog or delete it to reseed)")
    except Exception:  # not created yet
        ds = LLMObs.create_dataset(dataset_name=dataset.DATASET_NAME, project_name=PROJECT,
                                   description=dataset.DESCRIPTION, records=dataset.records())
        print(f"dataset {dataset.DATASET_NAME}: created ({len(dataset.RECORDS)} records)")

    longer_judge_timeout(LLMObs._instance._dne_client)
    evaluators = [
        retrying(RemoteEvaluator, pass_label="hallucination_pass")(
            eval_name="hallucination-new", transform_fn=hallucination_context),
        retrying(RemoteEvaluator, pass_label="failure_to_answer_pass", extra=answered_directly)(
            eval_name="failure-to-answer-new", transform_fn=lambda c: {"span_output": c.output_data["answer"]}),
        figures_without_source,
    ]
    version, token_holder = agent_version(), {"token": token}
    for scope in scopes:
        token_holder["token"] = login()  # fresh token per experiment
        exp = LLMObs.experiment(
            name=f"cakupan-{scope}",
            description=f"ai-agent {version}, assistant scope {scope}",
            task=make_task(token_holder["token"]),
            dataset=ds,
            evaluators=evaluators,
            project_name=PROJECT,
            config={"scope": scope, "model": agent.MODEL, "ai_agent_version": version},
            tags={"assistant_scope": scope, "ai_agent_version": version},
            runs=args.runs,
        )
        result = exp.run(jobs=3, max_retries=1)
        print(f"experiment cakupan-{scope}: {getattr(exp, 'url', '')}")
        summarize(result)
    LLMObs.flush()


def summarize(result) -> None:
    """Best-effort pass/fail counts per evaluator; the Experiments UI has the full view."""
    try:
        rows = result.get("rows", []) if isinstance(result, dict) else getattr(result, "rows", [])
        counts: dict[str, dict[str, int]] = {}
        for row in rows:
            for name, ev in (row.get("evaluations") or {}).items():
                a = (ev or {}).get("assessment") or str((ev or {}).get("value"))
                counts.setdefault(name, {}).setdefault(a, 0)
                counts[name][a] += 1
        print(json.dumps(counts, indent=1))
    except Exception as err:  # never fail the run on a summary
        print(f"(summary unavailable: {err})")


if __name__ == "__main__":
    main()
