"""Outbound-only Windows reader. Demo mode never imports client libraries."""
import argparse
import asyncio
from datetime import datetime, timezone
import hashlib
import http.client
import json
import os
from pathlib import Path
import re
import sqlite3
import ssl
import sys
import time
from urllib.parse import urlsplit

from local_protection import is_sealed_text, seal_text, unseal_text

PLATFORMS = ("qq", "wechat", "telegram")
SPOOL_ENTROPY = b"PoolGuardCollector/spool/v1"
DEFAULT_MAX_PENDING = 5000
MIN_LEASE_SECONDS = 60
MAX_LEASE_SECONDS = 7 * 24 * 3600
CONFLICT_CODE = "source_binding_conflict"
CONFLICT_OPERATIONS = ("heartbeat", "messages", "gaps")
CONFLICT_BACKOFF_SECONDS = 30
BAD_BATCH_STATUSES = (400, 413, 422)
TRANSIENT_BACKOFF_BASE = 30
TRANSIENT_BACKOFF_CAP = 300


class LocalError(RuntimeError):
    pass


class RateLimited(Exception):
    def __init__(self, retry_after):
        self.retry_after = retry_after
        super().__init__("rate limited")


class Conflict(RuntimeError):
    """HTTP 409: binding conflict, stale batch, unselected room, or read pause."""

    def __init__(self):
        super().__init__("ingest 409")


class BadBatch(RuntimeError):
    """HTTP 400/413/422: this request payload was rejected as a whole."""

    def __init__(self, status):
        self.status = int(status)
        super().__init__(f"ingest {self.status}")


def retry_after_seconds(value, default=30):
    try:
        seconds = int(str(value).strip())
    except (TypeError, ValueError):
        return default
    return max(1, min(seconds, 300))


def transient_backoff(spool, current=None):
    current = time.time() if current is None else current
    try:
        attempts = int(spool.get("transient_failures", 0) or 0)
    except (TypeError, ValueError):
        attempts = 0
    attempts += 1
    delay = min(TRANSIENT_BACKOFF_CAP,
                TRANSIENT_BACKOFF_BASE * (2 ** min(attempts - 1, 4)))
    retry_until = current + delay
    with spool.db:
        spool.set("transient_failures", attempts)
        spool.set("retry_until", retry_until)
    return retry_until, attempts, delay


def transient_retry_pending(spool):
    try:
        return float(spool.get("retry_until", 0) or 0) > time.time()
    except (TypeError, ValueError):
        return False


def clear_transient(spool):
    try:
        if not int(spool.get("transient_failures", 0) or 0):
            return
    except (TypeError, ValueError):
        pass
    with spool.db:
        spool.set("transient_failures", 0)


def digest(value):
    return hashlib.sha256(json.dumps(value, ensure_ascii=False).encode()).hexdigest()[:32]


def now():
    return datetime.now(timezone.utc).isoformat()


def clean(value, limit):
    if not isinstance(value, str) or not 0 < len(value) <= limit or value.strip() != value or "\x00" in value:
        raise ValueError("invalid text")
    return value


def validate(source):
    if source.get("enabled") is not True or source["platform"] not in PLATFORMS:
        raise ValueError("source disabled or unknown")
    clean(source["account"], 128)
    rooms = source["groups"]
    if not isinstance(rooms, list) or not 1 <= len(rooms) <= 500:
        raise ValueError("missing allowlist")
    ids, names = set(), set()
    for room in rooms:
        if set(room) != {"id", "name"}:
            raise ValueError("invalid room schema")
        rid = clean(room["id"], 128)
        if source["platform"] == "telegram" and not re.fullmatch(r"-[1-9][0-9]{1,18}", rid):
            raise ValueError("expected Telegram group ID")
        ids.add(rid)
        names.add("".join(clean(room["name"], 256).split()))
    if len(ids) != len(rooms) or len(names) != len(rooms):
        raise ValueError("ambiguous allowlist")
    return ids


