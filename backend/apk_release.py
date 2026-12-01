"""Verify, publish and manage APKs for the existing Android update channel."""

import hashlib
import json
import logging
import os
import re
import subprocess
import threading
import time
from contextlib import contextmanager
from pathlib import Path
from tempfile import NamedTemporaryFile, TemporaryDirectory

from server import ApiError

APK_CONTENT_TYPE = "application/vnd.android.package-archive"
MAX_APK_BYTES = 128 * 1024 * 1024
MAX_VERSION_CODE = 2_100_000_000
CHUNK_BYTES = 256 * 1024
APK_FILENAME = re.compile(r"iag-lightstick-([1-9][0-9]{0,9})\.apk")
SHA256 = re.compile(r"[0-9a-f]{64}")
VERSION_NAME = re.compile(r"[0-9]{1,7}(\.[0-9]{1,7}){1,3}")
CERTIFICATE = re.compile(r"^.+? certificate SHA-256 digest: ([0-9a-f]{64})$", re.MULTILINE)
PACKAGE = re.compile(r"^package: name='com\.iag\.lightstick' versionCode='([1-9][0-9]{0,9})' versionName='([^']+)'")


class ReleaseConflict(ValueError):
    pass


def valid_version(code, name):
    return type(code) is int and 1 <= code <= MAX_VERSION_CODE and isinstance(name, str) and VERSION_NAME.fullmatch(name)


def read_latest(folder):
    try:
        raw = (folder / "latest.json").read_bytes()
    except FileNotFoundError:
        return None
    try:
        record = json.loads(raw)
        code = record["versionCode"]
        size = record["bytes"]
        if (not valid_version(code, record["versionName"]) or type(size) is not int or not 0 < size <= MAX_APK_BYTES
                or record["file"] != f"iag-lightstick-{code}.apk" or not SHA256.fullmatch(record["sha256"])):
            raise ValueError("Invalid release metadata")
    except (KeyError, TypeError, ValueError) as error:
        raise OSError("Invalid Android update manifest") from error
    return record


def sync_directory(folder):
    descriptor = os.open(folder, os.O_RDONLY | os.O_DIRECTORY)
    try:
        os.fsync(descriptor)
    finally:
        os.close(descriptor)


@contextmanager
def release_lock(folder):
    import fcntl

    with (folder / ".publish.lock").open("ab") as lock:
        fcntl.flock(lock, fcntl.LOCK_EX)
        yield


def replace_json(target, value):
    temporary = None
    try:
        with NamedTemporaryFile(dir=target.parent, prefix=".manifest-", delete=False) as file:
            temporary = Path(file.name)
            file.write((json.dumps(value, separators=(",", ":")) + "\n").encode("ascii"))
            os.fchmod(file.fileno(), 0o640)
            file.flush()
            os.fsync(file.fileno())
        os.replace(temporary, target)
        sync_directory(target.parent)
    finally:
        if temporary is not None:
            temporary.unlink(missing_ok=True)


