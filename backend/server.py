"""IAG's self-hosted configuration API. Python standard library only.

This service does not send BLE frames and does not contact the original vendor.
Open IDs are administrator-provisioned identities, not proof of a WeChat login.
"""
from __future__ import annotations

import argparse
from contextlib import contextmanager
from enum import IntEnum
import getpass
import hashlib
import hmac
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import ipaddress
import json
import os
from pathlib import Path
import re
import secrets
import socket
import sqlite3
import ssl
import threading
import time
from urllib.parse import parse_qs, urlsplit
import uuid

from cue_project import (CLOUD_POST_BYTES, MAX_BYTES_PER_ACCOUNT, MAX_PROJECTS_PER_ACCOUNT,
                         PROJECT_BYTES, PROJECT_ID, encode_project)

MAX_BODY_BYTES = 64 * 1024
MAX_FRAME_BYTES = 16 * 1024
SESSION_SECONDS = 24 * 60 * 60
SECRET_ITERATIONS = 260_000
SCHEMA_VERSION = 2
CLOUD_UPLOAD = "/api/arrangements/upload"
CLOUD_LIST = "/api/arrangements"
CLOUD_DOWNLOAD = "/api/arrangements/download"


class ColorType(IntEnum):
    FLASH = 1
    BREATHE = 2
    RANDOM = 3
    STEADY = 4
    RAINBOW = 5


class ApiError(Exception):
    def __init__(self, status: int, message: str):
        super().__init__(message)
        self.status = status


def text(value, name: str, maximum: int = 128, *, optional: bool = False) -> str:
    if value is None and optional:
        return ""
    if isinstance(value, bool) or not isinstance(value, (str, int)):
        raise ApiError(400, f"{name} must be a string or integer")
    result = str(value).strip()
    if (not result and not optional) or len(result) > maximum or any(ord(c) < 32 for c in result):
        raise ApiError(400, f"Invalid {name}")
    return result


def integer(value, name: str, minimum: int = 0, maximum: int = 2**31 - 1) -> int:
    if isinstance(value, bool):
        raise ApiError(400, f"Invalid {name}")
    if isinstance(value, str) and re.fullmatch(r"[0-9]+", value):
        value = int(value)
    if not isinstance(value, int) or not minimum <= value <= maximum:
        raise ApiError(400, f"Invalid {name}")
    return value


def color(value: str) -> str:
    if not isinstance(value, str):
        raise ApiError(400, "Invalid color")
    clean = value.removeprefix("#")
    if re.fullmatch(r"[0-9A-Fa-f]{3}", clean):
        clean = "".join(c * 2 for c in clean)
    if not re.fullmatch(r"[0-9A-Fa-f]{6}", clean):
        raise ApiError(400, "Invalid color")
    return "#" + clean.upper()


def raw_hex(value, *, maximum_bytes: int = MAX_FRAME_BYTES) -> str:
    if not isinstance(value, str) or not value or len(value) > maximum_bytes * 2:
        raise ApiError(400, "Invalid raw_hex")
    if len(value) % 2 or not re.fullmatch(r"[0-9A-Fa-f]+", value):
        raise ApiError(400, "raw_hex must contain complete hexadecimal bytes without separators")
    return value.upper()


def hash_secret(secret: str, salt: bytes) -> bytes:
    return hashlib.pbkdf2_hmac("sha256", secret.encode("utf-8"), salt, SECRET_ITERATIONS)


def validate_secret(secret) -> str:
    if not isinstance(secret, str) or not 12 <= len(secret) <= 256:
        raise ApiError(400, "secret must contain 12..256 characters")
    return secret


def token_hash(token: str) -> str:
    return hashlib.sha256(token.encode("utf-8")).hexdigest()


def web_origin(value: str) -> str:
    origin = urlsplit(value)
    loopback = origin.hostname in ("localhost", "127.0.0.1", "::1")
    if (not origin.hostname or origin.username is not None or origin.password is not None
            or value != f"{origin.scheme}://{origin.netloc}"
            or (origin.scheme != "https" and not (loopback and origin.scheme == "http"))):
        raise argparse.ArgumentTypeError("Use an exact HTTPS origin without a path, or a loopback HTTP origin")
    return value


def preset_values(name, rgb, kind, interval=None, value=None, *, enabled=True, sort_order=0):
    try:
        kind = ColorType(integer(kind, "color_type"))
    except ValueError as error:
        raise ApiError(400, "Unknown color_type") from error
    if interval is None:
        if kind in (ColorType.FLASH, ColorType.BREATHE):
            raise ApiError(400, "Flash/breathe presets require an explicit interval byte source")
        interval = 500 if kind == ColorType.RAINBOW else 0
    interval = integer(interval, "interval", 1 if kind == ColorType.RAINBOW else 0)
    if value is not None and kind != ColorType.STEADY:
        raise ApiError(400, "value is only supported by a steady preset")
    return (text(name, "name", 80), color(rgb), int(kind), interval,
            color(value) if value is not None else None, int(sort_order), int(enabled))