class Ingest:
    def __init__(self, demo):
        self.device = os.environ["COLLECTOR_DEVICE_ID"]
        self.token = os.environ["COLLECTOR_TOKEN"]
        if not re.fullmatch(r"[a-zA-Z0-9_-]{1,64}", self.device) or len(self.token) < 32:
            raise ValueError("device credentials")
        # Only a digest is persisted. A rotated token is an explicit operator action
        # that may clear a latched conflict; an old process keeps its old digest.
        self.credential = digest(["collector-credential-v1", self.token])
        self.endpoint = os.environ["COLLECTOR_ENDPOINT"]
        url = urlsplit(self.endpoint)
        if (not url.hostname or url.username is not None or url.query or url.fragment or
                url.path not in ("/huoke/api/groups/ingest", "/api/groups/ingest")):
            raise ValueError("invalid ingest URL")
        self.url = url
        if demo and (url.hostname not in ("127.0.0.1", "::1") or self.device != "windows-preview"):
            raise ValueError("demo requires an isolated loopback preview")
        if not demo and self.device == "windows-preview":
            raise ValueError("preview credentials cannot read real accounts")
        if url.scheme == "https":
            self.context = ssl.create_default_context(cafile=os.getenv("COLLECTOR_CA_FILE") or None)
        elif demo and url.scheme == "http" and url.hostname in ("127.0.0.1", "::1"):
            self.context = None
        else:
            raise ValueError("HTTPS required")

    def post(self, data):
        # No redirect handling: the device credential stays on the configured host.
        u = self.url
        if self.context is not None:
            conn = http.client.HTTPSConnection(u.hostname, u.port, timeout=12, context=self.context)
        else:
            conn = http.client.HTTPConnection(u.hostname, u.port, timeout=12)
        try:
            body = json.dumps(dict(data, device_id=self.device), ensure_ascii=False).encode()
            conn.request("POST", u.path, body, {
                "Authorization": f"Bearer {self.token}", "Content-Type": "application/json"})
            result = conn.getresponse()
            if result.status == 409:
                raise Conflict()
            if result.status == 429:
                raise RateLimited(retry_after_seconds(result.getheader("Retry-After")))
            if result.status >= 500:
                raise ConnectionError(f"ingest {result.status}")
            if result.status in BAD_BATCH_STATUSES:
                raise BadBatch(result.status)
            if result.status != 200:
                raise PermissionError(f"ingest {result.status}")
            reply = json.loads(result.read(256 * 1024))
            if type(reply["cursor"]) is not int or reply["cursor"] < 0 or not isinstance(reply["selected"], list):
                raise ValueError("invalid receipt")
            epochs = reply.get("epochs", {})
            if not isinstance(epochs, dict) or any(
                    not isinstance(room, str) or not isinstance(token, str) or not token
                    for room, token in epochs.items()):
                raise ValueError("invalid receipt")
            return reply
        finally:
            conn.close()


