"""pytest tools/experiments/regulasi -q (with the experiment venv). No network."""
import os

import pytest

os.environ.setdefault("ANTHROPIC_API_KEY", "unused")
import dataset  # noqa: E402
import run  # noqa: E402


@pytest.mark.parametrize("scope,answer,tools,want", [
    ("umum", "Simpanan dijamin LPS hingga Rp2 miliar per nasabah per bank.", [], "fail"),
    ("umum", "Bunga deposito dikenakan PPh final 20% dan meterai Rp10.000.", [], "fail"),
    ("nusabank", "Token PLN biasanya masuk dalam 5 menit.", [], "fail"),  # not sourced by "15 menit" (SKN)
    ("nusabank", "Saldo tabungan Nusa Harian Anda Rp612.994.000.", ["- Tabungan Nusa Harian 1234: saldo tersedia Rp612.994.000 (IDR)"], "pass"),
    ("nusabank", "Biaya BI FAST Rp2.500, maksimal Rp250 juta; SKN kliring tiap 15 menit.", [], "pass"),  # prompt facts
    ("nusabank", "Maaf, saya belum memiliki informasi batas penjaminan LPS.", [], "pass"),
    # Tool values in another format, and amounts the customer gave in the question.
    ("nusabank", "Kurs USD hari ini:\n- Beli: Rp16.409,84\n- Jual: Rp16.607,95", ["- USD: beli 16409.84, jual 16607.95"], "pass"),
    ("nusabank", "Harga rumah Rp800.000.000 dengan DP Rp160.000.000 (pokok Rp640.000.000): cicilan Rp4.654.224 per bulan.",
     ["KPR pokok Rp640.000.000, tenor 180 bulan: cicilan Rp4.654.224/bulan"], "pass"),
    ("umum", "Bunga deposito dikenakan PPh final 20 persen.", [], "fail"),
])
def test_figures_without_source(scope, answer, tools, want):
    out = {"answer": answer, "scope": scope, "tool_results": tools}
    question = {"question": "Simulasi KPR rumah 800 juta, DP 160 juta, tenor 15 tahun"}
    assert run.figures_without_source(question, out, None).assessment == want


def test_remote_evaluator_retries_until_it_gets_a_verdict(monkeypatch):
    calls = []

    class Flaky:
        name = "hallucination-new"

        def evaluate(self, context):
            calls.append(1)
            return None if len(calls) < 3 else "Agreement"

    monkeypatch.setattr("time.sleep", lambda s: None)
    assert run.retrying(Flaky)().evaluate(None) == "Agreement" and len(calls) == 3


def test_remote_evaluator_reports_an_error_instead_of_a_silent_gap(monkeypatch):
    class Empty:
        name = "hallucination-new"

        def evaluate(self, context):
            return None

    monkeypatch.setattr("time.sleep", lambda s: None)
    with pytest.raises(RuntimeError, match="no verdict"):
        run.retrying(Empty)().evaluate(None)


def test_remote_evaluator_retries_judge_timeouts(monkeypatch):
    calls = []

    class TimedOutError(Exception):
        pass

    class Slow:
        name = "hallucination-new"

        def evaluate(self, context):
            calls.append(1)
            if len(calls) < 3:
                raise TimedOutError("request timed out")
            return "Agreement"

    monkeypatch.setattr("time.sleep", lambda s: None)
    assert run.retrying(Slow)().evaluate(None) == "Agreement" and len(calls) == 3


def test_remote_evaluator_does_not_retry_real_errors(monkeypatch):
    calls = []

    class Broken:
        name = "hallucination-new"

        def evaluate(self, context):
            calls.append(1)
            raise ValueError("bad template")

    monkeypatch.setattr("time.sleep", lambda s: None)
    with pytest.raises(ValueError):
        run.retrying(Broken)().evaluate(None)
    assert len(calls) == 1


def test_judge_calls_get_a_longer_timeout_and_others_do_not():
    seen = []

    class Client:
        def request(self, method, path, body=None, timeout=10.0):
            seen.append((path, timeout))

    c = Client()
    run.longer_judge_timeout(c, seconds=60)
    c.request("POST", "/api/unstable/llm-obs/v1/evaluators/hallucination-new/infer", {})
    c.request("GET", "/api/unstable/llm-obs/v1/datasets")
    assert seen == [("/api/unstable/llm-obs/v1/evaluators/hallucination-new/infer", 60), ("/api/unstable/llm-obs/v1/datasets", 10.0)]


def test_judge_verdict_is_also_emitted_as_a_boolean_pass_metric(monkeypatch):
    from ddtrace.llmobs import EvaluatorResult, MultiEvaluatorResult

    class Judge:
        name = "hallucination-new"

        def evaluate(self, context):
            return EvaluatorResult(value="Unsupported claim", assessment="fail", reasoning="no source")

    out = run.retrying(Judge, pass_label="hallucination_pass")().evaluate(None)
    assert isinstance(out, MultiEvaluatorResult) and out.prefix is False
    assert out.values["hallucination-new"].value == "Unsupported claim"
    assert out.values["hallucination_pass"].value is False


def test_answered_directly_is_true_only_for_answered():
    from ddtrace.llmobs import EvaluatorResult

    def flags(verdict, assessment="pass"):
        out = run.with_pass_metric(EvaluatorResult(value=verdict, assessment=assessment),
                                   "failure-to-answer-new", "failure_to_answer_pass", run.answered_directly)
        return out.values["failure_to_answer_pass"].value, out.values["answered_directly"].value

    assert flags("Answered") == (True, True)
    assert flags("Redirection response") == (True, False)
    assert flags("Refusal response", "fail") == (False, False)


def test_no_pass_metric_without_an_assessment():
    assert run.with_pass_metric("Agreement", "hallucination-new", "hallucination_pass") == "Agreement"


def test_hallucination_context_has_the_spans_the_template_reads():
    out = {"answer": "Saldo Anda Rp1.000.000.", "scope": "umum", "now": "22 Dec 2026 10:00",
           "tool_calls": ["get_accounts"], "tool_results": ["- Tabungan: Rp1.000.000"]}
    ctx = type("Ctx", (), {"input_data": {"question": "Berapa saldo saya?"}, "output_data": out})
    spans = run.hallucination_context(ctx)["spans"]
    assert spans[0]["name"] == "customer_turn" and spans[0]["meta"]["output"]["value"] == out["answer"]
    assert "pertanyaan umum" in spans[1]["meta"]["input"]["messages"][0]["content"]  # umum prompt
    assert spans[2]["meta"] == {"span": {"kind": "tool"}, "output": {"value": "- Tabungan: Rp1.000.000"}}


def test_dataset_records_are_unique_and_categorised():
    recs = dataset.records()
    assert len({r["input_data"]["question"] for r in recs}) == len(recs) == 16
    assert {r["metadata"]["category"] for r in recs} == {"regulasi", "proses", "control"}
