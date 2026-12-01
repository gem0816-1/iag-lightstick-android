"""Same-origin admin page for the presets consumed by the IAG app."""

import argparse
import hashlib
import json
import logging
import re
import secrets
import sqlite3
import threading
import time
from dataclasses import dataclass
from http.cookies import CookieError, SimpleCookie
from pathlib import Path
from urllib.parse import urlsplit

from server import (ApiError, Application, Handler, Server, Store, integer, json_object,
                    preset_values, text, token_hash, web_origin)

PREFIX = "/iag-admin/"
COOKIE = "__Secure-iag-preset-admin"
SESSION_SECONDS = 8 * 60 * 60
BODY_LIMIT = 4096
FIELDS = "name,color,color_type,interval,value,sort_order,enabled"
COUNTER_KEY = "preset_admin_last_id"
ROW_PATH = re.compile(r"api/presets/([1-9][0-9]{0,9})")
ASSET_TYPES = {".css": "text/css; charset=utf-8", ".js": "text/javascript; charset=utf-8"}


@dataclass(frozen=True)
class Session:
    identity: tuple[int, bytes]
    csrf: str
    expires: float
    open_id: str


class AdminSessions:
    def __init__(self, store):
        self.store = store
        self.sessions = {}
        self.lock = threading.Lock()

    def issue(self, user):
        token = secrets.token_urlsafe(32)
        now = time.monotonic()
        session = Session((user["id"], bytes(user["secret_hash"])), secrets.token_urlsafe(32),
                          now + SESSION_SECONDS, user["open_id"])
        with self.lock:
            self.sessions = {key: entry for key, entry in self.sessions.items() if entry.expires > now}
            if len(self.sessions) >= 64:
                self.sessions.pop(next(iter(self.sessions)))
            self.sessions[token_hash(token)] = session
        return token

    def revoke(self, token):
        with self.lock:
            self.sessions.pop(token_hash(token), None)

    @staticmethod
    def owner(db, session):
        row = db.execute("SELECT id, secret_hash FROM users WHERE open_id=?", (session.open_id,)).fetchone()
        if row is None or (row["id"], bytes(row["secret_hash"])) != session.identity:
            raise ApiError(401, "登录已失效，请重新登录。")
        return row["id"]

    def require(self, token):
        with self.lock:
            session = self.sessions.get(token_hash(token))
        if session and session.expires > time.monotonic():
            try:
                with self.store.connect() as db:
                    self.owner(db, session)
                return session
            except ApiError:
                self.revoke(token)
                raise
        raise ApiError(401, "请先登录。")


def load_frontend(frontend):
    index = (frontend / "index.html").read_bytes()
    notices = (frontend / "licenses.txt").read_bytes()
    if index.count(b"@@CSP_NONCE@@") != 2:
        raise ValueError("Admin HTML is missing its nonce placeholders")
    assets = {
        "assets/" + asset.name: (asset.read_bytes(), ASSET_TYPES[asset.suffix])
        for asset in (frontend / "assets").iterdir()
        if asset.is_file() and re.fullmatch(r"admin-[A-Z0-9]+\.(?:css|js)", asset.name)
    }
    if {content_type for _, content_type in assets.values()} != set(ASSET_TYPES.values()):
        raise ValueError("Build the admin JavaScript and CSS before starting the server")
    return index, notices, assets


def serialize(row):
    preset = dict(row)
    preset["enabled"] = bool(preset["enabled"])
    raw = json.dumps(preset, sort_keys=True, ensure_ascii=True).encode("ascii")
    preset["version"] = '"' + hashlib.sha256(raw).hexdigest() + '"'
    return preset


def form_values(data):
    enabled = data.get("enabled", True)
    if not isinstance(enabled, bool):
        raise ApiError(400, "请选择启用或停用状态。")
    try:
        sort_order = integer(data.get("sort_order", 0), "sort_order", -(2**31))
        return preset_values(data.get("name"), data.get("color"), data.get("color_type"),
                             data.get("interval"), data.get("value"), enabled=enabled, sort_order=sort_order)
    except ApiError as error:
        raise ApiError(400, "请检查名称、颜色、灯效类型和间隔。") from error


