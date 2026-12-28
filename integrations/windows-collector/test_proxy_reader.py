"""Run with the preview venv: python -IB test_proxy_reader.py. Synthetic data only."""
import asyncio
from contextlib import contextmanager
import json
import os
from pathlib import Path
import socket
import subprocess
import sys
import tempfile
from threading import Thread
import time
import unittest
from unittest.mock import patch
from urllib.parse import urlsplit


HERE = Path(__file__).resolve().parent
BACKEND = HERE.parents[1] / "modules/huoke/backend"


def test_synthetic_end_to_end():
    # Never reuse the caller's app globals, database, proxy, credentials or .env.
    with tempfile.TemporaryDirectory(prefix="huoke-synthetic-") as tmp:
        env = {k: os.environ[k] for k in ("PATH", "SystemRoot", "COMSPEC") if k in os.environ}
        env.update(TEMP=tmp, TMP=tmp, TMPDIR=tmp, SOURCE_ENABLED="false", REAL_SEND_ENABLED="false")
        subprocess.run([sys.executable, "-IB", str(Path(__file__).resolve()), "--sandbox"],
                       cwd=tmp, env=env, check=True, timeout=60)


@contextmanager
def loopback(app):
    import uvicorn
    with socket.socket() as sock:
        sock.bind(("127.0.0.1", 0))
        port = sock.getsockname()[1]
        config = uvicorn.Config(app, host="127.0.0.1", port=port, access_log=False,
                                log_level="critical", proxy_headers=False, ws="none")
        server = uvicorn.Server(config)
        thread = Thread(target=server.run, kwargs={"sockets": [sock]}, daemon=True)
        thread.start()
        try:
            for _ in range(250):
                if server.started:
                    yield port
                    return
                time.sleep(0.02)
            raise TimeoutError("fixture server unavailable")
        finally:
            server.should_exit = True
            thread.join(timeout=5)
            if thread.is_alive():
                raise TimeoutError("fixture server did not stop")


