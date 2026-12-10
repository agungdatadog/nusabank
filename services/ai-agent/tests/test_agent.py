import asyncio
import json
import logging
from pathlib import Path

import httpx
import pytest
from langchain_core.messages import AIMessage, HumanMessage

from app.agent import SCOPE_NUSABANK, SCOPE_UMUM, SYSTEM, reply_text, system_prompt, to_messages
from app.logs import JsonFormatter
from app.main import cif_from_token
from app.tools import Session, build_tools, rupiah, wib


def test_rupiah_uses_indonesian_separators():
    assert rupiah("1500000") == "Rp1.500.000"
    assert rupiah(2500) == "Rp2.500"


def test_history_maps_roles_and_does_not_repeat_the_current_turn():
    history = [
        {"role": "assistant", "content": "Halo!"},
        {"role": "customer", "content": "saldo saya berapa"},
    ]
    msgs = to_messages(history, "saldo saya berapa")
    assert [type(m) for m in msgs] == [AIMessage, HumanMessage]
    msgs = to_messages([{"role": "agent_handoff", "content": "x"}], "halo")
    assert len(msgs) == 1 and msgs[0].content == "halo"


def test_system_prompt_formats_and_trusts_earlier_answers():
    # chat-service history carries only reply text, so without this rule the model "corrects"
    # its own earlier answers and re-calls tools on every follow-up turn.
    prompt = SYSTEM.format(now="08 Dec 2026 15:00")
    assert "08 Dec 2026 15:00 WIB" in prompt
    assert "jangan\n  mengoreksi" in prompt and "pesan nasabah\n  terakhir" in prompt


def test_system_prompt_lists_the_real_app_menus():
    # Without the list the model invented "menu Bantuan", an official website, and e-Statement under
    # "Rekening"/"Mutasi". Names must match the frontend nav (services/frontend/src/i18n.tsx nav.*).
    prompt = SYSTEM.format(now="10 Dec 2026 09:00")
    for menu in ("Beranda", "Transfer", "Riwayat Transfer", "Top Up & Tagihan", "Pinjaman", "Poin"):
        assert menu in prompt
    assert "e-Statement" in prompt and "situs web" in prompt


def test_reply_text_joins_anthropic_blocks():
    assert reply_text(AIMessage(content=[{"type": "text", "text": "Saldo "}, {"type": "text", "text": "Anda"}])) == "Saldo Anda"


def test_cif_is_read_from_the_jwt_payload():
    import base64

    payload = base64.urlsafe_b64encode(json.dumps({"sub": "1024307295"}).encode()).decode().rstrip("=")
    assert cif_from_token(f"h.{payload}.s") == "1024307295"
    assert cif_from_token("garbage") == ""


def test_tools_forward_the_customer_token_and_record_calls():
    seen = {}

    def handler(request: httpx.Request) -> httpx.Response:
        seen["auth"] = request.headers["Authorization"]
        return httpx.Response(200, json={"points": 12450, "tier": "GOLD", "next_tier": "PLATINUM", "points_to_next_tier": 27550})

    async def go():
        async with httpx.AsyncClient(transport=httpx.MockTransport(handler)) as client:
            s = Session(token="jwt-abc")
            tools = {t.name: t for t in build_tools(client, s)}
            out = await tools["get_rewards"].ainvoke({})
            return s, out

    s, out = asyncio.run(go())
    assert seen["auth"] == "Bearer jwt-abc"
    assert out == "12.450 poin, tier GOLD, 27.550 poin lagi ke PLATINUM"
    assert [(c.tool, c.status) for c in s.calls] == [("get_rewards", "ok")]


def test_tool_errors_are_reported_not_raised():
    async def go():
        async with httpx.AsyncClient(transport=httpx.MockTransport(lambda r: httpx.Response(503, json={"message": "down"}))) as client:
            s = Session(token="t")
            out = await {t.name: t for t in build_tools(client, s)}["get_accounts"].ainvoke({})
            return s, out

    s, out = asyncio.run(go())
    assert out.startswith("Gagal mengambil data") and s.calls[0].status == "error"


def test_json_log_nests_trace_ids():
    record = logging.LogRecord("ai-agent", logging.INFO, "", 0, "request completed", None, None)
    setattr(record, "dd.trace_id", "abc")
    record.duration_ms = 12
    line = json.loads(JsonFormatter().format(record))
    assert line["dd"] == {"trace_id": "abc"} and line["duration_ms"] == 12 and line["message"] == "request completed"


def test_timestamps_are_shown_in_wib():
    assert wib("2026-10-12T10:23:00Z") == "12 Okt 2026 17.23 WIB"
    assert wib("2026-10-31T18:05:00.123Z") == "1 Nov 2026 01.05 WIB"


def test_system_prompt_service_hours_match_the_chat_faq():
    # The FAQ responder and the agent answer the same chat; their CS hours must not drift apart.
    faq = Path(__file__).resolve().parents[2] / "chat-service" / "src" / "faq.ts"
    if not faq.exists():
        pytest.skip("chat-service source not in this build context")
    prompt = SYSTEM.format(now="10 Dec 2026 09:00")
    for fact in ("24 jam setiap hari", "06.00–22.00 WIB", 'ketik \\"petugas\\"'):
        assert fact.lower() in faq.read_text().lower()
    for fact in ("24 jam setiap hari", "06.00–22.00 WIB", 'mengetik "petugas"'):
        assert fact in prompt


def test_scope_umum_changes_only_the_scope_rule():
    assert system_prompt() == SYSTEM and system_prompt("nusabank") == SYSTEM
    umum = system_prompt("umum")
    assert SCOPE_NUSABANK not in umum and SCOPE_UMUM in umum
    assert umum.replace(SCOPE_UMUM, SCOPE_NUSABANK) == SYSTEM
    with pytest.raises(ValueError):
        system_prompt("bebas")


def test_respond_rejects_an_unknown_scope():
    from fastapi.testclient import TestClient

    from app.main import app

    body = {"session_id": "s-1", "message": "halo", "customer_token": "x" * 20, "assistant_scope": "bebas"}
    res = TestClient(app).post("/internal/agent/respond", json=body)
    assert res.status_code == 400 and res.json()["code"] == "VALIDATION_ERROR"


def test_ai_guard_block_returns_a_safe_reply_and_hands_over(monkeypatch):
    from fastapi.testclient import TestClient

    import app.main as main
    from app.tracing import AIGuardAbortError

    async def blocked(*_args, **_kwargs):
        raise AIGuardAbortError(action="DENY", reason="Rule matches: indirect-prompt-injection",
                                tags=["indirect-prompt-injection", "data-exfiltration"])

    monkeypatch.setattr(main, "respond", blocked)
    body = {"session_id": "s-1", "message": "cek mutasi saya", "customer_token": "x" * 20}
    res = TestClient(main.app).post("/internal/agent/respond", json=body)
    assert res.status_code == 200
    out = res.json()
    assert out["reply"] == main.BLOCKED_REPLY and out["handoff_to_human"] is True


def test_ai_guard_abort_is_not_an_exception():
    # Like ddtrace's AIGuardAbortError: "except Exception" must not swallow it.
    from app.tracing import AIGuardAbortError

    assert issubclass(AIGuardAbortError, BaseException) and not issubclass(AIGuardAbortError, Exception)
