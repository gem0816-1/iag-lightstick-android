"""Cloud arrangement management, the legacy API, and the authenticated relay origin."""

import argparse
import hashlib
import json
import os
import re
import secrets
import shutil
import sqlite3
import ssl
from pathlib import Path
from urllib.parse import urlsplit

from apk_release import APK_CONTENT_TYPE, APK_FILENAME, MAX_APK_BYTES, MAX_VERSION_CODE, ApkReleases
from cue_project import CLOUD_POST_BYTES, MAX_BYTES_PER_ACCOUNT, PROJECT_ID
from preset_admin import AdminHandler, AdminSessions, PREFIX, SESSION_SECONDS, load_frontend
from server import ApiError, Application, Handler, Server, Store, cloud_project_data, insert_cloud_project, integer, text, web_origin

APP_PREFIX = "/iag-api"
MOBILE_PREFIX = "/iag-mobile/"
COOKIE = "__Secure-iag-arrangements"
PROJECT_ROUTE = re.compile("api/projects/(" + PROJECT_ID.pattern + ")")
APK_ROUTE = re.compile(f"app/({APK_FILENAME.pattern})")
RELEASE_ROUTE = re.compile(r"api/releases/([1-9][0-9]{0,9})/(apk|notes)")
PROJECT_QUERY = re.compile("id=(" + PROJECT_ID.pattern + ")")
FIELDS = "id,name,created_at,enabled,published,content_hash"


def project_summary(row):
    return {"id": row["id"], "name": row["name"], "created_at": row["created_at"],
            "enabled": bool(row["enabled"]), "published": bool(row["published"]),
            "version": f'"{row["content_hash"]}-{row["enabled"]}-{row["published"]}"'}


def find_project(db, owner, project_id, *, content=False):
    fields = FIELDS + ",project" if content else FIELDS
    row = db.execute(f"SELECT {fields} FROM cloud_arrangements WHERE user_id=? AND id=?",
                     (owner, project_id)).fetchone()
    if row is None:
        raise ApiError(404, "找不到这个云端工程。")
    return row