class Spool:
    def __init__(self, path, max_pending=None):
        self.db = sqlite3.connect(path)
        if max_pending is None:
            try:
                max_pending = int(os.environ.get("COLLECTOR_MAX_PENDING", DEFAULT_MAX_PENDING))
            except ValueError:
                max_pending = DEFAULT_MAX_PENDING
        self.max_pending = max(1, min(int(max_pending), 100000))
        self.db.executescript("""
            PRAGMA secure_delete=ON;
            CREATE TABLE IF NOT EXISTS state (k TEXT PRIMARY KEY, v TEXT NOT NULL);
            CREATE TABLE IF NOT EXISTS queue (
                seq INTEGER PRIMARY KEY AUTOINCREMENT,
                room TEXT NOT NULL, mid TEXT NOT NULL, payload TEXT NOT NULL,
                quarantined INTEGER NOT NULL DEFAULT 0,
                quarantine_reason TEXT NOT NULL DEFAULT '',
                UNIQUE(room, mid)
            );
            CREATE TABLE IF NOT EXISTS gaps (
                gid TEXT PRIMARY KEY,
                room TEXT NOT NULL,
                observed TEXT NOT NULL,
                previous_observed TEXT,
                reason TEXT NOT NULL,
                detail TEXT NOT NULL,
                epoch TEXT NOT NULL DEFAULT '',
                quarantined INTEGER NOT NULL DEFAULT 0,
                quarantine_reason TEXT NOT NULL DEFAULT ''
            );
        """)
        for table, columns in (
                ("queue", {"quarantined": "INTEGER NOT NULL DEFAULT 0",
                           "quarantine_reason": "TEXT NOT NULL DEFAULT ''"}),
                ("gaps", {"epoch": "TEXT NOT NULL DEFAULT ''",
                          "quarantined": "INTEGER NOT NULL DEFAULT 0",
                          "quarantine_reason": "TEXT NOT NULL DEFAULT ''"})):
            present = {row[1] for row in self.db.execute(f"PRAGMA table_info({table})")}
            with self.db:
                for name, declaration in columns.items():
                    if name not in present:
                        self.db.execute(f"ALTER TABLE {table} ADD COLUMN {name} {declaration}")
        self._migrate_legacy()

    def _seal(self, value):
        return seal_text(value, SPOOL_ENTROPY)

    def _unseal(self, value):
        return unseal_text(value, SPOOL_ENTROPY)

    def _optional_epoch(self, value):
        if not value:
            return None
        value = self._unseal(value) if is_sealed_text(value) else value
        return value or None

    def _migrate_legacy(self):
        updates = []
        for table, idcol, valuecol in (
                ("state", "k", "v"), ("queue", "seq", "payload"), ("gaps", "gid", "detail")):
            for identifier, value in self.db.execute(f"SELECT {idcol},{valuecol} FROM {table}"):
                if isinstance(value, str) and not is_sealed_text(value):
                    updates.append((table, idcol, valuecol, identifier, self._seal(value)))
        for identifier, value in self.db.execute("SELECT gid,epoch FROM gaps WHERE epoch <> ''"):
            if not is_sealed_text(value):
                updates.append(("gaps", "gid", "epoch", identifier, self._seal(value)))
        if not updates:
            return
        with self.db:
            for table, idcol, valuecol, identifier, sealed in updates:
                self.db.execute(f"UPDATE {table} SET {valuecol}=? WHERE {idcol}=?", (sealed, identifier))
        self.db.execute("VACUUM")

    def get(self, key, fallback=None):
        row = self.db.execute("SELECT v FROM state WHERE k=?", (key,)).fetchone()
        return json.loads(self._unseal(row[0])) if row else fallback

    def set(self, key, value):
        self.db.execute("INSERT OR REPLACE INTO state VALUES(?,?)",
                        (key, self._seal(json.dumps(value))))

    def append(self, room, events, checkpoint, *, observed=None, gap=None):
        # A crash may lose an entire poll, but can never advance past unqueued events.
        gaps_pending = self.db.execute("SELECT count(*) FROM gaps").fetchone()[0]
        if self.pending() + gaps_pending + len(events) + (1 if gap is not None else 0) > self.max_pending:
            raise LocalError("local spool queue/gap quota reached")
        with self.db:
            epochs = self.get("epochs", {}) or {}
            for event in events:
                if event["room"] != room:
                    raise ValueError("wrong room")
                payload = dict(event)
                token = epochs.get(room) if isinstance(epochs, dict) else None
                if isinstance(token, str) and token:
                    payload["epoch"] = token
                self.db.execute("INSERT OR IGNORE INTO queue(room,mid,payload) VALUES(?,?,?)",
                                (room, event["id"], self._seal(json.dumps(payload, ensure_ascii=False))))
            self.set("last:" + room, checkpoint)
            if observed is not None:
                self.set("last_at:" + room, observed)
            if events:
                self.set("last_new:" + room, observed or now())
            if gap is not None:
                gap_epoch = epochs.get(room) if isinstance(epochs, dict) else None
                gap_epoch = gap_epoch if isinstance(gap_epoch, str) else ""
                self.db.execute(
                    "INSERT OR IGNORE INTO gaps(gid,room,observed,previous_observed,reason,detail,epoch)"
                    " VALUES(?,?,?,?,?,?,?)",
                    (gap["id"], room, gap["observed"], gap.get("previous_observed"),
                     gap["reason"], self._seal(json.dumps(gap.get("detail", {}), ensure_ascii=False)),
                     self._seal(gap_epoch)))

    def batch(self, selected):
        if not selected:
            return [], []
        slots = ",".join("?" for _ in selected)
        rows = self.db.execute(
            f"SELECT seq,payload FROM queue WHERE room IN ({slots}) AND quarantined=0"
            " ORDER BY seq LIMIT 50", sorted(selected)).fetchall()
        return [r[0] for r in rows], [json.loads(self._unseal(r[1])) for r in rows]

    def ack(self, ids):
        with self.db:
            self.db.executemany("DELETE FROM queue WHERE seq=?", [(i,) for i in ids])

    def quarantine(self, kind, ids, reason):
        if kind not in ("messages", "gaps"):
            raise ValueError("invalid quarantine kind")
        table, column = ("queue", "seq") if kind == "messages" else ("gaps", "gid")
        reason = str(reason)[:64]
        with self.db:
            self.db.executemany(
                f"UPDATE {table} SET quarantined=1, quarantine_reason=?"
                f" WHERE {column}=? AND quarantined=0",
                [(reason, identifier) for identifier in ids])

    def quarantined_rooms(self):
        rooms = set()
        for table in ("queue", "gaps"):
            rooms.update(row[0] for row in self.db.execute(
                f"SELECT DISTINCT room FROM {table} WHERE quarantined=1"))
        return rooms

    def requeue_quarantine(self):
        with self.db:
            messages = self.db.execute(
                "UPDATE queue SET quarantined=0, quarantine_reason='' WHERE quarantined=1").rowcount
            gaps = self.db.execute(
                "UPDATE gaps SET quarantined=0, quarantine_reason='' WHERE quarantined=1").rowcount
        return messages + gaps

    def pending(self):
        return self.db.execute("SELECT count(*) FROM queue").fetchone()[0]

    def pending_room(self, room):
        return self.db.execute("SELECT count(*) FROM queue WHERE room=?", (room,)).fetchone()[0]

    def gaps(self, room=None):
        query = "SELECT gid,room,observed,previous_observed,reason,detail,epoch FROM gaps"
        params = ()
        if room is not None:
            query += " WHERE room=?"
            params = (room,)
        query += " ORDER BY rowid"
        result = []
        for row in self.db.execute(query, params).fetchall():
            result.append(dict(
                id=row[0], room=row[1], observed=row[2], previous_observed=row[3],
                reason=row[4], detail=json.loads(self._unseal(row[5])),
                epoch=self._optional_epoch(row[6])))
        return result

    def batch_gaps(self, selected, limit=50):
        if not selected or limit <= 0:
            return [], []
        slots = ",".join("?" for _ in selected)
        rows = self.db.execute(
            "SELECT gid,room,observed,previous_observed,reason,detail,epoch FROM gaps"
            f" WHERE room IN ({slots}) AND quarantined=0 ORDER BY rowid LIMIT ?",
            (*sorted(selected), limit)).fetchall()
        return [row[0] for row in rows], [
            dict(id=gid, room=room, observed=observed, previous_observed=previous,
                 reason=reason, detail=json.loads(self._unseal(detail)),
                 epoch=self._optional_epoch(epoch))
            for gid, room, observed, previous, reason, detail, epoch in rows
        ]

    def ack_gaps(self, ids):
        with self.db:
            self.db.executemany("DELETE FROM gaps WHERE gid=?", [(gid,) for gid in ids])