def json_object(raw):
    def unique_object(pairs):
        values = {}
        for key, value in pairs:
            if key in values:
                raise ValueError("Duplicate JSON key")
            values[key] = value
        return values

    def invalid_constant(value):
        raise ValueError(value)

    decoded = json.loads(raw.decode("utf-8"), object_pairs_hook=unique_object, parse_constant=invalid_constant)
    if not isinstance(decoded, dict):
        raise ApiError(400, "JSON body must be an object")
    return decoded


def cloud_project_data(project):
    try:
        name, raw = encode_project(project)
    except (UnicodeError, ValueError, RecursionError):
        raise ApiError(400, "Invalid IAG cue project") from None
    if len(raw) > PROJECT_BYTES:
        raise ApiError(413, "Project exceeds 4 MiB")
    return name, raw, hashlib.sha256(raw).hexdigest()


def insert_cloud_project(db, owner_id, validated_project):
    name, raw, digest = validated_project
    existing = db.execute("SELECT id,name,created_at FROM cloud_arrangements WHERE user_id=? AND content_hash=?",
                          (owner_id, digest)).fetchone()
    if existing is not None:
        return dict(existing)
    count, size = db.execute("SELECT COUNT(*),COALESCE(SUM(length(project)),0) FROM cloud_arrangements WHERE user_id=?",
                             (owner_id,)).fetchone()
    if count >= MAX_PROJECTS_PER_ACCOUNT or size + len(raw) > MAX_BYTES_PER_ACCOUNT:
        raise ApiError(409, "Account's cloud project storage is full")
    project_id = str(uuid.uuid4())
    created_at = time.time_ns() // 1_000_000
    db.execute("INSERT INTO cloud_arrangements(id,user_id,name,content_hash,project,created_at) VALUES(?,?,?,?,?,?)",
               (project_id, owner_id, name, digest, raw, created_at))
    return {"id": project_id, "name": name, "created_at": created_at}


