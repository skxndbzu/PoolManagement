"""Optional read-only adapter for NapCat OneBot v11 and agent-wechat v1.

Await ProxyReader(platform, port, bearer).poll(api, source, spool) once per
poll. No automatic discovery or startup. Use one dedicated Spool per
endpoint/device/platform/account. The source must use the proxy's actual account
and room IDs. Both the proxy and collector API must be on loopback.
"""
from datetime import datetime, timezone
from html import unescape
import http.client
import json
import re
from urllib.parse import quote, urlencode

from collector import clean, cycle, digest, validate


PAGE = 50
MAX_PAGES = 20
MAX_RESPONSE = 4 * 1024 * 1024


def identifier(value):
    if type(value) not in (str, int) or str(value) in ("", ".", ".."):
        raise ValueError("invalid proxy identifier")
    value = clean(str(value), 128)
    if re.search(r"[\x00-\x1f\x7f/\\]", value):
        raise ValueError("invalid proxy identifier")
    return value


def qq_text(message):
    """Keep text and reply references only. Never expand media or merged forwards."""
    if isinstance(message, str):
        reply = re.search(r"\[CQ:reply,id=(-?\d+)(?:,|\])", message)
        return unescape(re.sub(r"\[CQ:[^\]]*]", "", message)), reply[1] if reply else None
    parts, parent = [], None
    for segment in message:
        if segment["type"] == "text":
            parts.append(segment["data"]["text"])
        elif segment["type"] == "reply" and segment["data"].get("id") is not None:
            parent = identifier(segment["data"]["id"])
    return "".join(parts), parent


def event(platform, row, account, room):
    """Normalize an already scoped history row. Ignore self, recalls and non-text."""
    if platform == "qq":
        if row.get("post_type") != "message" or not row.get("user_id"):
            return None
        sender = identifier(row["user_id"])
        if not re.fullmatch("[1-9][0-9]*", sender) or sender == account:
            return None
        who = row.get("sender") or {}
        label = who.get("card") or who.get("nickname") or sender
        body, reply = qq_text(row["message"])
        stamp = datetime.fromtimestamp(row["time"], timezone.utc)
        mid = row["message_id"]
    else:
        if (row.get("direction") != "incoming" or row.get("type") != 1
                or row.get("recall") is not None or not row.get("senderId")
                or row["senderId"] == account):
            return None
        sender = label = identifier(row["senderId"])
        body, reply = row.get("body") or "", None
        stamp = datetime.fromisoformat(row["createdAt"])
        if stamp.tzinfo is None:
            raise ValueError("missing time zone")
        mid = row["id"]
    if not body.strip():
        return None
    item = dict(id=identifier(mid), room=room, sender=sender, label=clean(label.strip() or sender, 256),
                body=clean(body.strip(), 4000), published=stamp.astimezone(timezone.utc).isoformat())
    if reply:
        item["reply_to"] = reply
    return item