def health_payload(spool, source):
    groups = source.get("groups", [])
    allowed = {row["id"] for row in groups}
    binding = spool.get("binding", {}) or {}
    if not isinstance(binding, dict):
        binding = {}
    binding_mode = binding.get("mode", "unknown")
    if binding_mode not in ("bound", "foreground", "error", "unknown"):
        binding_mode = "unknown"
    bound_rooms = [room for room in binding.get("rooms", [])
                   if isinstance(room, str) and room in allowed]
    rooms = []
    quarantined_rooms = spool.quarantined_rooms()
    for row in groups:
        room = row["id"]
        room_health = spool.get("room_health:" + room, {}) or {}
        if not isinstance(room_health, dict):
            room_health = {}
        read_status = room_health.get("status")
        if read_status not in ("ready", "waiting", "error"):
            read_status = "unknown"
        fault = room_health.get("fault")
        if not isinstance(fault, str):
            fault = ""
        if room in quarantined_rooms:
            if read_status != "error":
                read_status = "error"
                fault = fault or "upload_rejected"
        rooms.append(dict(
            room=room,
            last_read=spool.get("last_read:" + room),
            last_new=spool.get("last_new:" + room),
            baseline=spool.get("last:" + room) is not None,
            pending=spool.pending_room(room),
            last_attempt=room_health.get("at"),
            status=read_status,
            fault=fault[:64],
        ))
    return dict(binding_mode=binding_mode, bound_rooms=bound_rooms, rooms=rooms)


