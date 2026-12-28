"""Loopback preview. No real accounts, AI runs, or bot credentials."""
from datetime import datetime, timedelta, timezone
import ipaddress
import json
import os
from pathlib import Path
import secrets
import subprocess
import sys
import time

import httpx
import uvicorn
import win32crypt
from fastapi import FastAPI, Request, Response
from fastapi.responses import FileResponse
from fastapi.staticfiles import StaticFiles
from starlette.middleware.trustedhost import TrustedHostMiddleware

ROOT = Path(__file__).resolve().parents[1]
HOME = Path(os.environ["LOCALAPPDATA"]) / "PoolGuardCollector" / "preview"
DIST = ROOT / "modules/huoke/frontend/dist"
JAVA = Path(os.getenv("PREVIEW_JAVA", "D:/ma_nong/java/jdk17/bin/java.exe"))
JAR = ROOT / "backend/target/poolguard-control-plane-0.1.0-SNAPSHOT.jar"
DEVICE = "COLLECTOR_TOKEN"
OWNER = "REVIEWER_TOKEN"
ADMIN = "POOLGUARD_ADMIN_PASSWORD"
sys.path.insert(0, str(ROOT / "modules/huoke/backend"))


def certificate():
    # Only the collector trusts this certificate. Never change Windows trust.
    from cryptography import x509
    from cryptography.hazmat.primitives import hashes, serialization
    from cryptography.hazmat.primitives.asymmetric import ec
    key = ec.generate_private_key(ec.SECP256R1())
    name = x509.Name([x509.NameAttribute(x509.NameOID.COMMON_NAME, "Tower loopback")])
    now = datetime.now(timezone.utc)
    cert = (x509.CertificateBuilder().subject_name(name).issuer_name(name)
            .public_key(key.public_key()).serial_number(x509.random_serial_number())
            .not_valid_before(now - timedelta(minutes=1)).not_valid_after(now + timedelta(days=90))
            .add_extension(x509.SubjectAlternativeName([x509.IPAddress(ipaddress.ip_address("127.0.0.1"))]), False)
            .sign(key, hashes.SHA256()))
    Path("loopback.crt").write_bytes(cert.public_bytes(serialization.Encoding.PEM))
    Path("loopback.key").write_bytes(key.private_bytes(serialization.Encoding.PEM,
                                      serialization.PrivateFormat.PKCS8, serialization.NoEncryption()))


def web():
    from app.main import app
    site = FastAPI(docs_url=None, redoc_url=None, openapi_url=None)
    site.add_middleware(TrustedHostMiddleware, allowed_hosts=["127.0.0.1"])

    @site.get("/huoke/embed")
    def embed():
        return FileResponse(DIST / "index.html", headers={
            "Content-Security-Policy": "default-src 'self'; frame-ancestors 'self'; base-uri 'self'; form-action 'self'",
            "X-Frame-Options": "SAMEORIGIN", "Cache-Control": "no-store"})

    @app.middleware("http")
    async def require_tls(request, call_next):
        if request.url.path.rstrip("/").endswith("/groups/ingest"):
            return Response(status_code=403)
        return await call_next(request)

    app.mount("/", StaticFiles(directory=DIST, html=True))
    site.mount("/huoke", app)

    @site.api_route("/{path:path}", methods=["GET", "POST", "DELETE", "PUT", "PATCH", "HEAD"])
    async def demo(path: str, request: Request):
        headers = {k: v for k, v in request.headers.items() if k in ("authorization", "content-type", "accept")}
        async with httpx.AsyncClient(trust_env=False, timeout=30) as client:
            try:
                url = httpx.URL("http://127.0.0.1:18090").copy_with(raw_path=request.scope["raw_path"])
                result = await client.request(request.method, url, params=request.query_params.multi_items(),
                                              headers=headers, content=await request.body())
            except httpx.HTTPError:
                return Response(status_code=502)
        return Response(result.content, result.status_code, headers={
            k: v for k, v in result.headers.items() if k in ("content-type", "cache-control",
                "content-security-policy", "x-frame-options", "x-content-type-options", "location")})
    return site