class Store:
    def __init__(self, path):
        self.path = str(path)

    @contextmanager
    def connect(self):
        db = sqlite3.connect(self.path, timeout=5)
        db.row_factory = sqlite3.Row
        db.execute("PRAGMA foreign_keys=ON")
        try:
            yield db
            db.commit()
        except Exception:
            db.rollback()
            raise
        finally:
            db.close()

    def initialize(self):
        Path(self.path).parent.mkdir(parents=True, exist_ok=True)
        enum_values = ",".join(str(int(t)) for t in ColorType)
        with self.connect() as db:
            version = db.execute("PRAGMA user_version").fetchone()[0]
            if version not in (0, 1, SCHEMA_VERSION):
                raise ValueError(f"Unsupported database schema version {version}")
            if version == 0 and db.execute("SELECT name FROM sqlite_master WHERE type='table'").fetchone():
                raise ValueError("Refusing to initialize an existing unrelated database")
            db.execute("PRAGMA journal_mode=WAL")
            db.executescript(f"""
                BEGIN IMMEDIATE;
                CREATE TABLE IF NOT EXISTS users (
                    id INTEGER PRIMARY KEY,
                    open_id TEXT NOT NULL UNIQUE CHECK(length(open_id) BETWEEN 1 AND 128),
                    display_name TEXT NOT NULL,
                    secret_salt BLOB NOT NULL,
                    secret_hash BLOB NOT NULL,
                    created_at INTEGER NOT NULL
                );
                CREATE TABLE IF NOT EXISTS sessions (
                    token_hash TEXT PRIMARY KEY,
                    user_id INTEGER NOT NULL REFERENCES users(id) ON DELETE CASCADE,
                    expires_at INTEGER NOT NULL
                );
                CREATE INDEX IF NOT EXISTS sessions_user ON sessions(user_id);
                CREATE TABLE IF NOT EXISTS presets (
                    id INTEGER PRIMARY KEY,
                    name TEXT NOT NULL CHECK(length(name) BETWEEN 1 AND 80),
                    color TEXT NOT NULL CHECK(length(color)=7 AND substr(color,1,1)='#'
                        AND substr(color,2) NOT GLOB '*[^0-9A-F]*'),
                    color_type INTEGER NOT NULL CHECK(color_type IN ({enum_values})),
                    interval INTEGER NOT NULL CHECK(interval BETWEEN 0 AND 2147483647),
                    value TEXT CHECK(value IS NULL OR (length(value)=7 AND substr(value,1,1)='#'
                        AND substr(value,2) NOT GLOB '*[^0-9A-F]*')),
                    sort_order INTEGER NOT NULL DEFAULT 0,
                    enabled INTEGER NOT NULL DEFAULT 1 CHECK(enabled IN (0,1)),
                    CHECK(color_type != {int(ColorType.RAINBOW)} OR interval > 0),
                    CHECK(value IS NULL OR color_type = {int(ColorType.STEADY)})
                );
                CREATE TABLE IF NOT EXISTS area_mappings (
                    nums TEXT NOT NULL,
                    row TEXT NOT NULL,
                    col TEXT NOT NULL,
                    glow_code INTEGER NOT NULL CHECK(glow_code BETWEEN 0 AND 255),
                    PRIMARY KEY(nums,row,col)
                );
                CREATE TABLE IF NOT EXISTS sticks (
                    id INTEGER PRIMARY KEY,
                    user_id INTEGER NOT NULL REFERENCES users(id) ON DELETE CASCADE,
                    device_id TEXT NOT NULL,
                    mac TEXT NOT NULL UNIQUE,
                    code TEXT NOT NULL,
                    row TEXT NOT NULL,
                    site TEXT NOT NULL,
                    nums TEXT,
                    glow_code INTEGER CHECK(glow_code BETWEEN 0 AND 255),
                    updated_at INTEGER NOT NULL
                );
                CREATE INDEX IF NOT EXISTS sticks_user ON sticks(user_id);
                CREATE TABLE IF NOT EXISTS frame_logs (
                    id INTEGER PRIMARY KEY,
                    user_id INTEGER NOT NULL REFERENCES users(id) ON DELETE CASCADE,
                    stick_id INTEGER REFERENCES sticks(id) ON DELETE SET NULL,
                    device_id TEXT NOT NULL DEFAULT '',
                    direction TEXT NOT NULL CHECK(direction IN ('tx','rx')),
                    raw BLOB NOT NULL CHECK(length(raw) BETWEEN 1 AND {MAX_FRAME_BYTES}),
                    extensions TEXT NOT NULL DEFAULT '{{}}',
                    created_at INTEGER NOT NULL
                );
                CREATE INDEX IF NOT EXISTS frame_logs_user ON frame_logs(user_id,id);
                CREATE TABLE IF NOT EXISTS settings (
                    key TEXT PRIMARY KEY,
                    value TEXT NOT NULL
                );
                CREATE TABLE IF NOT EXISTS cloud_arrangements (
                    id TEXT PRIMARY KEY,
                    user_id INTEGER NOT NULL REFERENCES users(id) ON DELETE CASCADE,
                    name TEXT NOT NULL,
                    content_hash TEXT NOT NULL,
                    project BLOB NOT NULL CHECK(length(project) BETWEEN 1 AND {PROJECT_BYTES}),
                    created_at INTEGER NOT NULL,
                    enabled INTEGER NOT NULL DEFAULT 1 CHECK(enabled IN (0,1)),
                    published INTEGER NOT NULL DEFAULT 0 CHECK(published IN (0,1)),
                    UNIQUE(user_id,content_hash)
                );
                CREATE INDEX IF NOT EXISTS cloud_arrangements_user
                    ON cloud_arrangements(user_id,created_at DESC,id DESC);
                PRAGMA user_version={SCHEMA_VERSION};
            """)
            # SQLite apps on the previous v2 build can still read all of their original columns.
            columns = {row["name"] for row in db.execute("PRAGMA table_info(cloud_arrangements)")}
            if "enabled" not in columns:
                db.execute("ALTER TABLE cloud_arrangements ADD COLUMN enabled INTEGER NOT NULL DEFAULT 1 CHECK(enabled IN (0,1))")
            if "published" not in columns:
                db.execute("ALTER TABLE cloud_arrangements ADD COLUMN published INTEGER NOT NULL DEFAULT 0 CHECK(published IN (0,1))")

    def check_schema(self):
        with self.connect() as db:
            columns = {row["name"] for row in db.execute("PRAGMA table_info(cloud_arrangements)")}
            if db.execute("PRAGMA user_version").fetchone()[0] != SCHEMA_VERSION or not {"enabled", "published"} <= columns:
                raise ValueError("Run init to initialize or upgrade this service's database first")

    def create_user(self, open_id, secret, display_name=""):
        open_id = text(open_id, "openId")
        secret = validate_secret(secret)
        display_name = text(display_name or open_id, "display_name", 80)
        salt = secrets.token_bytes(16)
        with self.connect() as db:
            db.execute("INSERT INTO users(open_id,display_name,secret_salt,secret_hash,created_at) VALUES(?,?,?,?,?)",
                       (open_id, display_name, salt, hash_secret(secret, salt), int(time.time())))

    def delete_user(self, open_id):
        with self.connect() as db:
            return db.execute("DELETE FROM users WHERE open_id=?", (text(open_id, "openId"),)).rowcount

    def set_preset(self, preset_id, name, rgb, kind, interval=None, value=None, *, enabled=True, sort_order=0):
        values = preset_values(name, rgb, kind, interval, value, enabled=enabled, sort_order=sort_order)
        with self.connect() as db:
            db.execute("""INSERT INTO presets(id,name,color,color_type,interval,value,sort_order,enabled)
                VALUES(?,?,?,?,?,?,?,?) ON CONFLICT(id) DO UPDATE SET name=excluded.name,color=excluded.color,
                color_type=excluded.color_type,interval=excluded.interval,value=excluded.value,
                sort_order=excluded.sort_order,enabled=excluded.enabled""",
                (integer(preset_id, "id", 1), *values))

    def seed_presets(self):
        with self.connect() as db:
            if db.execute("SELECT 1 FROM presets LIMIT 1").fetchone():
                raise ValueError("Presets already exist; refusing to replace them")
        for preset in [(1, "应援橙", "#FF8C00", ColorType.STEADY, 0),
                       (2, "心跳红", "#FF0000", ColorType.BREATHE, 5),
                       (3, "闪光白", "#FFFFFF", ColorType.FLASH, 3),
                       (4, "彩环", "#FF0000", ColorType.RAINBOW, 500),
                       (5, "随机", "#000000", ColorType.RANDOM, 0)]:
            self.set_preset(*preset)

    def set_area(self, nums, row, col, glow_code):
        values = (text(nums, "nums", 80), text(row, "row", 80), text(col, "col", 80),
                  integer(glow_code, "glow_code", 0, 255))
        with self.connect() as db:
            db.execute("""INSERT INTO area_mappings(nums,row,col,glow_code) VALUES(?,?,?,?)
                ON CONFLICT(nums,row,col) DO UPDATE SET glow_code=excluded.glow_code""", values)

    def set_setting(self, key, value):
        with self.connect() as db:
            db.execute("INSERT INTO settings(key,value) VALUES(?,?) ON CONFLICT(key) DO UPDATE SET value=excluded.value",
                       (key, json.dumps(value, ensure_ascii=False)))


