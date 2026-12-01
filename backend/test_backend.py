"""Real loopback HTTP + temporary SQLite acceptance tests (no Bluetooth)."""
from concurrent.futures import ThreadPoolExecutor
import hashlib
import http.client
import json
import os
from pathlib import Path
import sqlite3
import tempfile
import threading
import time
import unittest
from unittest.mock import patch

import server

EDITOR_ORIGIN = "https://gem0816-1.github.io"


class BackendTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.store = server.Store(Path(self.temp.name) / "state.sqlite3")
        self.store.initialize()
        self.store.seed_presets()
        self.store.create_user("owner-a", "test-bootstrap-secret-a", "Owner A")
        self.store.create_user("owner-b", "test-bootstrap-secret-b", "Owner B")
        self.application = server.Application(self.store, (EDITOR_ORIGIN,))
        self.http = server.Server(("127.0.0.1", 0), self.application)
        self.thread = threading.Thread(target=self.http.serve_forever, kwargs={"poll_interval": .01}, daemon=True)
        self.thread.start()
        self.addCleanup(self.shutdown)
        self.a = self.login("owner-a", "test-bootstrap-secret-a")
        self.b = self.login("owner-b", "test-bootstrap-secret-b")

    def shutdown(self):
        self.http.shutdown()
        self.http.server_close()
        self.thread.join(timeout=3)

    def request(self, path, body=None, auth=None, method=None, raw=None, headers=None, cors=None):
        connection = http.client.HTTPConnection(*self.http.server_address, timeout=3)
        final_headers = dict(headers or {})
        if auth:
            final_headers.update({"token": auth["token"], "openId": auth["openId"]})
        if body is not None:
            raw = json.dumps(body).encode()
            final_headers["Content-Type"] = "application/json"
        try:
            connection.request(method or ("POST" if body is not None or raw is not None else "GET"), path, body=raw, headers=final_headers)
            response = connection.getresponse()
            data = json.loads(response.read())
            self.assertEqual(response.status, data["code"])
            self.assertEqual("no-store", response.getheader("Cache-Control"))
            self.assertEqual(cors, response.getheader("Access-Control-Allow-Origin"))
            if method == "OPTIONS" and cors:
                self.assertEqual("POST", response.getheader("Access-Control-Allow-Methods"))
                self.assertEqual("Content-Type", response.getheader("Access-Control-Allow-Headers"))
            return response.status, data["data"], data["msg"]
        finally:
            connection.close()

    def login(self, open_id, secret):
        status, result, _ = self.request("/app/loginByOpenId", {"openId": open_id, "secret": secret})
        self.assertEqual(200, status)
        return result

    def bind(self, auth=None, mac="AABBCCDDEEFF", row="R", site="S", device_id="native-device-id"):
        return self.request("/api/index/stickBind", {"id": device_id, "mac": mac, "code": "BACK123", "row": row, "site": site}, auth=auth or self.a)

    def cloud_upload(self, project, open_id="owner-a", secret="test-bootstrap-secret-a"):
        return self.request(server.CLOUD_UPLOAD, {"openId": open_id, "secret": secret, "project": project},
                            headers={"Origin": EDITOR_ORIGIN}, cors=EDITOR_ORIGIN)

    def cloud_project(self):
        return {
            "version": 1, "fps": {"numerator": 60_000, "denominator": 1001}, "timeline_name": "灯海 🌟",
            "start_frame": 216_000, "timecode_start": "01:00:00:00", "duration_frames": 360,
            "cues": [
                {"start_frame": 0, "end_frame": 60, "mode": "gradient", "color": "#ff0000",
                 "end_color": "#00ff00", "brightness": 32},
                {"start_frame": 180, "end_frame": 240, "mode": "fast_flash", "color": "#00BFFF", "speed": 255},
            ],
        }

    def test_cloud_upload_download_with_existing_login_and_account_isolation(self):
        project = self.cloud_project()
        self.assertEqual({"projects": []}, self.request(server.CLOUD_LIST, auth=self.a)[1])
        status, uploaded, _ = self.cloud_upload(project)
        self.assertEqual(200, status)
        self.assertEqual(project["timeline_name"], uploaded["name"])
        self.assertEqual({"projects": [uploaded]}, self.request(server.CLOUD_LIST, auth=self.a)[1])
        self.assertEqual({"projects": []}, self.request(server.CLOUD_LIST, auth=self.b)[1])
        path = server.CLOUD_DOWNLOAD + "?id=" + uploaded["id"]
        self.assertEqual({"project": project}, self.request(path, auth=self.a)[1])
        self.assertEqual(404, self.request(path, auth=self.b)[0])
        self.assertEqual(401, self.request(path)[0])
        self.assertEqual(401, self.cloud_upload(project, secret="wrong-secret-value")[0])
        self.assertEqual(200, self.request("/api/index/getColor", auth=self.a)[0])
        self.store.delete_user("owner-a")
        with self.store.connect() as db:
            self.assertEqual(0, db.execute("SELECT COUNT(*) FROM cloud_arrangements").fetchone()[0])

    def test_cloud_upload_retries_deduplicate_and_versions_do_not_overwrite(self):
        project = self.cloud_project()
        with ThreadPoolExecutor(max_workers=3) as executor:
            uploads = list(executor.map(self.cloud_upload, [project] * 3))
        original = uploads[0][1]
        self.assertEqual([(200, original, "ok")] * 3, uploads)
        project["duration_frames"] += 60
        with patch.object(server, "MAX_PROJECTS_PER_ACCOUNT", 1):
            self.assertEqual(409, self.cloud_upload(project)[0])
        status, changed, _ = self.cloud_upload(project)
        self.assertEqual(200, status)
        self.assertNotEqual(changed["id"], original["id"])
        self.assertCountEqual([changed, original], self.request(server.CLOUD_LIST, auth=self.a)[1]["projects"])

    def test_cloud_upload_cors_and_no_credentials_in_url(self):
        headers = {"Origin": EDITOR_ORIGIN, "Access-Control-Request-Method": "POST",
                   "Access-Control-Request-Headers": "content-type"}
        self.assertEqual(200, self.request(server.CLOUD_UPLOAD, method="OPTIONS", headers=headers, cors=EDITOR_ORIGIN)[0])
        bad_origin = headers | {"Origin": "https://different.example"}
        self.assertEqual(403, self.request(server.CLOUD_UPLOAD, method="OPTIONS", headers=bad_origin)[0])
        self.assertEqual(403, self.request(server.CLOUD_UPLOAD, {}, headers=bad_origin)[0])
        self.assertEqual(405, self.request(server.CLOUD_LIST, method="OPTIONS", headers=headers)[0])
        self.assertEqual(400, self.request(server.CLOUD_UPLOAD + "?openId=owner-a", {})[0])

    def test_cloud_project_limits_and_strict_import_schema(self):
        project = self.cloud_project()
        overlap = dict(project["cues"][1], start_frame=59)
        for invalid in (dict(project, videoUrl="https://example.test/video"), dict(project, duration_frames=True),
                        dict(project, cues=[project["cues"][0], overlap]), dict(project, version=2)):
            self.assertEqual(400, self.cloud_upload(invalid)[0])
        self.assertEqual(413, self.request(server.CLOUD_UPLOAD, method="POST",
                                           headers={"Content-Type": "application/json",
                                                    "Content-Length": str(server.CLOUD_POST_BYTES + 1)})[0])
        # Assert rejection before sending a body the receiver will not read.
        self.assertEqual(413, self.request("/api/index/recordFrame", method="POST", auth=self.a,
                                           headers={"Content-Type": "application/json",
                                                    "Content-Length": str(server.MAX_BODY_BYTES + 1)})[0])
        self.assertEqual({"projects": []}, self.request(server.CLOUD_LIST, auth=self.a)[1])

    def test_upgrade_from_schema_1_keeps_existing_sessions_and_presets(self):
        with self.store.connect() as db:
            db.execute("DROP TABLE cloud_arrangements")
            db.execute("PRAGMA user_version=1")
        self.store.initialize()
        self.assertEqual(200, self.request("/api/index/getColor", auth=self.a)[0])
        self.assertEqual({"projects": []}, self.request(server.CLOUD_LIST, auth=self.a)[1])

    def test_presets_response_matches_contract_and_optional_value(self):
        status, result, _ = self.request("/api/index/getColor", auth=self.a)
        self.assertEqual(200, status)
        self.assertEqual([4, 2, 1, 5, 3], [p["color_type"] for p in result["colors"]])
        self.assertEqual([0, 5, 3, 500, 0], [p["interval"] for p in result["colors"]])
        self.assertTrue(all("value" not in p for p in result["colors"]))
        self.assertNotIn("#E0038B", [p["color"] for p in result["colors"]])
        self.store.set_preset(1, "Fixed", "#abc", server.ColorType.STEADY, value="#f00")
        _, result, _ = self.request("/api/index/getColor", auth=self.a)
        self.assertEqual("#AABBCC", result["colors"][0]["color"])
        self.assertEqual("#FF0000", result["colors"][0]["value"])

    def test_enum_and_color_constraints_are_enforced_by_database(self):
        with self.assertRaises(sqlite3.IntegrityError), self.store.connect() as db:
            db.execute("UPDATE presets SET color_type=99 WHERE id=1")
        with self.assertRaises(sqlite3.IntegrityError), self.store.connect() as db:
            db.execute("UPDATE presets SET color='#GG0000' WHERE id=1")
        with self.assertRaises(sqlite3.IntegrityError), self.store.connect() as db:
            db.execute("UPDATE presets SET interval=0 WHERE color_type=?", (server.ColorType.RAINBOW,))
        with self.assertRaises(server.ApiError):
            self.store.set_preset(9, "Flash", "#FF0000", server.ColorType.FLASH)

    def test_frequency_source_is_not_truncated_in_database(self):
        self.store.set_preset(2, "Frequency calibration", "#0000FF", server.ColorType.BREATHE, 266)
        _, result, _ = self.request("/api/index/getColor", auth=self.a)
        self.assertEqual(266, next(p for p in result["colors"] if p["id"] == 2)["interval"])

    def test_auth_requires_matching_token_and_open_id(self):
        self.assertEqual(401, self.request("/api/index/getColor")[0])
        mismatch = {"token": self.a["token"], "openId": "owner-b"}
        self.assertEqual(401, self.request("/api/index/getColor", auth=mismatch)[0])
        self.assertEqual(401, self.request("/api/index/getColor", headers={"openId": "owner-a"})[0])
        self.assertEqual(401, self.request("/api/index/getColor", headers={"token": self.a["token"]})[0])

    def test_login_does_not_trust_arbitrary_open_id_and_hashes_credentials(self):
        status, result, _ = self.request("/app/loginByOpenId", {"openId": "owner-a", "secret": "incorrect-secret-value"})
        self.assertEqual(401, status)
        self.assertEqual({}, result)
        with self.store.connect() as db:
            user = db.execute("SELECT secret_hash FROM users WHERE open_id='owner-a'").fetchone()
            session = db.execute("SELECT token_hash FROM sessions WHERE user_id=1").fetchone()
        self.assertNotEqual(b"test-bootstrap-secret-a", user[0])
        self.assertEqual(hashlib.sha256(self.a["token"].encode()).hexdigest(), session[0])
        self.assertGreater(self.a["expires_at"], int(time.time()))

    def test_failed_login_rate_limit_and_no_credential_echo(self):
        for _ in range(5):
            status, _, message = self.request("/app/loginByOpenId", {"openId": "owner-a", "secret": "wrong-but-long-enough"})
            self.assertEqual(401, status)
            self.assertNotIn("owner-a", message)
        self.assertEqual(429, self.request("/app/loginByOpenId", {"openId": "owner-a", "secret": "wrong-but-long-enough"})[0])

    def test_expiry_rotation_and_logout_revoke_sessions(self):
        previous = self.a
        self.a = self.login("owner-a", "test-bootstrap-secret-a")
        self.assertNotEqual(previous["token"], self.a["token"])
        self.assertEqual(401, self.request("/api/index/getColor", auth=previous)[0])
        with self.store.connect() as db:
            db.execute("UPDATE sessions SET expires_at=0 WHERE token_hash=?", (server.token_hash(self.a["token"]),))
        self.assertEqual(401, self.request("/api/index/getColor", auth=self.a)[0])
        self.a = self.login("owner-a", "test-bootstrap-secret-a")
        self.assertEqual(200, self.request("/app/logout", {}, auth=self.a)[0])
        self.assertEqual(401, self.request("/api/index/getColor", auth=self.a)[0])

    def test_bind_lookup_and_configured_area_transaction(self):
        status, bound, _ = self.bind()
        self.assertEqual(200, status)
        identifier = bound["stick_id"]
        body = {"nums": "N", "row": "R", "col": "S", "stick_id": identifier}
        self.assertEqual(404, self.request("/api/index/getArea", body, auth=self.a)[0])
        with self.store.connect() as db:
            self.assertIsNone(db.execute("SELECT glow_code FROM sticks WHERE id=?", (identifier,)).fetchone()[0])
        self.store.set_area("N", "R", "S", 7)
        status, result, _ = self.request("/api/index/getArea", body, auth=self.a)
        self.assertEqual((200, 7), (status, result["glow_code"]))
        _, result, _ = self.request(f"/api/index/stickInfo?id={identifier}", auth=self.a)
        self.assertEqual(("N", 7, ""), (result["nums"], result["glow_code"], result["seat_image"]))
        _, result, _ = self.request(f"/api/index/getNum?stick_id={identifier}", auth=self.a)
        self.assertEqual(["N"], result["nums"])
        self.assertEqual(409, self.request("/api/index/getArea", dict(body, col="different"), auth=self.a)[0])

    def test_ownership_prevents_binding_takeover_area_lookup_and_logs(self):
        _, bound, _ = self.bind()
        identifier = bound["stick_id"]
        self.assertEqual(409, self.bind(auth=self.b)[0])
        self.assertEqual(404, self.request(f"/api/index/stickInfo?id={identifier}", auth=self.b)[0])
        self.assertEqual(404, self.request("/api/index/getArea", {"nums": "N", "row": "R", "col": "S", "stick_id": identifier}, auth=self.b)[0])
        self.assertEqual(404, self.request("/api/index/recordFrame", {"stick_id": identifier, "direction": "rx", "raw_hex": "00"}, auth=self.b)[0])

    def test_same_mac_rebind_is_deduplicated_and_preserves_complete_advertisement_tail(self):
        mac = "AABBCCDDEEFF001122"
        _, first, _ = self.bind(mac=mac)
        _, again, _ = self.bind(mac=mac.lower(), device_id="other-platform-device-id")
        self.assertEqual(first["stick_id"], again["stick_id"])
        _, result, _ = self.request("/api/index/stick", auth=self.a)
        self.assertEqual(1, len(result["sticks"]))
        self.assertEqual(mac, result["sticks"][0]["mac"])
        self.assertEqual("other-platform-device-id", result["sticks"][0]["device_id"])

    def test_concurrent_claim_has_one_owner(self):
        with ThreadPoolExecutor(max_workers=2) as pool:
            statuses = list(pool.map(lambda auth: self.bind(auth=auth)[0], [self.a, self.b]))
        self.assertEqual([200, 409], sorted(statuses))
        with self.store.connect() as db:
            self.assertEqual(1, db.execute("SELECT COUNT(*) FROM sticks").fetchone()[0])

    def test_notification_bytes_and_unknown_extensions_round_trip_without_crc_guess(self):
        raw = "00010203040506070809FF"
        status, result, _ = self.request("/api/index/recordFrame", {"direction": "rx", "device_id": "unbound-device", "raw_hex": raw.lower(), "extensions": {"crc16_ccitt": None, "meaning": "unknown"}}, auth=self.a)
        self.assertEqual(200, status)
        with self.store.connect() as db:
            row = db.execute("SELECT raw FROM frame_logs WHERE id=?", (result["log_id"],)).fetchone()
            self.assertEqual(bytes.fromhex(raw), row["raw"])
        _, result, _ = self.request("/api/index/getLogs", auth=self.a)
        log = result["logs"][0]
        self.assertEqual(raw, log["raw_hex"])
        self.assertEqual(8, log["extensions"]["observed_byte_index_8"])
        self.assertIsNone(log["extensions"]["crc16_ccitt"])
        self.assertEqual("unknown", log["extensions"]["meaning"])
        self.assertEqual([], self.request("/api/index/getLogs", auth=self.b)[1]["logs"])

    def test_tx_logs_pagination_and_short_notifications(self):
        for raw in ["00", "5AA5020002070A", "5AA5040001E0038B72"]:
            self.assertEqual(200, self.request("/api/index/recordFrame", {"direction": "tx", "raw_hex": raw}, auth=self.a)[0])
        _, result, _ = self.request("/api/index/getLogs?limit=2", auth=self.a)
        self.assertEqual(2, len(result["logs"]))
        _, next_page, _ = self.request(f"/api/index/getLogs?limit=2&before_id={result['next_before_id']}", auth=self.a)
        self.assertEqual("00", next_page["logs"][0]["raw_hex"])
        self.assertIsNone(next_page["logs"][0]["extensions"]["observed_byte_index_8"])
        for invalid in ["0", "GG", "00 01", ""]:
            self.assertEqual(400, self.request("/api/index/recordFrame", {"direction": "rx", "raw_hex": invalid}, auth=self.a)[0])

    def test_profile_announcements_and_version_aliases(self):
        self.store.set_setting("announcements", [{"text": "Local announcement"}])
        self.store.set_setting("version", {"version_code": 32, "version_name": "0.9.22", "download_url": "https://example.invalid/test.apk"})
        _, profile, _ = self.request("/app/profile/queryProfilePanel", auth=self.a)
        self.assertEqual("owner-a", profile["openId"])
        self.assertEqual(0, profile["stick_count"])
        _, result, _ = self.request("/api/index/getAnnouncement", auth=self.a)
        self.assertEqual("Local announcement", result["announcements"][0]["text"])
        for path in ("/api/index/checkVersion", "/api/index/compareVersion"):
            _, result, _ = self.request(path + "?versionCode=31", auth=self.a)
            self.assertTrue(result["has_update"])
            self.assertEqual(32, result["version_code"])
            self.assertFalse(self.request(path + "?versionCode=32", auth=self.a)[1]["has_update"])

    def test_malformed_oversized_and_duplicate_requests_are_rejected(self):
        self.assertEqual(413, self.request("/api/index/getColor", raw=b"x" * (server.MAX_BODY_BYTES + 1), auth=self.a)[0])
        self.assertEqual(400, self.request("/api/index/getColor", raw=b"[]", headers={"Content-Type": "application/json"}, auth=self.a)[0])
        self.assertEqual(400, self.request("/api/index/getColor", raw=b'{"x":1,"x":2}', headers={"Content-Type": "application/json"}, auth=self.a)[0])
        self.assertEqual(400, self.request("/api/index/getColor", raw=b'{"x":NaN}', headers={"Content-Type": "application/json"}, auth=self.a)[0])
        self.assertEqual(400, self.request("/api/index/getColor?x=1&x=2", auth=self.a)[0])
        self.assertEqual(415, self.request("/api/index/getColor", raw=b"{}", auth=self.a)[0])
        self.assertEqual(405, self.request("/api/index/stickBind", auth=self.a)[0])
        self.assertEqual(405, self.request("/api/index/getColor", method="PUT", auth=self.a)[0])

    def test_parameterized_inputs_do_not_change_database(self):
        payload = "x'); DROP TABLE users; --"
        self.assertEqual(200, self.bind(device_id=payload)[0])
        with self.store.connect() as db:
            self.assertEqual(2, db.execute("SELECT COUNT(*) FROM users").fetchone()[0])
            self.assertEqual(payload, db.execute("SELECT device_id FROM sticks").fetchone()[0])

    def test_admin_deletion_cascades_private_data_and_sessions(self):
        self.bind()
        self.request("/api/index/recordFrame", {"direction": "rx", "raw_hex": "0102"}, auth=self.a)
        self.assertEqual(1, self.store.delete_user("owner-a"))
        self.assertEqual(401, self.request("/api/index/getColor", auth=self.a)[0])
        with self.store.connect() as db:
            for table in ("sessions", "sticks", "frame_logs"):
                self.assertEqual(0, db.execute(f"SELECT COUNT(*) FROM {table} WHERE user_id=1").fetchone()[0])
            self.assertEqual(1, db.execute("SELECT COUNT(*) FROM users").fetchone()[0])

    def test_initialization_is_non_destructive_and_unrelated_database_is_rejected(self):
        self.bind()
        self.store.initialize()
        with self.store.connect() as db:
            self.assertEqual(1, db.execute("SELECT COUNT(*) FROM sticks").fetchone()[0])
        unrelated = server.Store(Path(self.temp.name) / "unrelated.sqlite3")
        with unrelated.connect() as db:
            db.execute("CREATE TABLE user_files(id INTEGER)")
        with self.assertRaises(ValueError):
            unrelated.initialize()

    def test_non_loopback_plaintext_listener_is_rejected(self):
        with self.assertRaises(ValueError):
            server.main(["--db", self.store.path, "serve", "--host", "0.0.0.0", "--port", "0"])

    def test_administrator_cli_configures_real_tables_and_bootstrap_identity(self):
        base = ["--db", self.store.path]
        self.assertEqual(0, server.main(base + ["set-preset", "--id", "6", "--name", "Fixed blue", "--color", "#00F", "--type", "4", "--value", "#0000FF"]))
        self.assertEqual(0, server.main(base + ["set-area", "--nums", "ZONE", "--row", "ROW", "--col", "SEAT", "--glow-code", "7"]))
        self.assertEqual(0, server.main(base + ["set-announcement", "--text", "Configured through CLI"]))
        self.assertEqual(0, server.main(base + ["set-version", "--version-code", "32", "--version-name", "0.9.22", "--download-url", "https://example.invalid/app.apk"]))
        variable = "IAG_BACKEND_TEST_SECRET"
        previous = os.environ.get(variable)
        try:
            os.environ[variable] = "cli-fixture-bootstrap-secret"
            self.assertEqual(0, server.main(base + ["create-user", "--open-id", "cli-owner", "--secret-env", variable]))
        finally:
            if previous is None:
                del os.environ[variable]
            else:
                os.environ[variable] = previous
        self.login("cli-owner", "cli-fixture-bootstrap-secret")
        self.assertEqual(0, server.main(base + ["delete-user", "--open-id", "cli-owner"]))
        self.assertEqual(401, self.request("/app/loginByOpenId", {"openId": "cli-owner", "secret": "cli-fixture-bootstrap-secret"})[0])
        _, result, _ = self.request("/api/index/getColor", auth=self.a)
        self.assertEqual("#0000FF", result["colors"][-1]["value"])
        self.assertEqual(["ZONE"], self.request("/api/index/getNum", auth=self.a)[1]["nums"])
        self.assertTrue(self.request("/api/index/checkVersion?versionCode=31", auth=self.a)[1]["has_update"])
        with self.assertRaises(ValueError):
            server.main(base + ["set-version", "--version-code", "32", "--version-name", "0.9.22", "--download-url", "http://example.invalid/app.apk"])


if __name__ == "__main__":
    unittest.main(verbosity=2)
