import http.client
import json
import secrets
import tempfile
import threading
import unittest
from pathlib import Path

from preset_admin import AdminHandler, COOKIE, PREFIX, PresetAdmin
from server import Application, Server, Store


class PresetAdminTest(unittest.TestCase):
    origin = "https://rrnn.example"
    fields = {"name": "Test blue", "color": "#0012AB", "color_type": 4,
              "value": "#0012AB", "interval": None, "sort_order": -1, "enabled": True}

    @classmethod
    def setUpClass(cls):
        cls.temp = tempfile.TemporaryDirectory(prefix="iag-preset-admin-")
        root = Path(cls.temp.name).resolve(strict=True)
        assert root.parent == Path(tempfile.gettempdir()).resolve(strict=True)
        cls.addClassCleanup(cls.temp.cleanup)
        frontend = root / "dist"
        assets = frontend / "assets"
        assets.mkdir(parents=True)
        (frontend / "index.html").write_text('<meta content="@@CSP_NONCE@@"><script nonce="@@CSP_NONCE@@"></script>', encoding="utf-8")
        (frontend / "licenses.txt").write_text("Example license", encoding="utf-8")
        (assets / "admin-EXAMPLE1.js").write_bytes(b"// example")
        (assets / "admin-EXAMPLE1.css").write_bytes(b"/* example */")
        cls.store = Store(root / "iag.sqlite3")
        cls.store.initialize()
        cls.store.seed_presets()
        cls.secret = secrets.token_urlsafe(25)
        cls.store.create_user("tester-owner", cls.secret)
        cls.store.create_user("tester-regular", cls.secret)
        cls.mobile = Application(cls.store)
        cls.admin = PresetAdmin(cls.store, "tester-owner", cls.origin, frontend)
        cls.server = Server(("127.0.0.1", 0), cls.admin, AdminHandler)
        cls.addClassCleanup(cls.server.server_close)
        cls.thread = threading.Thread(target=cls.server.serve_forever, daemon=True)
        cls.thread.start()
        cls.addClassCleanup(cls.stop_server)

    @classmethod
    def stop_server(cls):
        cls.server.shutdown()
        cls.thread.join(timeout=5)

    def request(self, path, *, method="GET", body=None, cookie=None, origin=None, csrf=None, version=None, headers=None):
        headers = dict(headers or {})
        for name, value in (("Cookie", cookie), ("Origin", origin), ("X-IAG-CSRF", csrf), ("If-Match", version)):
            if value is not None:
                headers[name] = value
        if body is not None:
            headers["Content-Type"] = "application/json"
        connection = http.client.HTTPConnection(*self.server.server_address, timeout=5)
        try:
            connection.request(method, PREFIX + path, body=json.dumps(body) if body is not None else None, headers=headers)
            response = connection.getresponse()
            raw = response.read()
            payload = json.loads(raw) if response.getheader("Content-Type", "").startswith("application/json") else raw
            return response.status, payload, response.headers
        finally:
            connection.close()

    def login(self):
        status, _, headers = self.request("api/login", method="POST", origin=self.origin,
                                          body={"openId": "tester-owner", "secret": self.secret})
        self.assertEqual(200, status)
        cookie = headers["Set-Cookie"]
        self.assertTrue(cookie.startswith(COOKIE + "="))
        for attribute in ("Secure", "HttpOnly", "SameSite=Strict", f"Path={PREFIX}"):
            self.assertIn(attribute, cookie)
        auth_cookie = cookie.split(";", 1)[0]
        status, data, headers = self.request("api/presets", cookie=auth_cookie)
        self.assertEqual(200, status)
        self.assertEqual("no-store", headers["Cache-Control"])
        return auth_cookie, data["csrf"]

    def test_access_origin_csrf_and_mobile_session_isolation(self):
        self.assertEqual(401, self.request("api/presets")[0])
        identity = {"openId": "tester-owner", "secret": self.secret}
        mobile_session = self.mobile.dispatch("POST", "/app/loginByOpenId", identity, {})
        self.assertEqual(401, self.request("api/presets", headers=mobile_session)[0])
        self.assertEqual(403, self.request("api/login", method="POST", origin="https://other.example", body=identity)[0])
        regular = {"openId": "tester-regular", "secret": self.secret}
        self.assertEqual(401, self.request("api/login", method="POST", origin=self.origin, body=regular)[0])
        cookie, csrf = self.login()
        self.assertEqual(403, self.request("api/presets", method="POST", cookie=cookie, origin=self.origin, body=self.fields)[0])
        self.assertEqual(403, self.request("api/presets", method="POST", cookie=cookie, body=self.fields, csrf=csrf)[0])
        status, _, headers = self.request("api/logout", method="POST", origin=self.origin, csrf=csrf, cookie=cookie)
        self.assertEqual(200, status)
        self.assertIn("Max-Age=0", headers["Set-Cookie"])
        self.assertEqual(401, self.request("api/presets", cookie=cookie)[0])
        self.assertGreaterEqual(len(self.mobile.dispatch("GET", "/api/index/getColor", {}, mobile_session)["colors"]), 5)

    def test_crud_is_visible_through_the_mobile_contract(self):
        cookie, csrf = self.login()
        auth = {"cookie": cookie, "origin": self.origin, "csrf": csrf}
        mobile_session = self.mobile.dispatch("POST", "/app/loginByOpenId", {"openId": "tester-regular", "secret": self.secret}, {})

        def mobile_presets():
            return {preset["id"]: preset for preset in self.mobile.dispatch("GET", "/api/index/getColor", {}, mobile_session)["colors"]}

        before = mobile_presets()
        invalid = self.fields | {"color_type": 1, "value": None}
        self.assertEqual(400, self.request("api/presets", method="POST", body=invalid, **auth)[0])
        status, row, _ = self.request("api/presets", method="POST", body=self.fields, **auth)
        self.assertEqual(201, status)
        row_id = row["id"]
        path = f"api/presets/{row_id}"
        self.assertEqual("#0012AB", mobile_presets()[row_id]["value"])
        edit = self.fields | {"name": "Updated rainbow", "color_type": 5, "interval": 625, "value": None}
        self.assertEqual(428, self.request(path, method="PUT", body=edit, **auth)[0])
        status, edited, _ = self.request(path, method="PUT", body=edit, version=row["version"], **auth)
        self.assertEqual(200, status)
        self.assertEqual(625, mobile_presets()[row_id]["interval"])
        self.assertNotIn("value", mobile_presets()[row_id])
        self.assertEqual(412, self.request(path, method="DELETE", version=row["version"], **auth)[0])
        status, disabled, _ = self.request(path, method="PATCH", body={"enabled": False}, version=edited["version"], **auth)
        self.assertEqual(200, status)
        self.assertFalse(disabled["enabled"])
        self.assertNotIn(row_id, mobile_presets())
        self.assertFalse(next(row for row in self.request("api/presets", cookie=cookie)[1]["presets"] if row["id"] == row_id)["enabled"])
        status, enabled, _ = self.request(path, method="PATCH", body={"enabled": True}, version=disabled["version"], **auth)
        self.assertEqual(200, status)
        self.assertIn(row_id, mobile_presets())
        self.assertEqual(200, self.request(path, method="DELETE", version=enabled["version"], **auth)[0])
        self.assertEqual(before, mobile_presets())
        status, replacement, _ = self.request("api/presets", method="POST", body=self.fields, **auth)
        self.assertEqual(201, status)
        self.assertGreater(replacement["id"], row_id)
        self.assertEqual(200, self.request(f"api/presets/{replacement['id']}", method="DELETE", version=replacement["version"], **auth)[0])

    def test_assets_and_security_headers(self):
        status, html, headers = self.request("")
        self.assertEqual(200, status)
        self.assertNotIn(b"@@CSP_NONCE@@", html)
        self.assertIn("frame-ancestors 'none'", headers["Content-Security-Policy"])
        self.assertNotEqual(headers["Content-Security-Policy"], self.request("")[2]["Content-Security-Policy"])
        self.assertEqual("DENY", headers["X-Frame-Options"])
        self.assertEqual("same-origin", headers["Cross-Origin-Resource-Policy"])
        self.assertEqual(200, self.request("assets/admin-EXAMPLE1.js")[0])
        self.assertEqual(404, self.request("assets/../server.py")[0])


if __name__ == "__main__":
    unittest.main()
