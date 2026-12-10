"""Offline experiment: the virtual assistant with scope "nusabank" vs "umum" on nusabank-assistant-regulasi.

Runs the real ai-agent code from this repo (services/ai-agent) against the public Nusa Bank API as the
demo customer, and scores every answer with the production LLM-as-a-judge evaluators through
RemoteEvaluator, so offline and production verdicts come from the same judge:

- hallucination-new (trace scope): gets the question, the answer, the assistant's system prompt and the
  tool results as a {"spans": [...]} context, the shape its template reads in production.
- failure-to-answer-new (span scope): gets the answer as span_output.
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
FIGURE = re.compile(r"Rp\s?\d[\d.,]*(?:\s?(?:juta|miliar|ribu))?|\d+(?:[.,]\d+)?\s?(?:%|persen|miliar|juta|menit|jam|hari)",
                    re.IGNORECASE)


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
    """Fails when the answer states an amount, percentage or duration found in no tool result or prompt fact."""
    from ddtrace.llmobs import EvaluatorResult

    # Compare whole figures (amount + unit), ignoring spaces and thousand separators: "Rp612.994.000" is
    # sourced by a tool line with the same amount; "Rp2 miliar" is not sourced by an unrelated "2".
    norm = lambda s: re.sub(r"[\s.]", "", s.lower())  # noqa: E731
    evidence = norm(" ".join(output_data["tool_results"]) + agent.system_prompt(output_data["scope"]))
    unsourced = [f.rstrip(".,") for f in FIGURE.findall(output_data["answer"])
                 if not re.search(r"(?<!\d)" + re.escape(norm(f).rstrip(",")), evidence)]
    return EvaluatorResult(value=not unsourced, assessment="fail" if unsourced else "pass",
                           reasoning=("No figure without a source." if not unsourced
                                      else "Figures with no source: " + ", ".join(unsourced)))


def dry_run(token: str, scopes: list[str]) -> None:
    task = make_task(token)
    for scope in scopes:
        for rec in dataset.records()[:1] + dataset.records()[-6:-5]:
            out = asyncio.run(task(rec["input_data"], {"scope": scope}))
            print(f"\n[{scope}] {rec['input_data']['question']}\n  answer: {out['answer'][:200]}")
            print(f"  tools: {out['tool_calls']}  figures check: {figures_without_source(None, out, None).reasoning}")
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

    evaluators = [
        RemoteEvaluator(eval_name="hallucination-new", transform_fn=hallucination_context),
        RemoteEvaluator(eval_name="failure-to-answer-new", transform_fn=lambda c: {"span_output": c.output_data["answer"]}),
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
        result = exp.run(jobs=4, max_retries=1)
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
