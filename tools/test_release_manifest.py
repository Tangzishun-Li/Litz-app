"""Synthetic release and stream checks. No GitHub connection, APK tooling or installation."""
import hashlib
import io
import json
from pathlib import Path
import plistlib
import struct
import tempfile
import unittest
from unittest.mock import patch
from urllib.request import Request
import zipfile

import release_manifest as publisher
from release_manifest import release

TAG = "v5.3.14"
PREVIEW = "5.3.14-preview.1"
INDEX = (publisher.ROOT / "app/src/androidTest/assets/release-v1.json").read_bytes()


def asset(name, raw, tag=TAG):
    return dict(name=name, state="uploaded", size=len(raw), digest="sha256:" + hashlib.sha256(raw).hexdigest(),
                browser_download_url=release.DOWNLOAD + tag + "/" + name)


def github(raw=INDEX):
    packages = json.loads(INDEX)["packages"]
    assets = [asset(p["name"], ("fixture-" + p["platform"]).encode()) for p in packages]
    return dict(tag_name=TAG, draft=False, prerelease=False, assets=assets + [asset(release.INDEX, raw)])


class ReleaseManifest(unittest.TestCase):
    def setUp(self):
        self.stage = Path(self.enterContext(tempfile.TemporaryDirectory()))

    def test_shared_vector_and_publication(self):
        packages = release.verify_index(github(), INDEX)
        self.assertEqual(["stable", "preview", "preview"], [p["channel"] for p in packages])
        self.assertEqual(["universal", "x64", "arm64"], [p["arch"] for p in packages])
        self.assertEqual([54, 0, 0], [p["versionCode"] for p in packages])
        self.assertEqual(INDEX, release.index_bytes(TAG, packages))
        with patch("urllib.request.build_opener") as create:
            client = create.return_value
            client.open.side_effect = [io.BytesIO(json.dumps(github()).encode()), io.BytesIO(INDEX)]
            publisher.verify_published(TAG, INDEX)
            self.assertEqual(release.RELEASES + "/tags/" + TAG, client.open.call_args_list[0].args[0].full_url)
            self.assertEqual(release.DOWNLOAD + TAG + "/" + release.INDEX, client.open.call_args_list[1].args[0])

    def test_selection_requires_both_client_version_and_suitable_system(self):
        packages = release.verify_index(github(), INDEX)
        for current, code in (("5.3.13", 52), (PREVIEW, 53)):
            apk = publisher.select(packages, "android", "universal", current, os_major=26, code=code)
            self.assertEqual(("5.3.14", 54), (apk["version"], apk["versionCode"]))
        for current, code in (("5.3.15", 51), ("5.3.14", 53), (PREVIEW, 54), ("5.3.13", 55)):
            with self.assertRaises(ValueError):
                publisher.select(packages, "android", "universal", current, os_major=37, code=code)
        for platform, arch, os_major in (("windows", "x64", None), ("macos", "arm64", 14)):
            current = "5.3.13-preview.1"
            with self.assertRaisesRegex(ValueError, "explicit"):
                publisher.select(packages, platform, arch, current, os_major=os_major)
            item = publisher.select(packages, platform, arch, current, os_major=os_major, previews=True)
            self.assertEqual(PREVIEW, item["version"])
            self.assertIn(arch, item["name"])
            for version in ("5.3.14", PREVIEW, "5.3.14-preview.2", "unknown"):
                with self.assertRaises(ValueError):
                    publisher.select(packages, platform, arch, version, os_major=os_major, previews=True)
        for platform, arch, os_major in (("macos", "arm64", 13), ("macos", "arm64", None),
                                         ("windows", "arm64", None), ("macos", "x64", 14),
                                         ("android", "universal", 25), ("android", "x64", 37)):
            with self.assertRaises(ValueError):
                publisher.select(packages, platform, arch, "5.3.13", code=52, os_major=os_major, previews=True)
        with self.assertRaisesRegex(ValueError, "No v1"):
            publisher.select(None, "windows", "x64", "5.3.13", previews=True)

    def test_minor_upgrade_restarts_only_the_desktop_preview_number(self):
        self.check_stable_and_desktop_upgrade("5.4.0", 55, "5.3.14", 54, "5.3.14-preview.2")

    def test_patch_upgrade_uses_the_new_base_version_on_all_three_platforms(self):
        self.check_stable_and_desktop_upgrade("5.4.1", 56, "5.4.0", 55, "5.4.0-preview.1")
        self.check_stable_and_desktop_upgrade("5.4.2", 57, "5.4.1", 56, "5.4.1-preview.1")
        self.check_stable_and_desktop_upgrade("5.4.3", 58, "5.4.2", 57, "5.4.2-preview.1")

    def test_android_542_upgrades_without_a_desktop_preview(self):
        tag = "v5.4.2"
        name = "Litz-5.4.2.apk"
        body = b"fixture-android"
        entry = release.package_entry(tag, "android", "5.4.2", 57, len(body), hashlib.sha256(body).hexdigest())
        raw = release.index_bytes(tag, [entry])
        assets = [asset(name, body, tag), asset(release.INDEX, raw, tag)]
        packages = release.verify_index(dict(tag_name=tag, draft=False, prerelease=False, assets=assets), raw)
        self.assertEqual([entry], packages)
        for previous, code in (("5.4.1", 56), ("5.4.0", 55)):
            self.assertEqual(entry, publisher.select(packages, "android", "universal", previous, os_major=26, code=code))
        with self.assertRaises(ValueError):
            publisher.select(packages, "android", "universal", "5.4.2", os_major=26, code=57)

    def check_stable_and_desktop_upgrade(self, target, target_code, previous, previous_code, current):
        tag = "v" + target
        preview = target + "-preview.1"
        entries, assets = [], []
        for platform, version, code in (("android", target, target_code), ("windows", preview, 0),
                                        ("macos", preview, 0)):
            body = ("fixture-" + platform).encode()
            entry = release.package_entry(tag, platform, version, code, len(body), hashlib.sha256(body).hexdigest())
            entries.append(entry)
            assets.append(asset(entry["name"], body, tag))
        raw = release.index_bytes(tag, entries)
        assets.append(asset(release.INDEX, raw, tag))
        published = dict(tag_name=tag, draft=False, prerelease=False, assets=assets)
        packages = release.verify_index(published, raw)
        apk = publisher.select(packages, "android", "universal", previous, os_major=26, code=previous_code)
        self.assertEqual(("stable", target_code, f"Litz-{target}.apk"),
                         (apk["channel"], apk["versionCode"], apk["name"]))
        for platform, arch, os_major in (("windows", "x64", None), ("macos", "arm64", 14)):
            with self.assertRaisesRegex(ValueError, "explicit"):
                publisher.select(packages, platform, arch, current, os_major=os_major)
            item = publisher.select(packages, platform, arch, current, os_major=os_major, previews=True)
            self.assertEqual(("preview", preview), (item["channel"], item["version"]))
            with self.assertRaisesRegex(ValueError, "Not a desktop upgrade"):
                publisher.select(packages, platform, arch, item["version"], os_major=os_major, previews=True)

    def test_final_archives_and_real_machine_headers(self):
        def stage(platform, machine, version=PREVIEW, build="1"):
            name = release.package_name(TAG, platform, version)
            with zipfile.ZipFile(self.stage / name, "w") as z:
                if platform == "windows":
                    z.writestr("Litz Desktop/Litz.exe", b"MZ" + bytes(58) + struct.pack("<I", 64) + b"PE\0\0" + machine)
                else:
                    app = "Litz Desktop/Litz Desktop.app/Contents/"
                    z.writestr(app + "MacOS/Litz", b"\xcf\xfa\xed\xfe" + machine)
                    info = dict(CFBundleIdentifier="site.litzs.desktop.preview", LSMinimumSystemVersion="14.0",
                                CFBundleShortVersionString="5.3.14")
                    if build is not None:
                        info["CFBundleVersion"] = build
                    z.writestr(app + "Info.plist", plistlib.dumps(info))
        with zipfile.ZipFile(self.stage / "Litz-5.3.14.apk", "w") as apk:
            apk.writestr("AndroidManifest.xml", "fixture")
            apk.writestr("classes.dex", b"fixture")
        stage("windows", b"\x64\x86")
        stage("macos", b"\x0c\0\0\x01")
        raw = publisher.build(self.stage, TAG, 54, PREVIEW)
        doc = github(raw)
        for i, p in enumerate(json.loads(raw)["packages"]):
            doc["assets"][i] = asset(p["name"], (self.stage / p["name"]).read_bytes())
        self.assertEqual(3, len(release.verify_index(doc, raw)))
        with self.assertRaises(ValueError):
            publisher.build(self.stage, TAG, 54, "5.3.14")
        renamed = "5.3.14-preview.2"
        stage("windows", b"\x64\x86", renamed)
        for build in (None, "1", 2, "02", ""):
            stage("macos", b"\x0c\0\0\x01", renamed, build)
            with self.subTest(build=build), self.assertRaisesRegex(ValueError, "macOS preview version"):
                publisher.build(self.stage, TAG, 54, renamed)
        stage("macos", b"\x0c\0\0\x01", renamed, "2")
        result = json.loads(publisher.build(self.stage, TAG, 54, renamed))
        self.assertEqual(renamed, result["packages"][2]["version"])
        for platform in ("macos", "windows"):
            stage(platform, bytes(4))
            with self.assertRaisesRegex(ValueError, "arm64|x64"):
                publisher.build(self.stage, TAG, 54, PREVIEW)

    def test_published_index_is_not_its_own_authority(self):
        for i in range(4):
            for field, value in (("browser_download_url", "https://github.com@invalid.example/"),
                                 ("size", True), ("digest", "sha256:" + "0"*64), ("state", "starter")):
                row = github()
                row["assets"][i][field] = value
                with self.subTest(i=i, field=field), self.assertRaises(ValueError):
                    release.verify_index(row, INDEX)
            row = github()
            row["assets"].append(row["assets"][i])
            with self.assertRaises(ValueError):
                release.verify_index(row, INDEX)
        for bad in (dict(draft=True), dict(prerelease=True), dict(tag_name="v5.3.15")):
            with self.assertRaises(ValueError):
                release.verify_index(dict(github(), **bad), INDEX)
        for raw in (INDEX + b".", INDEX[:-1], INDEX.replace(b"stable", b"broken")):
            with self.assertRaises(ValueError):
                release.verify_index(github(), raw)

    def test_even_a_matching_index_digest_cannot_widen_the_contract(self):
        for old, new in ((b'"schema":1', b'"schema":2'), (b'"schema":1', b'"schema":1,"schema":1'),
                         (b'"schema":1', b'"schema":1,"admin":true'), (b'"preview"', b'"stable"'),
                         (b'"versionCode":54', b'"versionCode":true'), (b'"x64"', b'"arm64"'),
                         (b'"minOs":14', b'"minOs":13'), (b'"requiredServices":[]', b'"requiredServices":["all"]'),
                         (b"desktop-grants-v2", b"allow-all"), (b"5.3.14.apk", b"../5.3.14.apk")):
            raw = INDEX.replace(old, new)
            self.assertNotEqual(raw, INDEX)
            with self.subTest(field=old), self.assertRaises(ValueError):
                release.verify_index(github(raw), raw)

    def test_interruption_range_corruption_and_old_cache_shape(self):
        with patch("urllib.request.build_opener") as create:
            client = create.return_value
            def sync(row, *bodies):
                client.open.side_effect = [io.BytesIO(json.dumps(row).encode()), *map(io.BytesIO, bodies)]
                return release.sync(self.stage)
            legacy = github()
            legacy["assets"] = legacy["assets"][:1]
            body = b"fixture-android"
            self.assertEqual(TAG, sync(legacy, body))
            old = release.latest(self.stage)
            self.assertEqual(TAG, sync(github(), INDEX))
            self.assertEqual(old, release.latest(self.stage))
            with self.assertRaises(ValueError):
                sync(github(), INDEX[:-1])
            self.assertEqual(old, release.latest(self.stage))
            digest = hashlib.sha256(body).hexdigest()
            file = self.stage / "updates" / (digest + ".apk")
            file.write_bytes(bytes(len(body)))
            for corrupt in (body[:-1], bytes(len(body)), body + b"."):
                with self.assertRaises(ValueError):
                    sync(github(), INDEX, corrupt)
            sync(github(), INDEX, body)
            status, headers, blocks = release.package(self.stage, "/updates/apk/" + digest, "bytes=5-")
            self.assertEqual((206, "bytes 5-14/15"), (status, headers["Content-Range"]))
            self.assertEqual(digest, hashlib.sha256(body[:5] + b"".join(blocks)).hexdigest())
            with self.assertRaises(ValueError):
                release.package(self.stage, "/updates/apk/" + digest, "bytes=15-")
            old_release = dict(tag_name="v5.3.13", assets=[asset("Litz-5.3.13.apk", b"old", "v5.3.13")])
            with self.assertRaisesRegex(ValueError, "roll back"):
                sync(old_release)
            self.assertEqual(old, release.latest(self.stage))

    def test_redirects_and_preview_cache(self):
        handler = release.OfficialOnly()
        for dest in ("https://github.com/another/repo", "http://objects.githubusercontent.com/f",
                     "https://objects.githubusercontent.com@invalid.example/f", "file:///example"):
            with self.assertRaises(ValueError):
                handler.redirect_request(Request(github()["assets"][0]["browser_download_url"]), None, 302, "", {}, dest)
        tag = "v" + PREVIEW
        apk = asset("Litz-" + PREVIEW + ".apk", b"test", tag)
        row = release.package_entry(tag, "android", PREVIEW, 53, 4, apk["digest"][7:])
        raw = release.index_bytes(tag, [row])
        preview = dict(tag_name=tag, prerelease=True, draft=False, assets=[apk, asset(release.INDEX, raw, tag)])
        with patch("urllib.request.build_opener") as create:
            create.return_value.open.side_effect = [io.BytesIO(json.dumps([preview]).encode()),
                                                    io.BytesIO(raw), io.BytesIO(b"test")]
            self.assertEqual([tag], release.sync_previews(self.stage))
        self.assertIsNone(release.latest(self.stage))
        self.assertEqual([tag], [item["tag_name"] for item in release.previews(self.stage)])


if __name__ == "__main__":
    unittest.main()