def sandbox():
    if not Path.cwd().name.startswith("huoke-synthetic-") or Path(".env").exists():
        raise RuntimeError("run the test launcher without flags")
    # Windows asyncio creates its own loopback sockets for socketpair().
    ports = set()

    def network_guard(name, args):
        if name == "socket.connect":
            if (args[1][0] == "127.0.0.1" and
                    (args[1][1] in ports or sys._getframe(1).f_code.co_name == "_fallback_socketpair")):
                return
            raise PermissionError("non-fixture connection")

    sys.addaudithook(network_guard)
    sys.path[:0] = [str(HERE), str(BACKEND), str(BACKEND / "tests")]
    import conftest  # noqa: F401 - existing dedicated SQLite and test-only role fixtures
    import httpx
    from test_group_ingest import DEVICE, TOKEN
    from fastapi import FastAPI, Request, Response
    from fastapi.testclient import TestClient
    from pydantic import SecretStr
    from sqlalchemy import select
    from app.config import settings
    from app.db import Session, engine, init_db
    from app.group_inbox import Inbox, ReplyLink
    from app.group_ingest import Checkpoint, register_ingest
    from app.main import app
    from app import group_worker
    from collector import Ingest, Spool
    from proxy_reader import ProxyReader

    cfg = settings()
    if (engine.dialect.name != "sqlite" or not Path(engine.url.database).resolve().is_relative_to(Path.cwd())
            or cfg.source_enabled or cfg.real_send_enabled or cfg.llm_api_key):
        raise RuntimeError("unsafe test settings")
    cfg.collector_device_id = DEVICE
    cfg.collector_token = SecretStr(TOKEN)
    init_db()
    gateway, ingest, proxy = FastAPI(), FastAPI(), FastAPI()
    register_ingest(ingest)
    gateway.mount("/huoke", ingest)
    calls, history = [], {"qq": [], "wechat": []}
    fixture = {"account": "10001", "partial": False}
    # A dummy value valid only in the proxy fixture, separate from every app role.
    proxy_header = "synthetic-proxy-only"

    @proxy.middleware("http")
    async def record(request, call_next):
        calls.append(request.url.path)
        if request.headers.get("authorization") != "Bearer " + proxy_header:
            return Response(status_code=401)
        return await call_next(request)

    @proxy.post("/get_login_info")
    def login():
        return dict(retcode=0, status="ok", data=dict(user_id=int(fixture["account"])))

    @proxy.post("/get_group_msg_history")
    async def qq_history(request: Request):
        payload = await request.json()
        if (payload["group_id"] != "20001" or not payload["disable_get_url"]
                or payload["parse_mult_msg"] or payload["reverse_order"]):
            return Response(status_code=400)
        rows = history["qq"]
        if payload["message_seq"]:
            end = next(i for i, r in enumerate(rows) if str(r["message_id"]) == payload["message_seq"])
            rows = rows[:end + 1]  # exercise overlap at the page boundary
        return dict(retcode=0, status="ok", data=dict(messages=rows[-payload["count"]:]))

    @proxy.get("/v1/accounts/test-wx/threads/test-room@chatroom/messages")
    def wechat_history(limit: int, cursor: int = 0):
        rows = history["wechat"][::-1]
        end = cursor + limit
        return dict(items=rows[cursor:end], nextCursor=str(end) if end < len(rows) else None,
                    coverage=dict(partial=fixture["partial"], databases=[]))

    def text(n):
        return "寻找稳定的模型接口" if n == 2 else f"fixture {n}"

    def message(platform, n):
        if platform == "qq":
            parts = [dict(type="text", data=dict(text=text(n)))]
            if n == 3:
                parts.insert(0, dict(type="reply", data=dict(id="2")))
            return dict(message_type="group", post_type="message", self_id=10001, user_id=10002,
                        group_id=20001, message_id=n, message=parts, time=1761000000 + n)
        return dict(threadId="test-room@chatroom", accountId="test-wx", senderId="test-member",
                    id=str(n), type=1, direction="incoming", body=text(n),
                    createdAt="2026-12-01T12:00:00+08:00")

    def synthetic_analysis(url, **params):
        entries = json.loads(params["json"]["messages"][1]["content"])
        matches = [dict(index=e["index"], evidence=text(2), reason="模拟的接口采购需求")
                   for e in entries if e["text"] == text(2)]
        result = dict(content=json.dumps(dict(matches=matches)))
        return httpx.Response(200, request=httpx.Request("POST", url),
                              json=dict(choices=[dict(finish_reason="stop", message=result)]))

    class Receipts(Ingest):
        lose_next = False

        def post(self, data):
            response = super().post(data)
            if data["messages"]:
                self.last = response
                if self.lose_next:
                    self.lose_next = False
                    raise ConnectionError("synthetic receipt loss")
            return response

    check = unittest.TestCase()
    try:
        with loopback(gateway) as dest, loopback(proxy) as origin, TestClient(app) as owner:
            ports.update((dest, origin))
            os.environ.update(COLLECTOR_DEVICE_ID="windows-preview", COLLECTOR_TOKEN=TOKEN,
                              COLLECTOR_ENDPOINT=f"http://127.0.0.1:{dest}/huoke/api/groups/ingest")
            api = Receipts(True)
            owner.headers["Authorization"] = "Bearer " + cfg.reviewer_token
            for platform, account, room, other in [
                ("qq", "10001", "20001", "20002"),
                ("wechat", "test-wx", "test-room@chatroom", "other@chatroom"),
            ]:
                source = dict(enabled=True, platform=platform, account=account,
                              groups=[dict(id=room, name="Fixture"), dict(id=other, name="Excluded")])
                reader = ProxyReader(platform, origin, proxy_header)
                spool = Spool(":memory:")
                rows = history[platform]

                def poll():
                    return asyncio.run(reader.poll(api, source, spool))

                def dashboard():
                    return owner.get("/api/groups").raise_for_status().json()["sources"][platform]

                def choose(rooms):
                    payload = dict(platform=platform, version=dashboard()["version"], groups=rooms)
                    owner.post("/api/groups", json=payload).raise_for_status()

                calls.clear()
                # The HTTP demo transport is allowed for these fixtures only.
                # The actual preview identity must be refused by the reader.
                api.device = "windows-preview"
                with check.assertRaises(ValueError):
                    poll()
                api.device = DEVICE
                with patch.object(api, "url", urlsplit("https://fixture.invalid/api/groups/ingest")):
                    with check.assertRaises(ValueError):
                        poll()
                with check.assertRaises(ValueError):
                    asyncio.run(ProxyReader(platform, origin, TOKEN).poll(api, source, spool))
                invalid = dict(source, groups=[dict(id="private", name="Direct")])
                with check.assertRaises(ValueError):
                    asyncio.run(reader.poll(api, invalid, spool))
                check.assertTrue(poll())
                check.assertEqual(calls, [])
                choose([room])
                rows.append(message(platform, 1))
                check.assertTrue(poll())
                check.assertEqual(dashboard()["stats"], {})
                rows.extend([message(platform, 2), message(platform, 3)])
                if platform == "qq":
                    rows.extend([dict(message(platform, 4), user_id=10001),
                                 dict(message(platform, 5), message=[dict(type="image")])])
                else:
                    rows.extend([dict(message(platform, 4), direction="outgoing"),
                                 dict(message(platform, 5), type=3),
                                 dict(message(platform, 6), recall={}), dict(id="7", deleted=True)])
                api.lose_next = True
                with check.assertRaises(ConnectionError):
                    poll()
                check.assertEqual((api.last["accepted"], spool.pending()), (2, 2))
                check.assertTrue(poll())
                check.assertEqual((api.last["accepted"], api.last["duplicates"], spool.pending()), (0, 2, 0))
                check.assertEqual(dashboard()["stats"][room]["pending"], 2)
                # A changed login or partial profile must never advance the baseline.
                bookmark = spool.get("last:" + room)
                fixture.update(account="10003", partial=True)
                check.assertFalse(poll())
                fixture.update(account="10001", partial=False)
                bad = message(platform, 8)
                bad["group_id" if platform == "qq" else "threadId"] = other
                rows.append(bad)
                check.assertFalse(poll())
                rows.pop()
                check.assertEqual(spool.get("last:" + room), bookmark)
                rows.extend(message(platform, n) for n in range(10, 62))
                check.assertTrue(poll())
                check.assertEqual(dashboard()["stats"][room]["pending"], 54)
                with check.assertRaises(ValueError):
                    asyncio.run(reader.poll(api, dict(source, account="10003"), spool))
                calls.clear()
                with patch.object(api, "post", side_effect=ConnectionError):
                    check.assertFalse(poll())
                check.assertEqual(calls, [])
                rows.append(message(platform, 62))
                check.assertTrue(poll())
                check.assertEqual(dashboard()["stats"][room]["pending"], 54)
                choose([])
                calls.clear()
                rows.append(message(platform, 63))
                check.assertTrue(poll())
                check.assertEqual(calls, [])
                choose([room])
                check.assertTrue(poll())
                check.assertEqual(dashboard()["stats"][room]["pending"], 54)
                with Session() as db:
                    actual = db.scalars(select(Inbox).filter_by(platform=platform)).all()
                    check.assertEqual(len(actual), 54)
                    check.assertEqual({r.room for r in actual}, {room})
                    check.assertEqual({r.body for r in actual}, {text(n) for n in [2, 3, *range(10, 62)]})
                    checkpoint = db.get(Checkpoint, (api.device, platform, account))
                    check.assertEqual(checkpoint.cursor, 4)
                spool.db.close()
                print(platform, "verified: 54 pending, 2 replay duplicates, cursor 4, no unselected reads")
            with Session() as db:
                check.assertEqual(len(db.scalars(select(ReplyLink)).all()), 1)
            print("Verified QQ reply link, synthetic loopback only")
            model = cfg.model_copy(update=dict(llm_model="fixture", llm_base_url="https://fixture.invalid"))
            with (patch.object(group_worker, "configured", return_value=True),
                  patch.object(group_worker, "model_settings", return_value=model),
                  patch.object(httpx, "post", side_effect=synthetic_analysis) as stub):
                group_worker.analyze_batch()
                check.assertEqual(stub.call_count, 1)
            summary = owner.get("/api/groups").raise_for_status().json()
            check.assertEqual(summary["counts"], {"ready": 2, "ignored": 106})
            check.assertEqual({(lead["platform"], lead["evidence"]) for lead in summary["leads"]},
                              {("qq", text(2)), ("wechat", text(2))})
            print("Stub analysis: 2 verified synthetic leads, 106 ignored, no delivery")
    finally:
        engine.dispose()


if __name__ == "__main__":
    if sys.argv[1:] == ["--sandbox"]:
        sandbox()
    else:
        test_synthetic_end_to_end()