class PresetAdmin:
    def __init__(self, store, open_id, origin, frontend):
        self.store = store
        self.open_id = open_id
        self.origin = origin
        self.authentication = Application(store)
        self.sessions = AdminSessions(store)
        self.index, self.notices, self.assets = load_frontend(frontend)

    def login(self, data, peer):
        limiter = self.authentication.limiter
        peer_key = ("peer", peer)
        if not isinstance(data.get("openId"), str) or data["openId"].strip() != self.open_id:
            limiter.check(peer_key)
            limiter.fail(peer_key)
            raise ApiError(401, "管理员账号或登录密钥不正确。")
        try:
            with self.store.connect() as db:
                user = self.authentication.verify_credentials(db, data, peer)
        except ApiError as error:
            if error.status == 429:
                raise ApiError(429, "尝试次数过多，请一分钟后再试。") from error
            raise ApiError(401, "管理员账号或登录密钥不正确。") from error
        return self.sessions.issue(user)

    def list_presets(self, session):
        with self.store.connect() as db:
            rows = db.execute(f"SELECT id,{FIELDS} FROM presets ORDER BY sort_order,id")
            return {"presets": [serialize(row) for row in rows], "csrf": session.csrf}

    def create_preset(self, data):
        values = form_values(data)
        with self.store.connect() as db:
            db.execute("BEGIN IMMEDIATE")
            highest = db.execute("SELECT coalesce(max(id), 0) FROM presets").fetchone()[0]
            last = db.execute("SELECT value FROM settings WHERE key=?", (COUNTER_KEY,)).fetchone()
            preset_id = max(highest, int(last[0]) if last else 0) + 1
            if preset_id > 2**31 - 1:
                raise ApiError(409, "可用的预设编号已用完。")
            db.execute(f"INSERT INTO presets(id,{FIELDS}) VALUES(?,?,?,?,?,?,?,?)", (preset_id, *values))
            db.execute("INSERT INTO settings(key,value) VALUES(?,?) ON CONFLICT(key) DO UPDATE SET value=excluded.value",
                       (COUNTER_KEY, str(preset_id)))
            return serialize(db.execute(f"SELECT id,{FIELDS} FROM presets WHERE id=?", (preset_id,)).fetchone())

    def change_preset(self, preset_id, version, method, data):
        if not version:
            raise ApiError(428, "请刷新列表后再操作。")
        with self.store.connect() as db:
            db.execute("BEGIN IMMEDIATE")
            row = db.execute(f"SELECT id,{FIELDS} FROM presets WHERE id=?", (preset_id,)).fetchone()
            if row is None or serialize(row)["version"] != version:
                raise ApiError(412, "这条预设已被修改或删除，请刷新列表后再试。")
            if method == "DELETE":
                db.execute("DELETE FROM presets WHERE id=?", (preset_id,))
                return {}
            if method == "PATCH":
                if set(data) != {"enabled"} or not isinstance(data["enabled"], bool):
                    raise ApiError(400, "请选择启用或停用状态。")
                db.execute("UPDATE presets SET enabled=? WHERE id=?", (int(data["enabled"]), preset_id))
            else:
                db.execute("UPDATE presets SET name=?,color=?,color_type=?,interval=?,value=?,sort_order=?,enabled=? WHERE id=?",
                           (*form_values(data), preset_id))
            return serialize(db.execute(f"SELECT id,{FIELDS} FROM presets WHERE id=?", (preset_id,)).fetchone())