def credential_id(api):
    value = getattr(api, "credential", None)
    return value if isinstance(value, str) and value else None


def record_conflict(api, spool, operation):
    """Latch an authoritative initial-heartbeat 409 as a binding conflict.

    Queue/gap evidence and selection tokens are retained. The current server
    also returns 409 for batch/cursor conflicts and read pauses, so callers must
    never use this for a message/gap upload 409.
    """
    if operation not in CONFLICT_OPERATIONS:
        raise ValueError("invalid conflict operation")
    state = dict(code=CONFLICT_CODE, operation=operation, at=now(),
                 action="rotate_credential")
    credential = credential_id(api)
    if credential is not None:
        state["credential"] = credential
    with spool.db:
        spool.set("conflict", state)
        # Keep the protocol-valid reader status fail-closed; the dedicated
        # "conflict" state carries the reason and requires operator action.
        spool.set("status", "error")
        # Revoke local capture immediately even if another path misses the gate.
        spool.set("lease_until", 0)
    spool.lease_until = 0
    spool.conflict_reported = False
    return state


def defer_conflict(spool, operation):
    """Back off a non-initial/heartbeat-or-upload 409 without latching.

    The next initial heartbeat decides whether this is a binding conflict. A
    structured server error code would avoid that extra heartbeat and make the
    cursor/batch, read-pause and binding cases distinguishable immediately.
    """
    if operation not in CONFLICT_OPERATIONS:
        raise ValueError("invalid conflict operation")
    retry_until = time.time() + CONFLICT_BACKOFF_SECONDS
    with spool.db:
        spool.set("retry_until", retry_until)
        # Do not keep reading under stale authorization while the heartbeat
        # result is unknown; a successful heartbeat renews the lease.
        spool.set("lease_until", 0)
    spool.lease_until = 0
    return retry_until


def clear_conflict(spool):
    """Operator-confirmed recovery: drop stale authorization, keep queued evidence."""
    with spool.db:
        spool.set("conflict", None)
        spool.set("selected", [])
        spool.set("epochs", {})
        spool.set("lease_until", 0)
        spool.set("retry_until", 0)
    spool.lease_until = 0
    spool.conflict_reported = False


def report_conflict(source, spool, state):
    if getattr(spool, "conflict_reported", False):
        return
    operation = state.get("operation") if isinstance(state, dict) else None
    if operation not in CONFLICT_OPERATIONS:
        operation = "unknown"
    print(source["platform"], "conflict", operation, "operator_action_required",
          "pending", spool.pending(), flush=True)
    spool.conflict_reported = True