class ArrangementAdmin:
    def __init__(self, application, origin, frontend, publisher_open_id, releases):
        self.application = application
        self.store = application.store
        self.origin = origin
        self.publisher_open_id = publisher_open_id
        self.releases = releases
        self.sessions = AdminSessions(self.store)
        self.index, self.notices, self.assets = load_frontend(frontend)

    def login(self, data, peer):
        try:
            with self.store.connect() as db:
                user = self.application.verify_credentials(db, data, peer)
        except ApiError as error:
            if error.status == 429:
                raise ApiError(429, "尝试次数过多，请一分钟后再试。") from error
            raise ApiError(401, "账号或登录密钥不正确。") from error
        return self.sessions.issue(user)

    def list_projects(self, session):
        with self.store.connect() as db:
            owner = self.sessions.owner(db, session)
            rows = db.execute(f"SELECT {FIELDS} FROM cloud_arrangements WHERE user_id=? ORDER BY created_at DESC,id DESC",
                              (owner,))
            can_publish = session.open_id == self.publisher_open_id
            return {"projects": [project_summary(row) for row in rows], "csrf": session.csrf, "openId": session.open_id,
                    "canPublish": can_publish, "canRelease": can_publish and self.releases is not None}

    def release_access(self, session):
        if self.releases is None:
            raise ApiError(404, "版本发布暂未启用。")
        if session.open_id != self.publisher_open_id:
            raise ApiError(403, "此账号无权发布版本。")
        with self.store.connect() as db:
            self.sessions.owner(db, session)
        return self.releases

    def public_projects(self, project_id=None):
        owner = (self.publisher_open_id,)
        visible = "user_id=(SELECT id FROM users WHERE open_id=?) AND enabled=1 AND published=1"
        with self.store.connect() as db:
            if project_id is None:
                rows = db.execute(f"SELECT id,name,created_at FROM cloud_arrangements WHERE {visible} "
                                  "ORDER BY created_at DESC,id DESC", owner)
                return {"projects": [dict(row) for row in rows]}
            row = db.execute(f"SELECT project FROM cloud_arrangements WHERE {visible} AND id=?",
                             (*owner, project_id)).fetchone()
            if row is None:
                raise ApiError(404, "工程暂不可下载。")
            return {"project": json.loads(row["project"])}

    def read_project(self, session, project_id):
        with self.store.connect() as db:
            owner = self.sessions.owner(db, session)
            row = find_project(db, owner, project_id, content=True)
            return {"project": json.loads(row["project"])}

    def create_project(self, session, data):
        validated = cloud_project_data(data.get("project"))
        with self.store.connect() as db:
            db.execute("BEGIN IMMEDIATE")
            owner = self.sessions.owner(db, session)
            saved = insert_cloud_project(db, owner, validated)
            return project_summary(find_project(db, owner, saved["id"]))

    def change_project(self, session, project_id, version, changes=None):
        if not version:
            raise ApiError(428, "请刷新列表后再操作。")
        flags = ("enabled", "published")
        if changes is not None and (not changes or changes.keys() - {"name", "project", *flags}
                                    or any(key in changes and type(changes[key]) is not bool for key in flags)):
            raise ApiError(400, "请核对需要修改的字段。")
        with self.store.connect() as db:
            db.execute("BEGIN IMMEDIATE")
            owner = self.sessions.owner(db, session)
            if changes is not None and "published" in changes and session.open_id != self.publisher_open_id:
                raise ApiError(403, "此账号无权公开工程。")
            has_content_change = changes is not None and ("name" in changes or "project" in changes)
            row = find_project(db, owner, project_id, content=has_content_change)
            if project_summary(row)["version"] != version:
                raise ApiError(412, "工程已更新，请刷新列表后再试。")
            if changes is None:
                db.execute("DELETE FROM cloud_arrangements WHERE user_id=? AND id=?", (owner, project_id))
                return {}
            if has_content_change:
                self.replace_content(db, owner, row, changes)
            for key in flags:
                if key in changes:
                    db.execute(f"UPDATE cloud_arrangements SET {key}=? WHERE user_id=? AND id=?",
                               (int(changes[key]), owner, project_id))
            return project_summary(find_project(db, owner, project_id))

    @staticmethod
    def replace_content(db, owner, row, changes):
        project = changes["project"] if "project" in changes else json.loads(row["project"])
        if not isinstance(project, dict):
            raise ApiError(400, "请选择有效的 .iagcue.json 编排文件。")
        if "name" in changes:
            project = project | {"timeline_name": text(changes["name"], "工程名称", 160)}
        name, raw, digest = cloud_project_data(project)
        size = db.execute("SELECT COALESCE(SUM(length(project)),0) FROM cloud_arrangements WHERE user_id=? AND id<>?",
                          (owner, row["id"])).fetchone()[0]
        if size + len(raw) > MAX_BYTES_PER_ACCOUNT:
            raise ApiError(409, "此账号的云端编排空间已满。")
        duplicate = db.execute("SELECT 1 FROM cloud_arrangements WHERE user_id=? AND content_hash=? AND id<>?",
                               (owner, digest, row["id"])).fetchone()
        if duplicate:
            raise ApiError(409, "此账号已有内容完全相同的工程。")
        db.execute("UPDATE cloud_arrangements SET name=?, project=?, content_hash=? WHERE user_id=? AND id=?",
                   (name, raw, digest, owner, row["id"]))


