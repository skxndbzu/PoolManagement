"""Read configured New API channel billing endpoints and publish a credential-free snapshot."""
import concurrent.futures
import argparse
import csv
import io
import math
from datetime import datetime, timedelta, timezone
import hashlib
import json
import os
from pathlib import Path
import subprocess
import tempfile
import time
from urllib import error, parse, request


class NoRedirect(request.HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        return None


def fetch(base, route, key=None):
    headers = {"Accept": "application/json", "User-Agent": "PoolGuard-Finance/1"}
    if key:
        headers["Authorization"] = "Bearer " + key
    try:
        with request.build_opener(NoRedirect).open(request.Request(base + route, headers=headers), timeout=8) as response:
            body = response.read(4_000_001)
            if len(body) <= 4_000_000:
                data = json.loads(body)
                if isinstance(data, dict):
                    return data
    except (error.URLError, ValueError, OSError):
        pass
    return {}


def number(value):
    return isinstance(value, (int, float)) and not isinstance(value, bool) and abs(value) < 1e20


def new_api_costs(rows, units):
    totals = {}
    for row in rows:
        if not isinstance(row, dict) or row.get("type") != 2 or not isinstance(row.get("model_name"), str):
            continue
        prompt, completion, quota = (row.get(k) for k in ("prompt_tokens", "completion_tokens", "quota"))
        if not all(number(v) and v >= 0 for v in (prompt, completion, quota)) or prompt + completion == 0:
            continue
        counts = totals.setdefault(row["model_name"], [0, 0])
        counts[0] += quota
        counts[1] += prompt + completion
    return {model: quota / units * 1_000_000 / tokens for model, (quota, tokens) in totals.items()}


def collect(channel, bill_day=None):
    result = {"id": channel["id"], "name":channel.get("name",""), "checked_at": int(time.time()), "provider": "未识别"}
    url = parse.urlsplit(channel["base_url"] or "")
    if url.hostname and not url.username and not url.password and url.scheme in ("https","http"):
        host = url.hostname.lower()
        if ":" in host:
            host = "[" + host + "]"
        if url.port and (url.scheme,url.port) not in (("https",443),("http",80)):
            host += ":" + str(url.port)
        # Keep the base path in the grouping identity without exposing provider-specific path components.
        path = url.path.rstrip("/").removesuffix("/v1")
        result["site"] = host
        result["site_id"] = hashlib.sha256((host + path).encode()).hexdigest()
    balance_only = bool(channel.get("skip_finance"))
    if balance_only:
        result["ignored"] = True
    key = (channel["key"] or "").strip()
    local_http = url.scheme == "http" and url.hostname in ("localhost","127.0.0.1","::1")
    if (url.scheme != "https" and not local_http) or not url.hostname or url.username or url.password or url.query or url.fragment:
        return dict(result, problem="缺少可用的 HTTPS 渠道地址")
    if not key or not key.isascii() or any(c.isspace() for c in key) or key.startswith(("[", "{")):
        return dict(result, problem="渠道使用多密钥或专用鉴权格式")
    path = url.path.rstrip("/")
    if path.endswith("/v1"):
        path = path[:-3]
    base = parse.urlunsplit((url.scheme, url.netloc, path, "", ""))
    result["identity"] = hashlib.sha256((base + "\0" + key).encode()).hexdigest()[:32]
    usage_path = "/v1/usage"
    if bill_day is not None:
        usage_path += "?" + parse.urlencode({"start_date": bill_day.isoformat(), "end_date": bill_day.isoformat()})
    sub = fetch(base, usage_path, key)
    if sub.get("mode") in ("quota_limited", "unrestricted"):
        result["provider"] = "sub2api"
        if number(sub.get("balance")):
            result["balance"] = sub["balance"]
        elif number(sub.get("remaining")):
            result["limit_remaining"] = sub["remaining"]
            result["problem"] = "该密钥仅返回可用余量，账户钱包余额未公开"
        if balance_only:
            return result
        total = (sub.get("usage") or {}).get("total", {})
        if number(total.get("actual_cost")):
            result["key_cost"] = total["actual_cost"]
        models = sub.get("model_stats")
        if isinstance(models, list):
            result["model_multipliers"] = {m["model"]: m["actual_cost"] / m["cost"]
                for m in models if isinstance(m, dict) and isinstance(m.get("model"), str)
                and number(m.get("actual_cost")) and m["actual_cost"] >= 0
                and number(m.get("cost")) and m["cost"] > 0}
            result["model_costs"] = {m["model"]: m["actual_cost"] * 1_000_000 / m["total_tokens"]
                for m in models if isinstance(m, dict) and isinstance(m.get("model"), str)
                and number(m.get("actual_cost")) and m["actual_cost"] >= 0
                and number(m.get("total_tokens")) and m["total_tokens"] > 0}
        billing = fetch(base, "/v1/sub2api/billing", key)
        data = billing.get("data", billing)
        if isinstance(data, dict) and number(data.get("effective_rate_multiplier")):
            result["effective_multiplier"] = data["effective_rate_multiplier"]
        return result
    status = fetch(base, "/api/status").get("data") or {}
    if not isinstance(status, dict) or not number(status.get("quota_per_unit")) or status["quota_per_unit"] <= 0:
        if fetch(base, "/").get("message") == "CLI Proxy API Server":
            result["provider"] = "CLIProxyAPI"
            if balance_only:
                return result
            models = fetch(base, "/v1/models", key).get("data")
            if isinstance(models, list):
                result["available_models"] = sorted({m["id"] for m in models
                    if isinstance(m, dict) and isinstance(m.get("id"), str)})
            else:
                result["problem"] = "模型列表暂不可读"
            return result
        return dict(result, problem="未取得可识别的用量或额度单位")
    result["provider"] = "New API"
    units = status["quota_per_unit"]
    if not balance_only:
        logs = fetch(base, "/api/log/token", key).get("data")
        if isinstance(logs, list):
            if bill_day is not None:
                start = datetime.combine(bill_day, datetime.min.time(), timezone(timedelta(hours=8))).timestamp()
                logs = [r for r in logs if isinstance(r, dict) and number(r.get("created_at"))
                        and start <= r["created_at"] < start + 86400]
            result["model_costs"] = new_api_costs(logs, units)
    token = fetch(base, "/api/usage/token/", key).get("data") or {}
    if isinstance(token, dict):
        wallet = token.get("user_quota") or {}
        if isinstance(wallet, dict) and number(wallet.get("total_available")):
            result["balance"] = wallet["total_available"] / units
        if token.get("unlimited_quota") is False and number(token.get("total_available")):
            result["limit_remaining"] = token["total_available"] / units
        if number(token.get("total_used")):
            result["key_cost"] = token["total_used"] / units
        if "balance" not in result:
            if token.get("unlimited_quota") is True:
                result["problem"] = "密钥不限额，上游未公开账户钱包余额"
            elif "key_cost" in result or "limit_remaining" in result:
                result["problem"] = "上游仅公开密钥用量，请在上游开启账户余额查询"
            else:
                result["problem"] = "上游未返回账户钱包余额或密钥额度"
    if balance_only:
        return result
    pricing = fetch(base, "/api/pricing")
    fields = ("model_ratio", "completion_ratio", "cache_ratio", "quota_type", "model_price", "cache_creation_ratio", "billing_expr")
    if isinstance(pricing.get("data"), list):
        configured = set((channel["models"] or "").split(","))
        result["pricing"] = {row["model_name"]: {f: row[f] for f in fields if f in row}
                             for row in pricing["data"] if isinstance(row, dict) and row.get("model_name") in configured}
        result["group_ratios"] = {k: v for k, v in (pricing.get("group_ratio") or {}).items() if number(v)}
    return result


def group_accounts(records):
    groups = {}
    for r in records:
        if not r.get("ignored") and r.get("site_id"):
            groups.setdefault(r["site_id"], []).append(r)
    for members in groups.values():
        leader = min(members, key=lambda r: r["id"])
        wallets = [r for r in members if number(r.get("balance"))]
        if wallets:
            chosen = max(wallets, key=lambda r: (r["checked_at"], -r["id"]))
            leader["site_balance"] = chosen["balance"]
            leader["wallet_channel"] = chosen["id"]
        by_key = {r["identity"]:r["key_cost"] for r in members if r.get("identity") and number(r.get("key_cost"))}
        if by_key:
            leader["site_cost"] = sum(by_key.values())
        leader["cost_complete"] = all(r.get("identity") in by_key for r in members)
        leader["key_set"] = hashlib.sha256(",".join(sorted(by_key)).encode()).hexdigest()
        leader["site_leader"] = True


def main():
    parser = argparse.ArgumentParser()
    group = parser.add_mutually_exclusive_group()
    group.add_argument("--backfill-day", type=lambda s: datetime.strptime(s, "%Y-%m-%d").date())
    group.add_argument("--yesterday", action="store_true")
    args = parser.parse_args()
    day = datetime.now(timezone(timedelta(hours=8))).date() - timedelta(days=1) if args.yesterday else args.backfill_day
    if day and day >= datetime.now(timezone(timedelta(hours=8))).date():
        parser.error("backfill requires a completed Beijing accounting day")
    query = "SELECT json_agg(t) FROM (SELECT id,name,base_url,key,models FROM channels ORDER BY id) t"
    rows = subprocess.run(["docker", "exec", "-i", "cpr-postgres", "sh", "-c",
                           'exec psql -XAtq -v ON_ERROR_STOP=1 -U "$POSTGRES_USER" -d new_api'],
                          input=query, text=True, capture_output=True, check=True)
    channels = json.loads(rows.stdout) or []
    exclusions = Path("/root/poolGuard/data/finance-excluded-channels.json")
    excluded = set(json.loads(exclusions.read_text())) if exclusions.exists() else set()
    for channel in channels:
        channel["skip_finance"] = channel["id"] in excluded
    with concurrent.futures.ThreadPoolExecutor(max_workers=5) as pool:
        records = list(pool.map(lambda channel: collect(channel, day), channels))
    if day:
        backfill(day, records)
        return
    group_accounts(records)
    target = Path("/root/poolGuard/data/upstream-finance.json")
    with tempfile.NamedTemporaryFile(mode="w", dir=target.parent, delete=False) as stream:
        json.dump(records, stream, allow_nan=False)
        temp = stream.name
    os.replace(temp, target)
    print(f"channels={len(records)} wallets={sum('balance' in r for r in records)} "
          f"costs={sum('key_cost' in r for r in records)}")


def backfill(day, records):
    # Stage only per-model prices. A historical rate lookup cannot reconstruct a past wallet balance.
    table = io.StringIO()
    writer = csv.writer(table, lineterminator="\n", quoting=csv.QUOTE_ALL)
    count = 0
    for record in records:
        for model, rate in record.get("model_costs", {}).items():
            if not model or len(model) > 512 or any(ord(c) < 32 for c in model) or not math.isfinite(rate) or not 0 <= rate < 1e14:
                continue
            writer.writerow([record["id"], model, day.isoformat(), rate,record["identity"]])
            count += 1
    sql = """
BEGIN;
CREATE TEMP TABLE staged_rate(channel_id bigint,model text,day date,rate numeric,identity_hash text) ON COMMIT DROP;
COPY staged_rate FROM STDIN WITH (FORMAT csv);
""" + table.getvalue() + r"""\.
INSERT INTO finance_observed_rate(source,channel_id,model,observation_date,unit_cost)
SELECT DISTINCT d.source,s.channel_id,s.model,s.day,s.rate
FROM staged_rate s JOIN finance_usage_detail d ON d.report_date=s.day AND d.channel_id=s.channel_id AND d.model=s.model
JOIN finance_upstream_observation o ON o.source=d.source AND o.channel_id=s.channel_id
WHERE o.observed_at=(SELECT MAX(t.observed_at) FROM finance_upstream_observation t WHERE t.source=o.source AND t.channel_id=o.channel_id)
AND o.payload::jsonb->>'identity'=s.identity_hash
ON CONFLICT (source,channel_id,model,observation_date) DO UPDATE SET unit_cost=excluded.unit_cost;
COMMIT;
"""
    subprocess.run(["docker", "exec", "-i", "cpr-postgres", "sh", "-c",
                    'exec psql -Xq -v ON_ERROR_STOP=1 -U "$POSTGRES_USER" -d poolguard'],
                   input=sql,text=True,check=True,capture_output=True)
    print(f"historical model rate samples for {day}: {count}")


if __name__ == "__main__":
    main()