class LoginLimiter:
    """Bound failed logins by peer and identity. Cleared on success; never logs inputs."""
    def __init__(self):
        self.lock = threading.Lock()
        self.attempts = {}

    def check(self, key):
        now = time.monotonic()
        with self.lock:
            self.attempts = {k: (stamp, count) for k, (stamp, count) in self.attempts.items() if now - stamp < 60}
            if self.attempts.get(key, (now, 0))[1] >= 5:
                raise ApiError(429, "Too many failed login attempts; retry later")

    def fail(self, key):
        with self.lock:
            stamp, count = self.attempts.get(key, (time.monotonic(), 0))
            self.attempts[key] = (stamp, count + 1)

    def success(self, key):
        with self.lock:
            self.attempts.pop(key, None)


class Application:
    def __init__(self, store: Store, web_origins=()):
        store.check_schema()
        self.store = store
        self.limiter = LoginLimiter()
        self.web_origins = frozenset(web_origins)

    def verify_credentials(self, db, body, peer):
        open_id = text(body.get("openId"), "openId")
        secret = validate_secret(body.get("secret"))
        keys = (("peer", peer), ("identity", token_hash(open_id)))
        for key in keys:
            self.limiter.check(key)
        user = db.execute("SELECT * FROM users WHERE open_id=?", (open_id,)).fetchone()
        # Same expensive derivation for unknown users; no user enumeration response.
        actual = hash_secret(secret, user["secret_salt"] if user else b"\0" * 16)
        if user is None or not hmac.compare_digest(actual, user["secret_hash"]):
            for key in keys:
                self.limiter.fail(key)
            raise ApiError(401, "Invalid login credentials")
        for key in keys:
            self.limiter.success(key)
        return user

    def login(self, body, peer):
        with self.store.connect() as db:
            user = self.verify_credentials(db, body, peer)
            token = secrets.token_urlsafe(32)
            expires = int(time.time()) + SESSION_SECONDS
            db.execute("DELETE FROM sessions WHERE user_id=? OR expires_at<=?", (user["id"], int(time.time())))
            db.execute("INSERT INTO sessions(token_hash,user_id,expires_at) VALUES(?,?,?)",
                       (token_hash(token), user["id"], expires))
            return {"token": token, "openId": user["open_id"], "expires_at": expires,
                    "display_name": user["display_name"]}

    def upload_arrangement(self, body, peer):
        with self.store.connect() as db:
            user = self.verify_credentials(db, body, peer)
            validated = cloud_project_data(body.get("project"))
            db.execute("BEGIN IMMEDIATE")
            owner = db.execute("SELECT id FROM users WHERE id=? AND open_id=? AND secret_salt=? AND secret_hash=?",
                               (user["id"], user["open_id"], user["secret_salt"], user["secret_hash"])).fetchone()
            if owner is None:
                raise ApiError(401, "Invalid login credentials")
            return insert_cloud_project(db, owner["id"], validated)

    @staticmethod
    def authenticate(db, headers):
        token = headers.get("token", "")
        open_id = headers.get("openId", "")
        if not isinstance(token, str) or not 16 <= len(token) <= 256 or not open_id or len(open_id) > 128:
            raise ApiError(401, "Authentication required")
        user = db.execute("""SELECT u.* FROM users u JOIN sessions s ON u.id=s.user_id
            WHERE s.token_hash=? AND s.expires_at>? AND u.open_id=?""",
            (token_hash(token), int(time.time()), open_id)).fetchone()
        if user is None:
            raise ApiError(401, "Invalid or expired session")
        return user

    @staticmethod
    def owned_stick(db, user_id, identifier):
        identifier = integer(identifier, "stick_id", 1)
        stick = db.execute("SELECT * FROM sticks WHERE id=? AND user_id=?", (identifier, user_id)).fetchone()
        if stick is None:
            raise ApiError(404, "Stick not found")
        return stick

    @staticmethod
    def stick_data(stick):
        return {key: stick[key] for key in ("id", "device_id", "mac", "code", "row", "site", "nums", "glow_code", "updated_at")} | {"seat_image": ""}

    def dispatch(self, method, path, body, headers, peer="local"):
        if path == "/health" and method == "GET":
            return {"status": "ok"}
        if path == "/app/loginByOpenId":
            if method != "POST":
                raise ApiError(405, "Use POST")
            return self.login(body, peer)
        if path == CLOUD_UPLOAD:
            if method != "POST":
                raise ApiError(405, "Use POST")
            return self.upload_arrangement(body, peer)
        if path in (CLOUD_LIST, CLOUD_DOWNLOAD) and method != "GET":
            raise ApiError(405, "Use GET")
        writes = {"/api/index/stickBind", "/api/index/getArea", "/api/index/recordFrame", "/app/logout"}
        if path in writes and method != "POST":
            raise ApiError(405, "Use POST")
        with self.store.connect() as db:
            if path in writes:
                # Ownership lookup and mutation are one transaction, including concurrent binds.
                db.execute("BEGIN IMMEDIATE")
            user = self.authenticate(db, headers)
            user_id = user["id"]
            if path == CLOUD_LIST:
                rows = db.execute("SELECT id,name,created_at FROM cloud_arrangements WHERE user_id=? AND enabled=1 ORDER BY created_at DESC,id DESC",
                                  (user_id,))
                return {"projects": [dict(row) for row in rows]}
            if path == CLOUD_DOWNLOAD:
                project_id = body.get("id")
                if not isinstance(project_id, str) or not PROJECT_ID.fullmatch(project_id):
                    raise ApiError(400, "Invalid project ID")
                row = db.execute("SELECT project FROM cloud_arrangements WHERE user_id=? AND id=? AND enabled=1",
                                 (user_id, project_id)).fetchone()
                if row is None:
                    raise ApiError(404, "Project not found")
                return {"project": json.loads(row["project"])}
            if path == "/app/logout":
                db.execute("DELETE FROM sessions WHERE token_hash=?", (token_hash(headers["token"]),))
                return {}
            if path == "/api/index/getColor":
                presets = []
                for row in db.execute("SELECT id,name,color,color_type,interval,value FROM presets WHERE enabled=1 ORDER BY sort_order,id"):
                    preset = dict(row)
                    if preset["value"] is None:
                        del preset["value"]
                    presets.append(preset)
                return {"colors": presets}
            if path == "/app/profile/queryProfilePanel":
                count = db.execute("SELECT COUNT(*) FROM sticks WHERE user_id=?", (user_id,)).fetchone()[0]
                return {"openId": user["open_id"], "display_name": user["display_name"], "stick_count": count}
            if path == "/api/index/stickBind":
                device_id = text(body.get("id"), "id", 160)
                mac = raw_hex(body.get("mac"), maximum_bytes=256)
                code, row, site = [text(body.get(k), k, 80) for k in ("code", "row", "site")]
                existing = db.execute("SELECT * FROM sticks WHERE mac=?", (mac,)).fetchone()
                if existing is not None and existing["user_id"] != user_id:
                    raise ApiError(409, "Stick is already bound to another account")
                db.execute("""INSERT INTO sticks(user_id,device_id,mac,code,row,site,updated_at)
                    VALUES(?,?,?,?,?,?,?) ON CONFLICT(mac) DO UPDATE SET device_id=excluded.device_id,
                    code=excluded.code,row=excluded.row,site=excluded.site,nums=NULL,glow_code=NULL,
                    updated_at=excluded.updated_at WHERE sticks.user_id=excluded.user_id""", (user_id, device_id, mac, code, row, site, int(time.time())))
                stick = db.execute("SELECT * FROM sticks WHERE mac=?", (mac,)).fetchone()
                if stick["user_id"] != user_id:
                    raise ApiError(409, "Stick is already bound to another account")
                return {"stick_id": stick["id"], "stick": self.stick_data(stick)}
            if path == "/api/index/getArea":
                stick = self.owned_stick(db, user_id, body.get("stick_id"))
                nums, row, col = [text(body.get(k), k, 80) for k in ("nums", "row", "col")]
                if row != stick["row"] or col != stick["site"]:
                    raise ApiError(409, "Area request does not match the bound row/site")
                area = db.execute("SELECT glow_code FROM area_mappings WHERE nums=? AND row=? AND col=?", (nums, row, col)).fetchone()
                if area is None:
                    raise ApiError(404, "Seat area mapping has not been configured")
                db.execute("UPDATE sticks SET nums=?,glow_code=?,updated_at=? WHERE id=?", (nums, area["glow_code"], int(time.time()), stick["id"]))
                return {"stick_id": stick["id"], "glow_code": area["glow_code"]}
            if path == "/api/index/stick":
                sticks = db.execute("SELECT * FROM sticks WHERE user_id=? ORDER BY id", (user_id,))
                return {"sticks": [self.stick_data(stick) for stick in sticks]}
            if path == "/api/index/stickInfo":
                return self.stick_data(self.owned_stick(db, user_id, body.get("id", body.get("stick_id"))))
            if path == "/api/index/getNum":
                if body.get("stick_id") is not None:
                    self.owned_stick(db, user_id, body["stick_id"])
                return {"nums": [row[0] for row in db.execute("SELECT DISTINCT nums FROM area_mappings ORDER BY nums")]}
            if path == "/api/index/recordFrame":
                stick_id = body.get("stick_id")
                if stick_id is not None:
                    stick_id = self.owned_stick(db, user_id, stick_id)["id"]
                device_id = text(body.get("device_id"), "device_id", 160, optional=True)
                direction = body.get("direction")
                if direction not in ("tx", "rx"):
                    raise ApiError(400, "direction must be tx or rx")
                raw = bytes.fromhex(raw_hex(body.get("raw_hex")))
                extensions = body.get("extensions", {})
                if not isinstance(extensions, dict):
                    raise ApiError(400, "extensions must be an object")
                # No semantic guesses: index 8 is recorded as an uninterpreted observation.
                extensions = dict(extensions)
                extensions["observed_byte_index_8"] = raw[8] if len(raw) > 8 else None
                cursor = db.execute("""INSERT INTO frame_logs(user_id,stick_id,device_id,direction,raw,extensions,created_at)
                    VALUES(?,?,?,?,?,?,?)""", (user_id, stick_id, device_id, direction, raw,
                    json.dumps(extensions, ensure_ascii=False, allow_nan=False), int(time.time())))
                return {"log_id": cursor.lastrowid}
            if path == "/api/index/getLogs":
                limit = integer(body.get("limit", 50), "limit", 1, 200)
                before_id = integer(body.get("before_id", 2**63 - 1), "before_id", 1, 2**63 - 1)
                logs = []
                for row in db.execute("SELECT * FROM frame_logs WHERE user_id=? AND id<? ORDER BY id DESC LIMIT ?", (user_id, before_id, limit)):
                    logs.append({"id": row["id"], "stick_id": row["stick_id"], "device_id": row["device_id"],
                                 "direction": row["direction"], "raw_hex": bytes(row["raw"]).hex().upper(),
                                 "extensions": json.loads(row["extensions"]), "created_at": row["created_at"]})
                return {"logs": logs, "next_before_id": logs[-1]["id"] if len(logs) == limit else None}
            if path == "/api/index/getAnnouncement":
                setting = db.execute("SELECT value FROM settings WHERE key='announcements'").fetchone()
                return {"announcements": json.loads(setting[0]) if setting else []}
            if path in ("/api/index/checkVersion", "/api/index/compareVersion"):
                setting = db.execute("SELECT value FROM settings WHERE key='version'").fetchone()
                version = json.loads(setting[0]) if setting else {}
                current = integer(body.get("versionCode", body.get("version_code", 0)), "versionCode")
                available = bool(version) and version["version_code"] > current
                return dict(version, has_update=available, update_available=available)
            raise ApiError(404, "Unknown endpoint")