def publish(apk, folder, code, name, expected_sha256):
    if not valid_version(code, name):
        raise ValueError("Invalid Android version")
    if not SHA256.fullmatch(expected_sha256):
        raise ValueError("Expected a lowercase SHA-256 digest")
    if not 0 < apk.stat().st_size <= MAX_APK_BYTES:
        raise ValueError("APK exceeds the download limit")
    filename = f"iag-lightstick-{code}.apk"
    target = folder / filename
    with release_lock(folder), apk.open("rb") as source:
        manifest = read_latest(folder)
        if manifest and code < manifest["versionCode"]:
            raise ReleaseConflict("APK 版本号低于线上版本。")

        calculated = hashlib.sha256()
        temp_path = None
        try:
            with NamedTemporaryFile(dir=folder, prefix=".apk-", delete=False) as temp:
                temp_path = Path(temp.name)
                length = 0
                while chunk := source.read(CHUNK_BYTES):
                    length += len(chunk)
                    if length > MAX_APK_BYTES:
                        raise ValueError("APK exceeds the download limit")
                    calculated.update(chunk)
                    temp.write(chunk)
                if not length or calculated.hexdigest() != expected_sha256:
                    raise ValueError("APK SHA-256 mismatch")
                os.fchmod(temp.fileno(), 0o640)
                temp.flush()
                os.fsync(temp.fileno())
            record = {"versionCode": code, "versionName": name, "file": filename, "bytes": length, "sha256": expected_sha256}
            if manifest and code == manifest["versionCode"] and record != manifest:
                raise ReleaseConflict("此版本号已发布，请提高版本号后重新打包。")
            if target.exists():
                with target.open("rb") as existing:
                    if hashlib.file_digest(existing, "sha256").hexdigest() != expected_sha256:
                        raise ReleaseConflict("此版本号已有不同的 APK，请提高版本号后重新打包。")
            else:
                os.link(temp_path, target)
                sync_directory(folder)
            if manifest == record:
                return record, False
            replace_json(folder / "latest.json", record)
            return record, True
        finally:
            if temp_path is not None:
                temp_path.unlink(missing_ok=True)


def tool_output(command, invalid_message):
    result = subprocess.run(command, capture_output=True, encoding="utf-8", errors="replace", timeout=30)
    if result.returncode != 0:
        raise ApiError(400, invalid_message)
    return result.stdout