class ArrangementHandler(AdminHandler):
    server_version = "IAGArrangements/1"
    body_limit = CLOUD_POST_BYTES
    cookie_name = COOKIE

    def frontend_app(self):
        return self.server.arrangement_admin

    def route_api(self, path):
        admin = self.frontend_app()
        method = self.command
        read_request = method in ("GET", "HEAD")
        if not read_request and self.headers.get_all("Origin", []) != [admin.origin]:
            raise ApiError(403, "请求来源不匹配。")
        if path == "api/login" and method == "POST":
            peer = self.headers.get("X-Real-IP", self.client_address[0])[:64]
            token = admin.login(self.body(), peer)
            self.send_json(200, {}, cookie=self.cookie(token, SESSION_SECONDS))
            return
        token = self.session_token()
        session = admin.sessions.require(token)
        if not read_request and not secrets.compare_digest(
                self.headers.get("X-IAG-CSRF", "").encode("latin-1"), session.csrf.encode("ascii")):
            raise ApiError(403, "请刷新网页后重试。")
        match = PROJECT_ROUTE.fullmatch(path)
        if path == "api/logout" and method == "POST":
            admin.sessions.revoke(token)
            self.send_json(200, {}, cookie=self.cookie("", 0))
        elif path == "api/projects" and method == "GET":
            self.send_json(200, admin.list_projects(session))
        elif path == "api/releases" and method in ("GET", "POST"):
            releases = admin.release_access(session)
            result = releases.catalog() if method == "GET" else self.upload_release(releases)
            self.send_json(200, result)
        elif release_match := RELEASE_ROUTE.fullmatch(path):
            releases = admin.release_access(session)
            code = integer(release_match[1], "versionCode", 1, MAX_VERSION_CODE)
            if release_match[2] == "apk" and read_request:
                apk = releases.archive(code)
                self.send_mobile_file(apk, APK_CONTENT_TYPE, attachment=apk.name, private=True)
            elif release_match[2] == "notes" and method == "PATCH":
                self.send_json(200, releases.save_note(code, self.body()))
            else:
                raise ApiError(405, "请求方法无效。")
        elif path == "api/projects" and method == "POST":
            self.send_json(201, admin.create_project(session, self.body()))
        elif match and method == "GET":
            self.send_json(200, admin.read_project(session, match[1]))
        elif match and method in ("PATCH", "DELETE"):
            changes = self.body() if method == "PATCH" else None
            self.send_json(200, admin.change_project(session, match[1], self.headers.get("If-Match"), changes))
        else:
            raise ApiError(404, "找不到该接口。")

    def upload_release(self, releases):
        lengths = self.headers.get_all("Content-Length", [])
        if len(lengths) != 1 or self.headers.get_all("Transfer-Encoding"):
            raise ApiError(400, "APK 上传长度无效。")
        size = integer(lengths[0], "Content-Length", 1)
        if size > MAX_APK_BYTES:
            raise ApiError(413, "APK 不能超过 128 MiB。")
        if self.headers.get_all("Content-Type") != [APK_CONTENT_TYPE]:
            raise ApiError(415, "请选择 APK 文件。")
        return releases.upload(self.rfile, size)

    @staticmethod
    def cookie(token, age):
        return f"{COOKIE}={token}; Path={PREFIX}; Max-Age={age}; Secure; HttpOnly; SameSite=Strict"

    def send_mobile_file(self, path, content_type, *, attachment=None, private=False):
        try:
            file = path.open("rb")
        except FileNotFoundError:
            raise ApiError(404, "找不到文件。") from None
        with file:
            self.send_response(200)
            self.send_header("Content-Type", content_type)
            self.send_header("Content-Length", str(os.fstat(file.fileno()).st_size))
            self.send_header("Cache-Control", "public, max-age=31536000, immutable" if attachment and not private else "no-store")
            self.send_header("X-Content-Type-Options", "nosniff")
            if attachment:
                self.send_header("Content-Disposition", f'attachment; filename="{attachment}"')
            self.end_headers()
            if self.command == "GET":
                shutil.copyfileobj(file, self.wfile, length=64 * 1024)

    def handle_mobile(self):
        try:
            keys = self.headers.get_all("X-IAG-Edge-Key", [])
            config = self.server.mobile_config
            if not config or len(keys) != 1 or len(keys[0]) != 64:
                raise ApiError(404, "找不到该接口。")
            digest = hashlib.sha256(keys[0].encode("latin-1")).hexdigest()
            allowed_digests, library_file, public_files = config
            if not any(secrets.compare_digest(digest, expected) for expected in allowed_digests):
                raise ApiError(404, "找不到该接口。")
            if self.command not in ("GET", "HEAD"):
                raise ApiError(405, "请求方法无效。")
            target = urlsplit(self.path)
            path = target.path.removeprefix(MOBILE_PREFIX)
            if target.scheme or target.netloc or target.fragment or len(self.path) > 256:
                raise ApiError(400, "请求地址无效。")
            if path == "cloud/arrangements/download":
                match = PROJECT_QUERY.fullmatch(target.query)
                if not match:
                    raise ApiError(400, "工程标识无效。")
                data = self.frontend_app().public_projects(match[1])
            elif target.query:
                raise ApiError(400, "请求地址无效。")
            elif path == "cloud/arrangements":
                data = self.frontend_app().public_projects()
            elif path == "library.json":
                return self.send_mobile_file(library_file, "application/json; charset=utf-8")
            elif path == "app/latest.json":
                return self.send_mobile_file(public_files / "latest.json", "application/json; charset=utf-8")
            elif match := APK_ROUTE.fullmatch(path):
                return self.send_mobile_file(public_files / match[1], "application/vnd.android.package-archive", attachment=match[1])
            else:
                raise ApiError(404, "找不到该接口。")
            raw = json.dumps({"code": 200, "msg": "ok", "data": data}, ensure_ascii=False,
                             separators=(",", ":")).encode("utf-8")
            self.send_content(200, raw, "application/json; charset=utf-8")
        except ApiError as error:
            self.send_json(error.status, {"code": error.status, "msg": str(error), "data": {}})
        except sqlite3.Error:
            self.send_json(503, {"code": 503, "msg": "服务暂不可用。", "data": {}})
        except (BrokenPipeError, ConnectionResetError, TimeoutError):
            return

    def handle_request(self):
        if self.path.startswith(MOBILE_PREFIX):
            self.handle_mobile()
            return
        if self.path.startswith(APP_PREFIX + "/"):
            self.path = self.path.removeprefix(APP_PREFIX)
            original_method = getattr(Handler, "do_" + self.command, None)
            if original_method is not None:
                original_method(self)
            else:
                self.send_json(405, {"message": "请求方法无效。"})
            return
        super().handle_request()

    do_GET = do_HEAD = do_POST = do_PUT = do_PATCH = do_DELETE = do_OPTIONS = handle_request