class Handler(BaseHTTPRequestHandler):
    # Each request closes the connection; no unbounded keep-alive threads.
    protocol_version = "HTTP/1.0"
    server_version = "IAGConfig/1"
    sys_version = ""
    cors_origin = None

    def setup(self):
        self.request.settimeout(10)
        super().setup()

    def log_message(self, format, *args):
        # Base logging can echo query strings. Credentials/headers/body are never printed.
        pass

    def do_GET(self):
        self.handle_api("GET")

    def do_POST(self):
        self.handle_api("POST")

    def allow_cloud_origin(self):
        values = self.headers.get_all("Origin", [])
        if values:
            if len(values) != 1 or values[0] not in self.server.application.web_origins:
                raise ApiError(403, "Origin is not allowed for project uploads")
            self.cors_origin = values[0]

    def do_OPTIONS(self):
        try:
            if self.path != CLOUD_UPLOAD:
                raise ApiError(405, "Method not allowed")
            self.allow_cloud_origin()
            headers = self.headers.get("Access-Control-Request-Headers", "").lower().split(",")
            if (not self.cors_origin or self.headers.get("Access-Control-Request-Method") != "POST"
                    or any(header.strip() not in ("", "content-type") for header in headers)):
                raise ApiError(403, "Upload preflight is not allowed")
            self.reply(200, {"code": 200, "msg": "ok", "data": {}})
        except ApiError as error:
            self.reply(error.status, {"code": error.status, "msg": str(error), "data": {}})

    def do_PUT(self):
        self.reply(405, {"code": 405, "msg": "Method not allowed", "data": {}})

    do_DELETE = do_PUT
    do_PATCH = do_PUT

    def reply(self, status, payload):
        raw = json.dumps(payload, ensure_ascii=False, allow_nan=False, separators=(",", ":")).encode("utf-8")
        self.send_response(status)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(raw)))
        self.send_header("Cache-Control", "no-store")
        self.send_header("X-Content-Type-Options", "nosniff")
        if self.cors_origin:
            self.send_header("Access-Control-Allow-Origin", self.cors_origin)
            self.send_header("Vary", "Origin")
            if self.command == "OPTIONS" and status == 200:
                self.send_header("Access-Control-Allow-Methods", "POST")
                self.send_header("Access-Control-Allow-Headers", "Content-Type")
        self.send_header("Connection", "close")
        self.end_headers()
        self.wfile.write(raw)

    def handle_api(self, method):
        try:
            if len(self.path) > 2048:
                raise ApiError(414, "Request target too long")
            target = urlsplit(self.path)
            if target.scheme or target.netloc or target.fragment:
                raise ApiError(400, "Invalid request target")
            is_cloud_upload = target.path == CLOUD_UPLOAD
            if is_cloud_upload:
                self.allow_cloud_origin()
                if target.query:
                    raise ApiError(400, "Upload credentials and project belong in the JSON body")
            query = parse_qs(target.query, keep_blank_values=True, max_num_fields=32)
            if any(len(values) != 1 for values in query.values()):
                raise ApiError(400, "Duplicate query parameter")
            body = {key: values[0] for key, values in query.items()}
            if any(len(self.headers.get_all(key, [])) > 1 for key in ("token", "openId")):
                raise ApiError(400, "Duplicate authentication header")
            if self.headers.get("Transfer-Encoding"):
                raise ApiError(400, "Transfer-Encoding is not supported")
            lengths = self.headers.get_all("Content-Length", [])
            if len(lengths) > 1:
                raise ApiError(400, "Duplicate Content-Length")
            length = integer(lengths[0] if lengths else 0, "Content-Length", 0)
            if length > (CLOUD_POST_BYTES if is_cloud_upload else MAX_BODY_BYTES):
                raise ApiError(413, "Request body too large")
            if length:
                if method != "POST" or self.headers.get_content_type() != "application/json":
                    raise ApiError(415, "Use an application/json POST body")
                raw = self.rfile.read(length)
                if len(raw) != length:
                    raise ApiError(400, "Incomplete request body")
                decoded = json_object(raw)
                if set(body).intersection(decoded):
                    raise ApiError(400, "Duplicate query/body parameter")
                body.update(decoded)
            data = self.server.application.dispatch(method, target.path, body, self.headers, self.client_address[0])
            self.reply(200, {"code": 200, "msg": "ok", "data": data})
        except ApiError as error:
            self.reply(error.status, {"code": error.status, "msg": str(error), "data": {}})
        except (UnicodeError, json.JSONDecodeError, ValueError, RecursionError):
            self.reply(400, {"code": 400, "msg": "Malformed request", "data": {}})
        except (TimeoutError, socket.timeout):
            self.reply(408, {"code": 408, "msg": "Request timed out", "data": {}})
        except sqlite3.Error:
            self.reply(503, {"code": 503, "msg": "Storage unavailable", "data": {}})
        except (ConnectionError, BrokenPipeError):
            return