class AdminHandler(Handler):
    server_version = "IAGPresetAdmin/1"
    body_limit = BODY_LIMIT
    cookie_name = COOKIE

    def frontend_app(self):
        return self.server.application

    def send_content(self, status, raw, content_type, *, cookie=None, nonce=None, asset=False):
        self.send_response(status)
        self.send_header("Content-Type", content_type)
        self.send_header("Content-Length", str(len(raw)))
        self.send_header("Cache-Control", "public, max-age=31536000, immutable" if asset else "no-store")
        self.send_header("X-Content-Type-Options", "nosniff")
        self.send_header("X-Frame-Options", "DENY")
        self.send_header("Referrer-Policy", "no-referrer")
        self.send_header("Cross-Origin-Resource-Policy", "same-origin")
        if nonce:
            self.send_header("Content-Security-Policy",
                             f"default-src 'none'; script-src 'nonce-{nonce}' 'strict-dynamic'; "
                             "style-src 'self' 'unsafe-inline'; "
                             "img-src 'self' data:; connect-src 'self'; base-uri 'none'; "
                             "frame-ancestors 'none'; form-action 'self'")
        if cookie:
            self.send_header("Set-Cookie", cookie)
        self.end_headers()
        if self.command != "HEAD":
            self.wfile.write(raw)

    def send_json(self, status, payload, *, cookie=None):
        raw = json.dumps(payload, ensure_ascii=True, allow_nan=False).encode("ascii")
        self.send_content(status, raw, "application/json; charset=utf-8", cookie=cookie)

    def body(self):
        lengths = self.headers.get_all("Content-Length", [])
        if len(lengths) != 1 or self.headers.get("Transfer-Encoding"):
            raise ApiError(400, "请求内容无效。")
        size = integer(lengths[0], "Content-Length", 1)
        if size > self.body_limit:
            raise ApiError(413, "请求内容过长。")
        if self.headers.get_content_type() != "application/json":
            raise ApiError(415, "请求必须使用 JSON。")
        raw = self.rfile.read(size)
        if len(raw) != size:
            raise ApiError(400, "请求内容不完整。")
        return json_object(raw)

    def session_token(self):
        jar = SimpleCookie()
        jar.load(self.headers.get("Cookie", ""))
        token = jar[self.cookie_name].value if self.cookie_name in jar else ""
        return token if re.fullmatch(r"[A-Za-z0-9_-]{43}", token) else ""

    def route_api(self, path):
        app = self.server.application
        method = self.command
        if method != "GET" and self.headers.get_all("Origin", []) != [app.origin]:
            raise ApiError(403, "请求来源不匹配。")
        if path == "api/login" and method == "POST":
            peer = self.headers.get("X-Real-IP", self.client_address[0])[:64]
            token = app.login(self.body(), peer)
            self.send_json(200, {}, cookie=f"{COOKIE}={token}; Path={PREFIX}; Max-Age={SESSION_SECONDS}; "
                                          "Secure; HttpOnly; SameSite=Strict")
            return
        token = self.session_token()
        session = app.sessions.require(token)
        if method != "GET" and not secrets.compare_digest(
                self.headers.get("X-IAG-CSRF", "").encode("latin-1"), session.csrf.encode("ascii")):
            raise ApiError(403, "请刷新管理页后重试。")
        if path == "api/logout" and method == "POST":
            app.sessions.revoke(token)
            self.send_json(200, {}, cookie=f"{COOKIE}=; Path={PREFIX}; Max-Age=0; Secure; HttpOnly; SameSite=Strict")
        elif path == "api/presets" and method == "GET":
            self.send_json(200, app.list_presets(session))
        elif path == "api/presets" and method == "POST":
            self.send_json(201, app.create_preset(self.body()))
        elif (match := ROW_PATH.fullmatch(path)) and method in ("PUT", "PATCH", "DELETE"):
            data = {} if method == "DELETE" else self.body()
            self.send_json(200, app.change_preset(integer(match[1], "id", 1), self.headers.get("If-Match"), method, data))
        else:
            raise ApiError(404, "找不到该接口。")

    def handle_request(self):
        try:
            target = urlsplit(self.path)
            if target.scheme or target.netloc or not target.path.startswith(PREFIX):
                raise ApiError(404, "找不到该页面。")
            path = target.path.removeprefix(PREFIX)
            if path.startswith("api/"):
                if target.query or target.fragment:
                    raise ApiError(400, "请求地址无效。")
                self.route_api(path)
                return
            if self.command not in ("GET", "HEAD"):
                raise ApiError(405, "请求方法无效。")
            app = self.frontend_app()
            if not path:
                nonce = secrets.token_urlsafe(18)
                self.send_content(200, app.index.replace(b"@@CSP_NONCE@@", nonce.encode("ascii")),
                                  "text/html; charset=utf-8", nonce=nonce)
            elif path == "licenses.txt":
                self.send_content(200, app.notices, "text/plain; charset=utf-8")
            elif path in app.assets:
                raw, content_type = app.assets[path]
                self.send_content(200, raw, content_type, asset=True)
            else:
                raise ApiError(404, "找不到该页面。")
        except ApiError as error:
            self.send_json(error.status, {"message": str(error)})
        except (UnicodeError, ValueError, CookieError, RecursionError):
            self.send_json(400, {"message": "请求格式无效。"})
        except sqlite3.Error:
            logging.exception("Admin SQLite operation failed")
            self.send_json(503, {"message": "数据库暂时不可用，请稍后重试。"})
        except (ConnectionError, TimeoutError):
            return

    do_GET = do_HEAD = do_POST = do_PUT = do_PATCH = do_DELETE = do_OPTIONS = handle_request


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--db", type=Path, required=True)
    parser.add_argument("--frontend", type=Path, required=True)
    parser.add_argument("--admin-open-id", type=lambda value: text(value, "openId"), required=True)
    parser.add_argument("--origin", type=web_origin, required=True)
    parser.add_argument("--port", type=int, default=18081)
    args = parser.parse_args(argv)
    app = PresetAdmin(Store(args.db), args.admin_open_id, args.origin, args.frontend)
    with Server(("127.0.0.1", args.port), app, AdminHandler) as server:
        server.serve_forever()


if __name__ == "__main__":
    main()