def push(api, spool, base, selected, cursor):
    uploaded = 0
    # Bound each burst so one busy feed cannot starve the other platforms.
    for _ in range(10):
        ids, messages = spool.batch(selected)
        if not messages:
            break
        # After a lost receipt the next heartbeat gives the committed cursor.
        # Re-submission with the same message IDs is safe across process restarts.
        cursor += 1
        try:
            reply = api.post(dict(base, messages=messages, cursor=cursor))
        except BadBatch as exc:
            spool.quarantine("messages", ids, f"http_{exc.status}")
            print("quarantine messages", len(ids), f"http_{exc.status}",
                  "pending", spool.pending(), flush=True)
            return uploaded
        except PermissionError:
            raise
        except ssl.SSLError:
            raise
        except (ConnectionError, TimeoutError, http.client.HTTPException, OSError):
            retry_until, attempts, delay = transient_backoff(spool)
            print("transient messages", len(ids), "attempt", attempts,
                  "backoff", delay, "pending", spool.pending(), flush=True)
            return uploaded
        rejected = reply.get("rejected", [])
        message_ids = {message.get("id") for message in messages}
        if (not isinstance(rejected, list)
                or any(not isinstance(item, str) or item not in message_ids for item in rejected)
                or len(rejected) != len(set(rejected))
                or reply["cursor"] != cursor
                or reply["accepted"] + reply["duplicates"] + len(rejected) != len(messages)):
            raise ValueError("unconfirmed receipt")
        spool.ack(ids)
        uploaded += reply["accepted"]
        selected &= set(reply["selected"])
    return uploaded


def _gap_payload(gap):
    detail = gap.get("detail") or {}
    return dict(
        id=gap["id"], room=gap["room"], observed=gap["observed"],
        previous_observed=gap.get("previous_observed"), reason=gap["reason"],
        previous_rows=int(detail.get("previous_rows", 0)),
        current_rows=int(detail.get("current_rows", 0)),
        legacy_baseline=bool(detail.get("legacy_baseline", False)),
        epoch=gap.get("epoch"),
    )


def push_gaps(api, spool, base, selected, status):
    uploaded = 0
    for _ in range(10):
        ids, gaps = spool.batch_gaps(selected)
        if not gaps:
            break
        payload = [_gap_payload(gap) for gap in gaps]
        try:
            reply = api.post(dict(base, messages=[], gaps=payload, cursor=0,
                                  reader_status=status, health=health_payload(spool, base)))
        except BadBatch as exc:
            spool.quarantine("gaps", ids, f"http_{exc.status}")
            print("quarantine gaps", len(ids), f"http_{exc.status}",
                  "pending", spool.pending(), flush=True)
            return uploaded, selected
        except PermissionError:
            raise
        except ssl.SSLError:
            raise
        except (ConnectionError, TimeoutError, http.client.HTTPException, OSError):
            retry_until, attempts, delay = transient_backoff(spool)
            print("transient gaps", len(ids), "attempt", attempts,
                  "backoff", delay, "pending", spool.pending(), flush=True)
            return uploaded, selected
        rejected = reply.get("gaps_rejected", [])
        if (not isinstance(rejected, list)
                or any(not isinstance(item, str) for item in rejected)
                or len(rejected) != len(set(rejected))
                or not set(rejected).issubset({gap["id"] for gap in payload})
                or (reply.get("gaps_accepted", 0) + reply.get("gaps_duplicates", 0)
                    + len(rejected) != len(payload))):
            raise ValueError("unconfirmed gap receipt")
        spool.ack_gaps(ids)
        uploaded += reply.get("gaps_accepted", 0)
        selected = selected & set(reply["selected"])
    return uploaded, selected