class Server(ThreadingHTTPServer):
    daemon_threads = True
    request_queue_size = 32

    def __init__(self, address, application, handler=Handler):
        self.application = application
        self.workers = threading.BoundedSemaphore(32)
        super().__init__(address, handler)

    def process_request(self, request, client_address):
        self.workers.acquire()
        try:
            super().process_request(request, client_address)
        except BaseException:
            self.workers.release()
            raise

    def process_request_thread(self, request, client_address):
        try:
            super().process_request_thread(request, client_address)
        finally:
            self.workers.release()


def parser():
    result = argparse.ArgumentParser(description=__doc__)
    result.add_argument("--db", type=Path, default=Path("data/iag.sqlite3"))
    commands = result.add_subparsers(dest="command", required=True)
    commands.add_parser("init")
    commands.add_parser("seed-presets")
    create = commands.add_parser("create-user")
    create.add_argument("--open-id", required=True)
    create.add_argument("--display-name", default="")
    create.add_argument("--secret-env", help="Read bootstrap secret from this environment variable; otherwise prompt")
    delete = commands.add_parser("delete-user")
    delete.add_argument("--open-id", required=True)
    preset = commands.add_parser("set-preset")
    preset.add_argument("--id", type=int, required=True)
    preset.add_argument("--name", required=True)
    preset.add_argument("--color", required=True)
    preset.add_argument("--type", type=int, choices=[int(t) for t in ColorType], required=True)
    preset.add_argument("--interval", type=int)
    preset.add_argument("--value")
    preset.add_argument("--sort-order", type=int, default=0)
    preset.add_argument("--disabled", action="store_true")
    area = commands.add_parser("set-area")
    for key in ("nums", "row", "col"):
        area.add_argument("--" + key, required=True)
    area.add_argument("--glow-code", type=int, required=True)
    notice = commands.add_parser("set-announcement")
    notice.add_argument("--text", required=True)
    version = commands.add_parser("set-version")
    version.add_argument("--version-code", type=int, required=True)
    version.add_argument("--version-name", required=True)
    version.add_argument("--download-url", required=True)
    serve = commands.add_parser("serve")
    serve.add_argument("--host", default="127.0.0.1")
    serve.add_argument("--port", type=int, default=8080)
    serve.add_argument("--tls-cert", type=Path)
    serve.add_argument("--tls-key", type=Path)
    serve.add_argument("--web-origin", action="append", type=web_origin, default=[],
                       help="Exact web editor origin allowed to upload projects (repeatable)")
    return result


