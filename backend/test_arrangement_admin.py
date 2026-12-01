import hashlib
import http.client
import json
import secrets
import tempfile
import threading
import unittest
from pathlib import Path
from unittest.mock import Mock

from apk_release import APK_CONTENT_TYPE, MAX_APK_BYTES
from arrangement_admin import build_server
from server import Application, Store, cloud_project_data, insert_cloud_project


def sample(name, color="#FF5000"):
    return {"version": 1, "fps": {"numerator": 25, "denominator": 1}, "duration_frames": 25,
            "timeline_name": name, "cues": [{"start_frame": 0, "end_frame": 25, "mode": "solid", "color": color}]}


class ArrangementAdminTest(unittest.TestCase):
    origin = "https://rrnn.example"

    @classmethod
    def setUpClass(cls):
        temp = tempfile.TemporaryDirectory(prefix="iag-arrangement-admin-")
        root = Path(temp.name).resolve(strict=True)
        assert root.parent == Path(tempfile.gettempdir()).resolve(strict=True)
        cls.addClassCleanup(temp.cleanup)
        frontend = root / "dist"
        assets = frontend / "assets"
        assets.mkdir(parents=True)
        (frontend / "index.html").write_text('<meta content="@@CSP_NONCE@@"><script nonce="@@CSP_NONCE@@"></script>', encoding="utf-8")
        (frontend / "licenses.txt").write_text("Fixture", encoding="utf-8")
        (assets / "admin-EXAMPLE1.js").write_text("// fixture", encoding="utf-8")
        (assets / "admin-EXAMPLE1.css").write_text("/* fixture */", encoding="utf-8")
        cls.database = root / "cloud.sqlite3"
        cls.store = Store(cls.database)
        cls.store.initialize()
        cls.secret = secrets.token_urlsafe(25)
        cls.store.create_user("alice", cls.secret)
        cls.store.create_user("bob", cls.secret)
        cls.edge_key = secrets.token_hex(32)
        cls.second_edge_key = secrets.token_hex(32)
        library = root / "library.json"
        library.write_text('{"libraryVersion":1,"arrangements":[]}', encoding="utf-8")
        files = root / "updates"
        files.mkdir()
        (files / "latest.json").write_text('{"versionCode":42}', encoding="utf-8")
        (files / "iag-lightstick-42.apk").write_bytes(b"apk fixture")
        cls.releases = Mock()
        cls.releases.catalog.return_value = {"latest": {"versionCode": 42}, "versions": [{"versionCode": 42}]}
        cls.releases.upload.side_effect = lambda stream, size: {"received": stream.read(size).decode("ascii")}
        cls.releases.archive.return_value = files / "iag-lightstick-42.apk"
        cls.releases.save_note.side_effect = lambda _, data: {"notes": data["notes"]}
        cls.server = build_server(cls.database, frontend, cls.origin, 0, ["https://editor.example"],
                                  publisher_open_id="alice", edge_key_sha256=[
                                      hashlib.sha256(key.encode()).hexdigest() for key in (cls.edge_key, cls.second_edge_key)
                                  ],
                                  library_file=library, public_files=files, releases=cls.releases)
        cls.addClassCleanup(cls.server.server_close)
        cls.thread = threading.Thread(target=cls.server.serve_forever, daemon=True)
        cls.thread.start()
        cls.addClassCleanup(cls.server.shutdown)

    def request(self, path, method="GET", data=None, headers=None):
        headers = dict(headers or {})
        body = data if isinstance(data, bytes) else json.dumps(data).encode("utf-8") if data is not None else None
        if data is not None and not isinstance(data, bytes):
            headers["Content-Type"] = "application/json"
        connection = http.client.HTTPConnection(*self.server.server_address, timeout=5)
        try:
            connection.request(method, path, body, headers)
            response = connection.getresponse()
            raw = response.read()
            decoded = json.loads(raw) if raw and response.headers.get_content_type() == "application/json" else raw
            return response.status, decoded, response.headers
        finally:
            connection.close()

    def web_session(self, user):
        status, _, headers = self.request("/iag-admin/api/login", "POST",
                                          {"openId": user, "secret": self.secret}, {"Origin": self.origin})
        self.assertEqual(200, status)
        cookie = headers["Set-Cookie"]
        self.assertIn("Secure; HttpOnly; SameSite=Strict", cookie)
        auth = {"Cookie": cookie.split(";", 1)[0], "Origin": self.origin}
        status, listing, _ = self.request("/iag-admin/api/projects", headers=auth)
        self.assertEqual(200, status)
        self.assertEqual(user, listing["openId"])
        auth["X-IAG-CSRF"] = listing["csrf"]
        return auth

    def test_same_owner_crud_and_android_visibility(self):
        route = "/iag-admin/api/projects"
        self.assertEqual(401, self.request(route)[0])
        mobile_status, login, _ = self.request("/iag-api/app/loginByOpenId", "POST",
                                                 {"openId": "alice", "secret": self.secret})
        self.assertEqual(200, mobile_status)
        mobile = {key: login["data"][key] for key in ("token", "openId")}
        alice = self.web_session("alice")
        bob = self.web_session("bob")
        self.assertEqual(403, self.request(route, "POST", {"project": sample("blocked")},
                                           alice | {"Origin": "https://other.example"})[0])
        self.assertEqual(400, self.request(route, "POST", {"project": {"not": "a cue sheet"}}, alice)[0])
        status, created, _ = self.request(route, "POST", {"project": sample("original")}, alice)
        self.assertEqual(201, status)
        item = route + "/" + created["id"]
        download = "/iag-api/api/arrangements/download?id=" + created["id"]
        self.assertEqual([], self.request(route, headers=bob)[1]["projects"])
        self.assertEqual(404, self.request(item, headers=bob)[0])
        self.assertEqual(404, self.request(item, "DELETE", headers=bob | {"If-Match": created["version"]})[0])
        self.assertEqual("original", self.request(download, headers=mobile)[1]["data"]["project"]["timeline_name"])

        status, edited, _ = self.request(item, "PATCH", {"name": "revision", "project": sample("ignored", "#00FF00")},
                                          alice | {"If-Match": created["version"]})
        self.assertEqual(200, status)
        self.assertEqual(created["id"], edited["id"])
        self.assertEqual(412, self.request(item, "DELETE", headers=alice | {"If-Match": created["version"]})[0])
        self.assertEqual(sample("revision", "#00FF00"), self.request(download, headers=mobile)[1]["data"]["project"])
        status, disabled, _ = self.request(item, "PATCH", {"enabled": False}, alice | {"If-Match": edited["version"]})
        self.assertEqual(200, status)
        self.assertEqual([], self.request("/iag-api/api/arrangements", headers=mobile)[1]["data"]["projects"])
        self.assertEqual(404, self.request(download, headers=mobile)[0])
        self.assertEqual(200, self.request(item, headers=alice)[0])
        status, enabled, _ = self.request(item, "PATCH", {"enabled": True}, alice | {"If-Match": disabled["version"]})
        self.assertEqual(200, status)
        self.assertEqual(200, self.request(download, headers=mobile)[0])
        self.assertEqual(200, self.request(item, "DELETE", headers=alice | {"If-Match": enabled["version"]})[0])
        self.assertEqual(404, self.request(download, headers=mobile)[0])
        self.assertEqual(200, self.request("/iag-admin/api/logout", "POST", headers=alice)[0])
        self.assertEqual(401, self.request(route, headers=alice)[0])
        self.assertEqual(200, self.request("/iag-api/api/arrangements", headers=mobile)[0])

    def test_release_requires_publisher_session_origin_and_csrf(self):
        route = "/iag-admin/api/releases"
        alice, bob = self.web_session("alice"), self.web_session("bob")
        self.assertFalse(self.request("/iag-admin/api/projects", headers=bob)[1]["canRelease"])
        self.assertTrue(self.request("/iag-admin/api/projects", headers=alice)[1]["canRelease"])
        self.assertEqual(401, self.request(route)[0])
        self.assertEqual(403, self.request(route, headers=bob)[0])
        self.assertEqual({"latest": {"versionCode": 42}, "versions": [{"versionCode": 42}]},
                         self.request(route, headers=alice)[1])
        self.releases.upload.reset_mock()
        self.assertEqual(403, self.request(route, "POST", b"apk", bob | {"Content-Type": APK_CONTENT_TYPE})[0])
        self.assertEqual(403, self.request(route, "POST", b"apk", alice | {"X-IAG-CSRF": "wrong"})[0])
        self.assertEqual(403, self.request(route, "POST", b"apk", alice | {"Origin": "https://other.example"})[0])
        self.assertEqual(413, self.request(route, "POST", b"apk", alice | {
            "Content-Length": str(MAX_APK_BYTES + 1), "Content-Type": APK_CONTENT_TYPE,
        })[0])
        self.assertEqual(415, self.request(route, "POST", {"apk": "json"}, alice)[0])
        self.releases.upload.assert_not_called()
        status, result, _ = self.request(route, "POST", b"apk", alice | {"Content-Type": APK_CONTENT_TYPE})
        self.assertEqual((200, {"received": "apk"}), (status, result))

    def test_management_download_and_notes_are_private_to_publisher(self):
        route = "/iag-admin/api/releases/42"
        alice, bob = self.web_session("alice"), self.web_session("bob")
        self.assertEqual(401, self.request(route + "/apk")[0])
        self.assertEqual(403, self.request(route + "/apk", headers=bob)[0])
        body, headers = self.request(route + "/apk", headers={"Cookie": alice["Cookie"]})[1:]
        self.assertEqual(b"apk fixture", body)
        self.assertEqual("no-store", headers["Cache-Control"])
        self.assertIn("iag-lightstick-42.apk", headers["Content-Disposition"])
        status, body, headers = self.request(route + "/apk", "HEAD", headers={"Cookie": alice["Cookie"]})
        self.assertEqual((200, b"", "11"), (status, body, headers["Content-Length"]))
        data = {"notes": "后续兼容版本"}
        self.assertEqual(403, self.request(route + "/notes", "PATCH", data, bob)[0])
        self.assertEqual(403, self.request(route + "/notes", "PATCH", data, alice | {"X-IAG-CSRF": ""})[0])
        self.assertEqual((200, data), self.request(route + "/notes", "PATCH", data, alice)[:2])
        self.assertEqual(404, self.request("/iag-mobile/app/version-notes.json",
                                           headers={"X-IAG-Edge-Key": self.edge_key})[0])

    def test_schema_two_rows_default_to_enabled_after_an_additive_upgrade(self):
        database = Path(self.database).with_name("legacy.sqlite3")
        store = Store(database)
        store.initialize()
        store.create_user("legacy", self.secret)
        # Reproduce the legacy table shape in this disposable fixture.
        with store.connect() as db:
            db.execute("DROP TABLE cloud_arrangements")
            db.execute("""CREATE TABLE cloud_arrangements(id TEXT PRIMARY KEY, user_id INTEGER NOT NULL REFERENCES users(id),
                name TEXT NOT NULL, content_hash TEXT NOT NULL, project BLOB NOT NULL, created_at INTEGER NOT NULL,
                UNIQUE(user_id,content_hash))""")
            owner = db.execute("SELECT id FROM users WHERE open_id='legacy'").fetchone()[0]
            row = insert_cloud_project(db, owner, cloud_project_data(sample("preexisting")))
        store.initialize()
        store.initialize()
        with store.connect() as db:
            self.assertEqual(0, db.execute("SELECT published FROM cloud_arrangements WHERE id=?", (row["id"],)).fetchone()[0])
        app = Application(store)
        signed_in = app.dispatch("POST", "/app/loginByOpenId", {"openId": "legacy", "secret": self.secret}, {})
        self.assertEqual([row], app.dispatch("GET", "/api/arrangements", {}, signed_in)["projects"])
        self.assertEqual(sample("preexisting"), app.dispatch("GET", "/api/arrangements/download", {"id": row["id"]}, signed_in)["project"])

    def test_public_list_and_download_only_include_explicitly_published_enabled_projects(self):
        admin = "/iag-admin/api/projects"
        public = "/iag-mobile/cloud/arrangements"
        edge = {"X-IAG-Edge-Key": self.edge_key}
        alice, bob = self.web_session("alice"), self.web_session("bob")
        self.assertTrue(self.request(admin, headers=alice)[1]["canPublish"])
        self.assertFalse(self.request(admin, headers=bob)[1]["canPublish"])
        original = sample("公开测试")
        _, created, _ = self.request(admin, "POST", {"project": original}, alice)
        _, private, _ = self.request(admin, "POST", {"project": sample("private Bob")}, bob)
        self.assertFalse(created["published"])
        self.assertFalse(private["published"])
        item = admin + "/" + created["id"]
        other_item = admin + "/" + private["id"]
        download = public + "/download?id=" + created["id"]
        other_download = public + "/download?id=" + private["id"]
        self.assertEqual(403, self.request(other_item, "PATCH", {"published": True},
                                           bob | {"If-Match": private["version"]})[0])
        self.assertEqual(404, self.request(public, headers={"X-IAG-Edge-Key": "0" * 64})[0])
        self.assertEqual(404, self.request(download)[0])
        self.assertEqual(404, self.request(download, headers=edge)[0])
        self.assertEqual(400, self.request(download + "&owner=alice", headers=edge)[0])
        self.assertEqual([], self.request(public, headers=edge)[1]["data"]["projects"])
        self.assertEqual(400, self.request(item, "PATCH", {"published": 1}, alice | {"If-Match": created["version"]})[0])

        status, published, _ = self.request(item, "PATCH", {"published": True},
                                            alice | {"If-Match": created["version"]})
        self.assertEqual(200, status)
        self.assertEqual(412, self.request(item, "PATCH", {"enabled": False}, alice | {"If-Match": created["version"]})[0])
        self.assertEqual([created["id"]], [row["id"] for row in self.request(public, headers=edge)[1]["data"]["projects"]])
        self.assertEqual(original, self.request(download, headers=edge)[1]["data"]["project"])
        self.assertEqual(404, self.request(other_download, headers=edge)[0])
        _, disabled, _ = self.request(item, "PATCH", {"enabled": False}, alice | {"If-Match": published["version"]})
        self.assertEqual(404, self.request(download, headers=edge)[0])
        _, hidden, _ = self.request(item, "PATCH", {"enabled": True, "published": False},
                                    alice | {"If-Match": disabled["version"]})
        self.assertFalse(hidden["published"])
        self.assertEqual([], self.request(public, headers=edge)[1]["data"]["projects"])
        self.assertEqual(200, self.request(item, "DELETE", headers=alice | {"If-Match": hidden["version"]})[0])
        self.assertEqual(200, self.request(other_item, "DELETE", headers=bob | {"If-Match": private["version"]})[0])

    def test_mobile_files_are_key_gated_and_only_exact_routes_are_served(self):
        root = "/iag-mobile/"
        edge = {"X-IAG-Edge-Key": self.edge_key}
        self.assertEqual(404, self.request(root + "app/latest.json")[0])
        self.assertEqual(42, self.request(root + "app/latest.json", headers=edge)[1]["versionCode"])
        self.assertEqual(1, self.request(root + "library.json", headers=edge)[1]["libraryVersion"])
        self.assertEqual(42, self.request(root + "app/latest.json", headers={
            "X-IAG-Edge-Key": self.second_edge_key
        })[1]["versionCode"])
        apk = root + "app/iag-lightstick-42.apk"
        self.assertEqual(405, self.request(apk, "POST", headers=edge)[0])
        self.assertEqual(404, self.request(root + "app/../library.json", headers=edge)[0])
        status, raw, headers = self.request(apk, headers=edge)
        self.assertEqual((200, b"apk fixture"), (status, raw))
        self.assertIn("immutable", headers["Cache-Control"])
        self.assertIn("iag-lightstick-42.apk", headers["Content-Disposition"])
        status, raw, headers = self.request(apk, "HEAD", headers=edge)
        self.assertEqual((200, b"", "11"), (status, raw, headers["Content-Length"]))