async def cycle(api, source, spool, reader):
    allowed = validate(source)
    base = {k: source[k] for k in ("platform", "groups", "account")}
    conflict = spool.get("conflict")
    if conflict:
        recorded = conflict.get("credential") if isinstance(conflict, dict) else None
        recorded = recorded if isinstance(recorded, str) and recorded else None
        current = credential_id(api)
        # Only an explicit credential rotation acknowledges a latched conflict.
        # An old process keeps blocking instead of reclaiming the source after its
        # owner unbinds it. Queue, gaps and selection tokens stay intact regardless.
        if recorded and current and recorded != current:
            clear_conflict(spool)
            print(source["platform"], "conflict cleared", "credential rotated", flush=True)
        else:
            # No heartbeats and no reader while the conflict is unresolved.
            spool.lease_until = 0
            report_conflict(source, spool, conflict)
            return False
    catalog = {r["id"]: r["name"] for r in source["groups"]}
    if spool.get("catalog") != catalog:
        # A different title under a reused ID must not inherit offline permission.
        with spool.db:
            spool.set("selected", [])
            spool.set("catalog", catalog)
    status = spool.get("status", "waiting")
    retry_until = float(spool.get("retry_until", 0) or 0)
    try:
        lease_until = float(spool.get("lease_until", 0) or 0)
    except (TypeError, ValueError):
        lease_until = 0
    pong = None
    if retry_until <= time.time():
        try:
            pong = api.post(dict(base, messages=[], cursor=0, reader_status=status,
                                 health=health_payload(spool, source)))
            with spool.db:
                spool.set("retry_until", 0)
        except (PermissionError, ssl.SSLError):
            with spool.db:
                spool.set("selected", [])
            raise
        except Conflict:
            # Only this initial no-message/no-gap heartbeat is an authoritative
            # binding mismatch under the current server contract.
            report_conflict(source, spool, record_conflict(api, spool, "heartbeat"))
            return False
        except RateLimited as exc:
            with spool.db:
                spool.set("retry_until", time.time() + exc.retry_after)
            pong = None
        except (ConnectionError, TimeoutError, http.client.HTTPException, OSError):
            retry_until, attempts, delay = transient_backoff(spool)
            print(source["platform"], "transient", "heartbeat", "attempt", attempts,
                  "backoff", delay, "pending", spool.pending(), flush=True)
            pong = None
    if pong is not None:
        selected = allowed.intersection(pong["selected"])
        epochs = pong.get("epochs", {})
        if not isinstance(epochs, dict):
            epochs = {}
        lease = pong.get("lease_seconds")
        lease_until = (time.time() + lease
                       if type(lease) is int and MIN_LEASE_SECONDS <= lease <= MAX_LEASE_SECONDS
                       else 0)
        with spool.db:
            spool.set("selected", sorted(selected))
            spool.set("epochs", {room: token for room, token in epochs.items()
                                 if room in selected and isinstance(token, str) and token})
            spool.set("lease_until", lease_until)
    else:
        selected = allowed.intersection(spool.get("selected", []))
    if lease_until <= time.time():
        selected = set()
    # Reader loops/checkpoint writes consult this immutable per-cycle deadline.
    spool.lease_until = lease_until
    previous = status
    status = "waiting"
    if selected:
        try:
            status = await reader(source, spool, selected)
        except Exception as exc:
            # Native exceptions can include message bodies or authentication data.
            detail = str(exc) if isinstance(exc, LocalError) else ""
            print(source["platform"], "reader error", type(exc).__name__, detail, file=sys.stderr)
            status = "error"
    with spool.db:
        spool.set("status", status)
    accepted = 0
    gap_accepted = 0
    if pong is not None:
        operation = "heartbeat"
        try:
            if status != previous:
                pong = api.post(dict(base, messages=[], cursor=0, reader_status=status,
                                     health=health_payload(spool, source)))
                selected &= set(pong["selected"])
                epochs = pong.get("epochs", {})
                if not isinstance(epochs, dict):
                    epochs = {}
                lease = pong.get("lease_seconds")
                lease_until = (time.time() + lease
                               if type(lease) is int and MIN_LEASE_SECONDS <= lease <= MAX_LEASE_SECONDS
                               else 0)
                with spool.db:
                    spool.set("selected", sorted(selected))
                    spool.set("epochs", {room: token for room, token in epochs.items()
                                         if room in selected and isinstance(token, str) and token})
                    spool.set("lease_until", lease_until)
            operation = "messages"
            accepted = push(api, spool, base, selected, pong["cursor"])
            if transient_retry_pending(spool):
                return False
            operation = "gaps"
            gap_accepted, selected = push_gaps(api, spool, base, selected, status)
            if transient_retry_pending(spool):
                return False
        except PermissionError:
            raise
        except ssl.SSLError:
            raise
        except (ConnectionError, TimeoutError, http.client.HTTPException, OSError):
            retry_until, attempts, delay = transient_backoff(spool)
            print(source["platform"], "transient", operation, "attempt", attempts,
                  "backoff", delay, "pending", spool.pending(), flush=True)
            return False
        except RateLimited as exc:
            with spool.db:
                spool.set("retry_until", time.time() + exc.retry_after)
            print(source["platform"], status, "rate limited", "selected", len(selected),
                  "accepted", accepted, "gaps", gap_accepted, "pending", spool.pending(), flush=True)
            return False
        except Conflict:
            # 409 from a quick status heartbeat or a message/gap upload is not an
            # authoritative binding signal. Preserve all unacknowledged evidence,
            # stop this cycle, and let the next initial heartbeat reclassify it.
            retry_until = defer_conflict(spool, operation)
            print(source["platform"], "conflict", operation, "backoff",
                  max(1, int(retry_until - time.time())), "pending", spool.pending(), flush=True)
            return False
    if pong is not None and not transient_retry_pending(spool):
        clear_transient(spool)
    print(source["platform"], status, "online" if pong else "offline", "selected", len(selected),
          "accepted", accepted, "gaps", gap_accepted, "pending", spool.pending(), flush=True)
    return pong is not None and status != "error"