class ProxyReader:
    def __init__(self, platform, port, bearer):
        if platform not in ("qq", "wechat") or type(port) is not int or not 1 <= port <= 65535:
            raise ValueError("invalid local proxy")
        if not isinstance(bearer, str) or not bearer or not bearer.isascii() or not bearer.isprintable() or " " in bearer:
            raise ValueError("invalid proxy authorization")
        self.platform = platform
        self.port = port
        self._bearer = bearer

    def _request(self, path, params):
        # No environment proxy, proxy discovery, cookie jar or redirect following.
        headers = {"Authorization": "Bearer " + self._bearer}
        conn = http.client.HTTPConnection("127.0.0.1", self.port, timeout=8)
        try:
            if self.platform == "qq" and path in ("/get_login_info", "/get_group_msg_history"):
                headers["Content-Type"] = "application/json"
                conn.request("POST", path, json.dumps(params), headers)
            elif self.platform == "wechat" and re.fullmatch(
                    r"/v1/accounts/[^/]+/threads/[^/]+%40chatroom/messages", path):
                conn.request("GET", path + "?" + urlencode(params), headers=headers)
            else:
                raise ValueError("unsupported proxy operation")
            response = conn.getresponse()
            if response.status != 200:
                raise ConnectionError(f"proxy HTTP {response.status}")
            raw = response.read(MAX_RESPONSE + 1)
            if len(raw) > MAX_RESPONSE:
                raise ValueError("oversized proxy response")
            result = json.loads(raw)
            if self.platform == "qq":
                if result.get("status") != "ok" or result.get("retcode") != 0:
                    raise ValueError("OneBot action failed")
                return result["data"]
            return result
        finally:
            conn.close()

    def _page(self, account, room, cursor):
        if self.platform == "qq":
            page = self._request("/get_group_msg_history", dict(
                group_id=room, count=PAGE, message_seq=cursor, reverse_order=False,
                disable_get_url=True, parse_mult_msg=False))
            rows = page["messages"]
            for row in rows:
                if (row.get("message_type") != "group" or str(row.get("group_id")) != room
                        or str(row.get("self_id")) != account):
                    raise ValueError("unexpected QQ scope")
            # NapCat returns chronological history. Its pagination anchor is a message ID.
            if any(a["time"] > b["time"] for a, b in zip(rows, rows[1:])):
                raise ValueError("unexpected QQ history order")
            items = [(identifier(r["message_id"]), r) for r in reversed(rows)]
            return items, items[-1][0] if len(items) == PAGE else None
        path = f"/v1/accounts/{quote(account, safe='')}/threads/{quote(room, safe='')}/messages"
        params = {"limit": PAGE}
        if cursor:
            params["cursor"] = cursor
        page = self._request(path, params)
        if page["coverage"]["partial"] is not False:
            raise ValueError("incomplete WeChat history")
        items = []
        for row in page["items"]:  # agent-wechat v1 returns newest first.
            if row.get("deleted") is True:
                continue
            if row.get("threadId") != room or row.get("accountId") != account:
                raise ValueError("unexpected WeChat scope")
            items.append((identifier(row["id"]), row))
        return items, page["nextCursor"]

    def _poll(self, spool, account, room, baseline):
        last = None if baseline else spool.get("last:" + room)
        cursor, seen, pending = "", set(), {}
        for _ in range(MAX_PAGES):
            items, cursor = self._page(account, room, cursor)
            if len(items) > PAGE:
                raise ValueError("oversized history page")
            if last is None and items:
                spool.append(room, [], items[0][0])
                return
            for mid, row in items:
                if mid == last:
                    break
                pending.setdefault(mid, row)
            else:
                if cursor:
                    if not isinstance(cursor, str) or len(cursor) > 8192 or cursor in seen:
                        raise ValueError("invalid history cursor")
                    seen.add(cursor)
                    continue
                if last:
                    raise ValueError("missing baseline; refusing history replay")
            events = [event(self.platform, row, account, room) for row in reversed(pending.values())]
            spool.append(room, [e for e in events if e], next(iter(pending), last or ""))
            return
        raise ValueError("history gap exceeds poll limit")

    async def poll(self, api, source, spool):
        """Run one collector cycle. Validate the spool before even retrying queued rows."""
        if api.url.hostname not in ("127.0.0.1", "::1") or api.device == "windows-preview":
            raise ValueError("use a separate local test device, never the preview")
        if api.token == self._bearer:
            raise ValueError("device and proxy authorization must be independent")
        rooms = validate(source)
        if source["platform"] != self.platform:
            raise ValueError("unapproved source")
        account = identifier(source["account"])
        for room in rooms:
            identifier(room)
            if self.platform == "wechat" and not re.fullmatch(r"[^@]+@chatroom", room):
                raise ValueError("not a WeChat group")
            if self.platform == "qq" and not re.fullmatch("[1-9][0-9]*", room):
                raise ValueError("not a QQ group")
        scope = digest([self.platform, self.port, account, api.endpoint, api.device])
        if spool.get("proxy_scope") != scope:
            if spool.pending() or spool.get("catalog") is not None or spool.get("proxy_scope") is not None:
                raise ValueError("use a dedicated proxy spool")
            with spool.db:
                spool.set("proxy_scope", scope)
        # Proxy reads require a fresh selection. After an outage or a revoked
        # selection, the next successful poll starts with a new baseline.
        with spool.db:
            spool.set("selected", [])
        try:
            return await cycle(api, source, spool, self._read_selected)
        finally:
            active = spool.get("proxy_active", {})
            with spool.db:
                spool.set("proxy_active", {r: active[r] for r in spool.get("selected", []) if r in active})

    async def _read_selected(self, source, spool, selected):
        account = source["account"]
        if self.platform == "qq":
            login = self._request("/get_login_info", {})
            if identifier(login["user_id"]) != account:
                raise ValueError("QQ account mismatch")
        names = {r["id"]: r["name"] for r in source["groups"]}
        active = spool.get("proxy_active", {})
        for room in sorted(selected):
            self._poll(spool, account, room, active.get(room) != names[room])
            active[room] = names[room]
            with spool.db:
                spool.set("proxy_active", active)
        return "ready"