def main(argv=None):
    args = parser().parse_args(argv)
    store = Store(args.db)
    if args.command == "init":
        store.initialize()
    else:
        store.check_schema()
        if args.command == "create-user":
            secret = os.environ.get(args.secret_env) if args.secret_env else getpass.getpass("Bootstrap secret (12+ characters): ")
            store.create_user(args.open_id, secret, args.display_name)
        elif args.command == "delete-user":
            store.delete_user(args.open_id)
        elif args.command == "seed-presets":
            store.seed_presets()
        elif args.command == "set-preset":
            store.set_preset(args.id, args.name, args.color, args.type, args.interval, args.value,
                             enabled=not args.disabled, sort_order=args.sort_order)
        elif args.command == "set-area":
            store.set_area(args.nums, args.row, args.col, args.glow_code)
        elif args.command == "set-announcement":
            store.set_setting("announcements", [{"text": text(args.text, "text", 4000)}])
        elif args.command == "set-version":
            url = urlsplit(args.download_url)
            if url.scheme != "https" or not url.hostname or url.username or url.password:
                raise ValueError("download-url must be an HTTPS URL without credentials")
            store.set_setting("version", {"version_code": integer(args.version_code, "version_code", 1),
                              "version_name": text(args.version_name, "version_name", 80), "download_url": args.download_url})
        elif args.command == "serve":
            if bool(args.tls_cert) != bool(args.tls_key):
                raise ValueError("Provide both tls-cert and tls-key")
            loopback = args.host == "localhost"
            try:
                loopback = loopback or ipaddress.ip_address(args.host).is_loopback
            except ValueError:
                pass
            if not loopback and not args.tls_cert:
                raise ValueError("Non-loopback listeners require TLS; otherwise bind loopback behind an HTTPS reverse proxy")
            server = Server((args.host, args.port), Application(store, args.web_origin))
            if args.tls_cert:
                context = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
                context.minimum_version = ssl.TLSVersion.TLSv1_2
                context.load_cert_chain(str(args.tls_cert), str(args.tls_key))
                server.socket = context.wrap_socket(server.socket, server_side=True)
            print("IAG configuration service listening; request/credential logging disabled", flush=True)
            try:
                server.serve_forever()
            except KeyboardInterrupt:
                pass
            finally:
                server.server_close()
    return 0


if __name__ == "__main__":
    try:
        raise SystemExit(main())
    except (ApiError, ValueError, sqlite3.Error) as error:
        # No database rows, credentials, or SQL parameter values in console output.
        print(f"Configuration failed: {type(error).__name__}")
        raise SystemExit(2)
