import hashlib
import os
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

from apk_release import ApkReleases, ReleaseConflict, publish, read_latest
from server import ApiError


@unittest.skipUnless(os.name == "posix", "APK publishing uses Linux file locks")
class ApkReleaseTest(unittest.TestCase):
    def setUp(self):
        temporary = tempfile.TemporaryDirectory(prefix="iag-apk-release-")
        self.addCleanup(temporary.cleanup)
        self.root = Path(temporary.name)
        self.folder = self.root / "releases"
        self.folder.mkdir()
        self.apk = self.root / "candidate.apk"

    def publish(self, code, contents):
        self.apk.write_bytes(contents)
        return publish(self.apk, self.folder, code, f"0.9.{code}", hashlib.sha256(contents).hexdigest())

    def test_new_release_keeps_previous_apk_and_identical_retry_keeps_manifest(self):
        self.assertIsNone(read_latest(self.folder))
        first, changed = self.publish(42, b"first")
        self.assertTrue(changed)
        second, changed = self.publish(43, b"second")
        self.assertTrue(changed)
        self.assertEqual(second, read_latest(self.folder))
        self.assertEqual(b"first", (self.folder / first["file"]).read_bytes())
        self.assertEqual(b"second", (self.folder / second["file"]).read_bytes())

        manifest = self.folder / "latest.json"
        before = manifest.stat()
        self.assertEqual((second, False), self.publish(43, b"second"))
        after = manifest.stat()
        self.assertEqual((before.st_ino, before.st_mtime_ns), (after.st_ino, after.st_mtime_ns))

    def test_wrong_digest_and_conflicting_versions_cannot_switch_manifest(self):
        original, _ = self.publish(43, b"current")
        with self.assertRaises(ReleaseConflict):
            self.publish(42, b"old")
        with self.assertRaises(ReleaseConflict):
            self.publish(43, b"different")
        with self.assertRaisesRegex(ValueError, "SHA-256 mismatch"):
            publish(self.apk, self.folder, 44, "0.9.44", "0" * 64)
        self.assertEqual(original, read_latest(self.folder))
        self.assertEqual({".publish.lock", "latest.json", original["file"]}, {file.name for file in self.folder.iterdir()})

    def test_archives_and_notes_keep_original_release_files_intact(self):
        old, _ = self.publish(42, b"historic")
        current, _ = self.publish(43, b"online")
        tools = self.root / "tools"
        java = tools / "jre" / "bin" / "java"
        java.parent.mkdir(parents=True)
        for path in (java, tools / "apksigner.jar", tools / "aapt2"):
            path.touch()
        releases = ApkReleases(self.folder, tools, "0" * 64)
        note = "临时备注\n下一版对照"
        with patch.object(ApkReleases, "package_version", return_value=(42, old["versionName"])) as read:
            catalog = releases.catalog()
            self.assertEqual(current, catalog["latest"])
            self.assertEqual([(43, True), (42, False)], [(row["versionCode"], row["current"]) for row in catalog["versions"]])
            self.assertEqual(old["sha256"], catalog["versions"][1]["sha256"])
            self.assertEqual({"notes": note}, releases.save_note(42, {"notes": note}))
            self.assertEqual(note, releases.catalog()["versions"][1]["notes"])
            read.assert_called_once_with(releases.archive(42))
            reopened = ApkReleases(self.folder, tools, "0" * 64)
            self.assertEqual(note, reopened.catalog()["versions"][1]["notes"])
            with self.assertRaises(ApiError) as missing:
                releases.save_note(44, {"notes": note})
            self.assertEqual(404, missing.exception.status)
            with self.assertRaises(ApiError) as oversized:
                releases.save_note(42, {"notes": "长" * 1001})
            self.assertEqual(400, oversized.exception.status)
            self.assertEqual({"notes": ""}, reopened.save_note(42, {"notes": ""}))
            self.assertEqual("", releases.catalog()["versions"][1]["notes"])
        self.assertEqual(current, read_latest(self.folder))
        self.assertEqual(b"historic", releases.archive(42).read_bytes())