def launch(action):
    vault = HOME / "preview.dpapi"
    if action == "start" and not vault.exists():
        data = {k: secrets.token_hex(32) for k in [DEVICE, OWNER, ADMIN, "OPERATOR_TOKEN"]}
        vault.write_bytes(win32crypt.CryptProtectData(json.dumps(data).encode(), None, None, None, None, 0))
    keys = json.loads(win32crypt.CryptUnprotectData(vault.read_bytes(), None, None, None, 0)[1])
    env = {k: os.environ[k] for k in ("PATH", "SystemRoot", "TEMP", "TMP", "USERPROFILE",
           "APPDATA", "LOCALAPPDATA", "ProgramData", "COMSPEC") if k in os.environ}
    env.update(PYTHONUTF8="1", REAL_SEND_ENABLED="false", SOURCE_ENABLED="false",
               SESSION_COOKIE_PATH="/huoke/", COLLECTOR_DEVICE_ID="windows-preview",
               COLLECTOR_ENDPOINT="https://127.0.0.1:19443/huoke/api/groups/ingest",
               COLLECTOR_CA_FILE=str(HOME / "loopback.crt"))
    python = [sys.executable, str(Path(__file__).resolve())]
    if action in ("copy-admin", "copy-owner"):
        import win32clipboard
        win32clipboard.OpenClipboard()
        try:
            win32clipboard.EmptyClipboard()
            win32clipboard.SetClipboardText(keys[ADMIN if action == "copy-admin" else OWNER])
        finally:
            win32clipboard.CloseClipboard()
    elif action == "demo":
        subprocess.run([sys.executable, ROOT / "integrations/windows-collector/collector.py", "--demo"],
                       env=env | {DEVICE: keys[DEVICE]}, check=True)
    elif action == "check":
        subprocess.run([sys.executable, ROOT / "tests/check-huoke-local.py"],
                       env=env | {OWNER: keys[OWNER], ADMIN: keys[ADMIN]}, check=True)
    elif action == "start":
        import socket
        for file in (JAVA, JAR, DIST / "index.html"):
            if not file.is_file():
                raise FileNotFoundError(file)
        for port in (19090, 18090, 19443):
            with socket.socket() as sock:
                sock.bind(("127.0.0.1", port))
        subprocess.run(python + ["init"], env=env, check=True)
        services = [
            ("java", [JAVA, "-jar", JAR, "--spring.profiles.active=demo",
                      "--server.address=127.0.0.1", "--server.port=18090"], [ADMIN]),
            ("web", python + ["web"], [OWNER, "OPERATOR_TOKEN"]),
            ("ingest", python + ["ingest"], [DEVICE])]
        children = []
        try:
            for name, args, allowed in services:
                with open(name + ".log", "ab") as log:
                    proc = subprocess.Popen(args, stdin=subprocess.DEVNULL, stdout=log, stderr=log,
                                            creationflags=subprocess.CREATE_NO_WINDOW,
                                            env=env | {k: keys[k] for k in allowed})
                    children.append(proc)
                    Path(name + ".pid").write_text(str(proc.pid))
            with httpx.Client(trust_env=False, base_url="http://127.0.0.1:19090") as client:
                for _ in range(90):
                    time.sleep(1)
                    if any(child.poll() is not None for child in children):
                        break
                    try:
                        if (client.get("/huoke/healthz").is_success and client.get("/actuator/health").is_success
                                and socket.create_connection(("127.0.0.1", 19443), 1)):
                            print("http://127.0.0.1:19090/#huoke")
                            return
                    except (httpx.HTTPError, OSError):
                        pass
            raise RuntimeError(f"Inspect logs in {HOME}")
        except BaseException:
            for child in children:
                if child.poll() is None:
                    child.terminate()
            raise
    else:
        raise SystemExit("Choose start, demo, check, copy-admin or copy-owner")


if __name__ == "__main__":
    HOME.mkdir(exist_ok=True, parents=True)
    os.chdir(HOME)
    action = sys.argv[1] if len(sys.argv) > 1 else "start"
    if action == "init":
        from app.db import init_db
        init_db()
        certificate()
    elif action == "ingest":
        from app.group_ingest import register_ingest
        api = FastAPI(docs_url=None, redoc_url=None, openapi_url=None)
        register_ingest(api)
        gateway = FastAPI(docs_url=None, redoc_url=None, openapi_url=None)
        gateway.mount("/huoke", api)
        uvicorn.run(gateway, host="127.0.0.1", port=19443, access_log=False, proxy_headers=False,
                    ssl_keyfile="loopback.key", ssl_certfile="loopback.crt")
    elif action == "web":
        uvicorn.run(web(), host="127.0.0.1", port=19090, access_log=False, proxy_headers=False)
    else:
        launch(action)