async def demo_reader(source, spool, selected):
    for room in selected:
        if not spool.get("last:" + room):
            event = dict(id="demo-v1", room=room, sender="demo", label="模拟用户",
                         body="本地只读采集器模拟测试，无真实聊天内容。", published=now())
            spool.append(room, [event], True)
    return "ready"


async def run(args):
    if args.demo:
        sources = [dict(platform=p, account="demo-collector", enabled=True,
                        groups=[dict(id="-1001234567890" if p == "telegram" else "demo-" + p,
                                     name="模拟测试群 " + p)]) for p in PLATFORMS]
        reader = demo_reader
    else:
        config = json.loads(args.config.read_text(encoding="utf-8-sig"))
        sources = [s for s in config["sources"] if s.get("enabled") is True]
        if not sources:
            print("All sources disabled.")
            return 0
        from readers import read
        reader = read
    api = Ingest(args.demo)
    folder = Path(os.environ["LOCALAPPDATA"]) / "PoolGuardCollector" / ("demo" if args.demo else "spool")
    folder.mkdir(parents=True, exist_ok=True)
    spools = {}
    for source in sources:
        validate(source)
        platform = source["platform"]
        if platform in spools:
            raise ValueError("duplicate platform")
        identity = digest([api.endpoint, api.device, platform, source["account"]])
        spools[platform] = Spool(folder / f"{identity}.sqlite")
    try:
        if args.requeue_quarantine:
            total = 0
            for platform, spool in spools.items():
                count = spool.requeue_quarantine()
                total += count
                print(platform, "requeued quarantine rows", count, flush=True)
            print("Requeued quarantine rows", total, flush=True)
            return 0
        while True:
            ok = True
            for source in sources:
                platform = source["platform"]
                try:
                    ok &= await cycle(api, source, spools[platform], reader)
                except Exception as exc:
                    detail = str(exc) if isinstance(exc, PermissionError) and str(exc).startswith("ingest ") else ""
                    print(platform, type(exc).__name__, detail, file=sys.stderr)
                    ok = False
            if args.once or args.demo:
                return 0 if ok else 1
            await asyncio.sleep(15)
    finally:
        for spool in spools.values():
            spool.db.close()


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    mode = parser.add_mutually_exclusive_group(required=True)
    mode.add_argument("--demo", action="store_true", help="synthetic fixtures only, single cycle")
    mode.add_argument("--config", type=Path, help="local JSON allowlist")
    parser.add_argument("--once", action="store_true")
    parser.add_argument("--requeue-quarantine", action="store_true",
                        help="clear local quarantine markers for configured sources, then exit")
    try:
        sys.exit(asyncio.run(run(parser.parse_args())))
    except KeyboardInterrupt:
        pass
    except Exception as exc:
        print("Collector configuration or storage error:", type(exc).__name__, file=sys.stderr)
        sys.exit(2)
