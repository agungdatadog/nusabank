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
])
def test_figures_without_source(scope, answer, tools, want):
    out = {"answer": answer, "scope": scope, "tool_results": tools}
    assert run.figures_without_source(None, out, None).assessment == want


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