def build_server(db, frontend, origin, port, web_origins=(), *, publisher_open_id=None,
                 edge_key_sha256=None, library_file=None, public_files=None, releases=None):
    has_mobile = edge_key_sha256 is not None or library_file is not None
    allowed_digests = (edge_key_sha256,) if isinstance(edge_key_sha256, str) else tuple(edge_key_sha256 or ())
    if has_mobile and (not publisher_open_id or not allowed_digests
                       or not all(re.fullmatch(r"[0-9a-f]{64}", digest) for digest in allowed_digests)
                       or library_file is None or public_files is None):
        raise ValueError("Mobile relay requires a publisher, edge key hashes, library and update directory")
    if releases is not None and not publisher_open_id:
        raise ValueError("APK releases require a publisher")
    application = Application(Store(db), web_origins)
    admin = ArrangementAdmin(application, origin, frontend, publisher_open_id, releases)
    server = Server(("127.0.0.1", port), application, ArrangementHandler)
    server.arrangement_admin = admin
    server.mobile_config = (allowed_digests, library_file, public_files) if has_mobile else None
    return server


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--db", type=Path, required=True)
    parser.add_argument("--frontend", type=Path, required=True)
    parser.add_argument("--origin", type=web_origin, required=True)
    parser.add_argument("--web-origin", action="append", type=web_origin, default=[])
    parser.add_argument("--port", type=int, default=18082)
    parser.add_argument("--publisher-open-id")
    parser.add_argument("--edge-key-sha256", action="append")
    parser.add_argument("--library-file", type=Path)
    parser.add_argument("--public-files", type=Path)
    parser.add_argument("--release-tools", type=Path)
    parser.add_argument("--release-signer-sha256")
    parser.add_argument("--tls-cert", type=Path)
    parser.add_argument("--tls-key", type=Path)
    args = parser.parse_args()
    if bool(args.tls_cert) != bool(args.tls_key):
        parser.error("Provide both --tls-cert and --tls-key")
    releases = None
    if args.release_tools or args.release_signer_sha256:
        if not (args.public_files and args.release_tools and args.release_signer_sha256):
            parser.error("APK releases require --public-files, --release-tools and --release-signer-sha256")
        releases = ApkReleases(args.public_files, args.release_tools, args.release_signer_sha256)
    with build_server(args.db, args.frontend, args.origin, args.port, args.web_origin,
                      publisher_open_id=args.publisher_open_id, edge_key_sha256=args.edge_key_sha256,
                      library_file=args.library_file, public_files=args.public_files, releases=releases) as server:
        if args.tls_cert:
            tls = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
            tls.minimum_version = ssl.TLSVersion.TLSv1_2
            tls.load_cert_chain(args.tls_cert, args.tls_key)
            server.socket = tls.wrap_socket(server.socket, server_side=True)
        server.serve_forever()


if __name__ == "__main__":
    main()