class ApkReleases:
    def __init__(self, folder, tools, signer):
        self.folder = folder.resolve()
        self.signer = signer
        self.java = (tools / "jre" / "bin" / "java").resolve(strict=True)
        self.apksigner = (tools / "apksigner.jar").resolve(strict=True)
        self.aapt2 = (tools / "aapt2").resolve(strict=True)
        if not SHA256.fullmatch(signer) or not self.folder.is_dir():
            raise ValueError("APK releases require a valid signer digest and an update directory")
        self.upload_lock = threading.Lock()
        self.catalog_lock = threading.Lock()
        self.archive_cache = {}
        self.notes_file = self.folder / "version-notes.json"

    def catalog(self):
        try:
            latest = read_latest(self.folder)
            current = latest["versionCode"] if latest else None
            notes = self.read_notes()
            versions = []
            with self.catalog_lock:
                archives = {}
                for apk in self.folder.glob("iag-lightstick-*.apk"):
                    match = APK_FILENAME.fullmatch(apk.name)
                    if match is None or not apk.is_file():
                        continue
                    code = int(match[1])
                    if code > MAX_VERSION_CODE:
                        continue
                    attributes = apk.stat()
                    key = (attributes.st_ino, attributes.st_size, attributes.st_mtime_ns)
                    cached = self.archive_cache.get(code)
                    if code == current:
                        record = latest
                    elif cached and cached[0] == key:
                        record = cached[1]
                    else:
                        record = self.describe_archive(apk, code, attributes.st_size)
                    archives[code] = (key, record)
                    versions.append({**record, "archivedAt": int(attributes.st_mtime * 1000),
                                     "notes": notes.get(str(code), ""), "current": code == current})
                self.archive_cache = archives
            return {"latest": latest, "versions": sorted(versions, key=lambda row: row["versionCode"], reverse=True)}
        except (OSError, subprocess.TimeoutExpired) as error:
            logging.exception("Unable to read the Android version catalog")
            raise ApiError(503, "暂时无法读取版本列表，请稍后再试。") from error

    def describe_archive(self, apk, code, size):
        try:
            package_code, package_name = self.package_version(apk)
            name = package_name if package_code == code else None
        except ApiError:
            name = None
        with apk.open("rb") as file:
            digest = hashlib.file_digest(file, "sha256").hexdigest()
        return {"versionCode": code, "versionName": name, "file": apk.name, "bytes": size, "sha256": digest}

    def archive(self, code):
        apk = self.folder / f"iag-lightstick-{code}.apk"
        if not apk.is_file():
            raise ApiError(404, "找不到此版本的 APK。")
        return apk

    def read_notes(self):
        try:
            notes = json.loads(self.notes_file.read_bytes())
        except FileNotFoundError:
            return {}
        except ValueError as error:
            raise OSError("Invalid Android version notes") from error
        if not isinstance(notes, dict) or any(not isinstance(note, str) for note in notes.values()):
            raise OSError("Invalid Android version notes")
        return notes

    def save_note(self, code, data):
        note = data.get("notes")
        if data.keys() != {"notes"} or not isinstance(note, str) or len(note) > 1000:
            raise ApiError(400, "版本备注最多 1000 字。")
        note = note.strip()
        try:
            with release_lock(self.folder):
                self.archive(code)
                notes = self.read_notes()
                key = str(code)
                if notes.get(key, "") != note:
                    if note:
                        notes[key] = note
                    else:
                        notes.pop(key, None)
                    replace_json(self.notes_file, notes)
        except OSError as error:
            logging.exception("Unable to store an Android version note")
            raise ApiError(503, "暂时无法保存版本备注，请稍后再试。") from error
        return {"notes": note}

    def verify(self, apk):
        signature = tool_output(
            [self.java, "-Xmx256m", "-jar", self.apksigner, "verify", "--verbose", "--print-certs", apk],
            "APK 签名无效，请选择完整且已签名的直装版 APK。",
        )
        if set(CERTIFICATE.findall(signature)) != {self.signer} or "Number of signers: 1" not in signature.splitlines():
            raise ApiError(400, "APK 签名与当前 IAG 直装版不一致。")
        return self.package_version(apk)

    def package_version(self, apk):
        badging = tool_output([self.aapt2, "dump", "badging", apk], "无法读取 APK 的应用信息。")
        details = badging.splitlines()
        package_line = next((line for line in details if line.startswith("package: ")), "")
        package = PACKAGE.match(package_line)
        if (not package or " split=" in package_line or " versionCodeMajor=" in package_line
                or "uses-permission: name='android.permission.REQUEST_INSTALL_PACKAGES'" not in details
                or "application-debuggable" in details):
            raise ApiError(400, "请选择 com.iag.lightstick 的直装发布版 APK。")
        code, name = int(package[1]), package[2]
        if not valid_version(code, name):
            raise ApiError(400, "APK 版本号或版本名称无效。")
        return code, name

    def upload(self, stream, size):
        if not self.upload_lock.acquire(blocking=False):
            raise ApiError(409, "已有一个 APK 正在上传或校验，请稍后再试。")
        try:
            with TemporaryDirectory(prefix="iag-apk-") as temporary:
                apk = Path(temporary) / "upload.apk"
                digest = hashlib.sha256()
                deadline = time.monotonic() + 300
                with apk.open("wb") as out:
                    remaining = size
                    while remaining:
                        if time.monotonic() > deadline:
                            raise ApiError(408, "APK 上传超时，请重试。")
                        chunk = stream.read1(min(remaining, CHUNK_BYTES))
                        if not chunk:
                            raise ApiError(400, "APK 上传不完整，请重新上传。")
                        out.write(chunk)
                        digest.update(chunk)
                        remaining -= len(chunk)
                code, name = self.verify(apk)
                record, changed = publish(apk, self.folder, code, name, digest.hexdigest())
                return {"latest": record, "changed": changed}
        except ReleaseConflict as error:
            raise ApiError(409, str(error)) from error
        except TimeoutError as error:
            raise ApiError(408, "APK 上传超时，请重试。") from error
        except (ConnectionError, subprocess.TimeoutExpired):
            raise ApiError(503, "APK 上传或校验中断，请稍后重试。") from None
        except OSError as error:
            logging.exception("Android release operation failed")
            raise ApiError(503, "发布服务暂时不可用，请稍后重试。") from error
        finally:
            self.upload_lock.release()
