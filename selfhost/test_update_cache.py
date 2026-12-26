"""Hermetic checks for the stable and preview mirrors. No external downloads."""
import hashlib
import io
import json
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch

import update_cache


def manifest(name, raw=None):
    if raw is None:
        raw = name.encode()
    tag, filename = "v" + name, "Litz-" + name + ".apk"
    url = f"https://github.com/{update_cache.PROJECT}/releases/download/{tag}/{filename}"
    asset = dict(name=filename, size=len(raw), browser_download_url=url, state="uploaded",
                 digest="sha256:" + hashlib.sha256(raw).hexdigest())
    return dict(tag_name=tag, draft=False, prerelease="-" in name, assets=[asset])


class CacheRegistrationTest(unittest.TestCase):
    def setUp(self):
        self.root = Path(self.enterContext(tempfile.TemporaryDirectory()))
        self.directory = self.root / "updates"
        self.slot = self.directory / "latest.json"
        self.highest = self.directory / "highest-latest.json"
        self.body = b"5.3.14"
        self.current = manifest("5.3.14")
        self.digest = hashlib.sha256(self.body).hexdigest()
        self.apk = self.directory / (self.digest + ".apk")
        self.http = self.enterContext(patch("update_cache.urllib.request.build_opener")).return_value

    def sync(self, row, *bodies):
        self.http.open.side_effect = [io.BytesIO(json.dumps(row).encode()), *map(io.BytesIO, bodies)]
        return (update_cache.sync_previews if isinstance(row, list) else update_cache.sync)(self.root)

    def test_missing_short_and_same_size_corruption_preserve_version_and_hash(self):
        for damaged in (None, self.body[:-1], bytes(len(self.body))):
            with self.subTest(damaged=damaged):
                self.sync(self.current, self.body)
                if damaged is None:
                    self.apk.unlink()
                else:
                    self.apk.write_bytes(damaged)
                self.assertIsNone(update_cache.latest(self.root))
                self.assertIsNone(update_cache.package(self.root, "/updates/apk/" + self.digest, None))
                with self.assertRaisesRegex(ValueError, "roll back"):
                    self.sync(manifest("5.3.13"))
                with self.assertRaisesRegex(ValueError, "same version"):
                    self.sync(manifest("5.3.14", b"change"))
                with self.assertRaisesRegex(ValueError, "Invalid package"):
                    self.sync(self.current, b"change")
                self.assertEqual("v5.3.14", self.sync(self.current, self.body))
                self.assertEqual(self.body, self.apk.read_bytes())
                self.assertEqual(update_cache.manifest(self.current), update_cache.latest(self.root))
                with self.assertRaisesRegex(ValueError, "same version"):
                    self.sync(manifest("5.3.14", b"change"))

    def test_legacy_slot_migrates_without_file_and_survives_missing_listing(self):
        self.directory.mkdir()
        self.slot.write_text(json.dumps(update_cache.manifest(self.current)))
        with self.assertRaisesRegex(ValueError, "roll back"):
            self.sync(manifest("5.3.13"))
        self.assertTrue(self.highest.exists())
        self.slot.unlink()
        with self.assertRaisesRegex(ValueError, "roll back"):
            self.sync(manifest("5.3.13"))
        with self.assertRaisesRegex(ValueError, "same version"):
            self.sync(manifest("5.3.14", b"change"))
        self.assertEqual("v5.3.14", self.sync(self.current, self.body))

    def test_damaged_registration_is_never_treated_as_an_empty_cache(self):
        self.sync(self.current, self.body)
        for record in (self.slot, self.highest):
            good = record.read_bytes()
            for invalid in (b"{", b"null", b" " * 8193, good.replace(b"{", b'{"tag_name":"v5.3.12",', 1)):
                with self.subTest(record=record.name, size=len(invalid)):
                    record.write_bytes(invalid)
                    self.assertIsNone(update_cache.latest(self.root))
                    with self.assertRaisesRegex(ValueError, "registration"):
                        self.sync(manifest("5.3.13"))
                    with self.assertRaisesRegex(ValueError, "registration"):
                        update_cache.store(self.root, self.current, io.BytesIO(self.body))
                    self.assertEqual(invalid, record.read_bytes())
                    self.assertEqual(self.body, self.apk.read_bytes())
            record.write_bytes(good)
        self.assertEqual(update_cache.manifest(self.current), update_cache.latest(self.root))

    def test_late_download_must_recheck_registration_inside_commit(self):
        for winner, body, error in (("5.3.15", b"newer", "roll back"), ("5.3.14", b"winner", "same version")):
            with self.subTest(winner=winner), tempfile.TemporaryDirectory() as temp:
                root = Path(temp)
                def respond(request, timeout):
                    if not isinstance(request, str):
                        return io.BytesIO(json.dumps(self.current).encode())
                    # The other writer commits after the version check but before this transfer ends.
                    update_cache.store(root, manifest(winner, body), io.BytesIO(body))
                    return io.BytesIO(self.body)
                self.http.open.side_effect = respond
                with self.assertRaisesRegex(ValueError, error):
                    update_cache.sync(root)
                self.assertEqual(update_cache.manifest(manifest(winner, body)), update_cache.latest(root))
                self.assertFalse((root / "updates" / self.apk.name).exists())

    def test_late_identical_package_cannot_restore_an_obsolete_asset_id(self):
        self.current["assets"][0]["id"] = 100
        replacement = manifest("5.3.14")
        replacement["assets"][0]["id"] = 101

        def respond(request, timeout):
            if not isinstance(request, str):
                return io.BytesIO(json.dumps(self.current).encode())
            self.sync(replacement, self.body)
            return io.BytesIO(self.body)

        self.http.open.side_effect = respond
        with self.assertRaisesRegex(ValueError, "Superseded"):
            update_cache.sync(self.root)
        self.assertEqual(update_cache.manifest(replacement), update_cache.latest(self.root))

    def test_interrupted_publication_hides_old_listing_until_same_digest_repair(self):
        self.sync(manifest("5.3.13"), b"5.3.13")
        replace = update_cache.os.replace

        def interrupt(source, target):
            if target == self.slot:
                raise OSError("interrupted")
            replace(source, target)

        with patch("update_cache.os.replace", side_effect=interrupt), self.assertRaises(OSError):
            self.sync(self.current, self.body)
        self.assertIsNone(update_cache.latest(self.root))
        with self.assertRaisesRegex(ValueError, "roll back"):
            self.sync(manifest("5.3.13"))
        self.assertEqual("v5.3.14", self.sync(self.current, self.body))
        self.assertEqual(update_cache.manifest(self.current), update_cache.latest(self.root))

    def test_withdrawal_retains_preview_floor_and_late_lists_cannot_change_it(self):
        name = "5.3.14-preview.1"
        row = manifest(name)
        self.sync([row], name.encode())
        (self.directory / "highest-preview-preview.1.json").unlink()  # pre-migration mirror
        self.sync([])
        self.assertEqual([], update_cache.previews(self.root))
        with self.assertRaisesRegex(ValueError, "roll back"):
            self.sync([manifest("5.3.13-preview.1")])
        with self.assertRaisesRegex(ValueError, "same version"):
            self.sync([manifest(name, b"change")])
        for stale, fresh, bodies in (([], [row], [name.encode()]), ([row], [], [])):
            def respond(request, timeout):
                self.sync(fresh, *bodies)
                return io.BytesIO(json.dumps(stale).encode())
            self.http.open.side_effect = respond
            with self.assertRaisesRegex(ValueError, "Superseded"):
                update_cache.sync_previews(self.root)
            expected = [update_cache.manifest(item, preview=True) for item in fresh]
            self.assertEqual(expected, update_cache.previews(self.root))
        self.assertEqual("v5.3.14", self.sync(self.current, self.body))


class PreviewSyncTest(unittest.TestCase):
    def test_refresh_uses_only_project_urls_and_keeps_stable_manifest(self):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            stable = manifest("5.2.3")
            update_cache.store(root, stable, io.BytesIO(b"5.2.3"))
            selected = ["5.2.4-" + name for name in ("music", "reader", "interests", "rss")]
            selected.append("5.3.14-preview.1")
            self.assertIsNone(update_cache.PREVIEW.fullmatch("v5.3.14-previewX1"))
            rows = [manifest(name) for name in selected]
            blocked = manifest("5.2.5-music")
            blocked["assets"][0]["browser_download_url"] = "https://invalid.example/file"
            responses = [io.BytesIO(json.dumps([stable, blocked, *rows]).encode())]
            responses.extend(io.BytesIO(name.encode()) for name in selected)
            with patch("update_cache.urllib.request.build_opener") as create:
                client = create.return_value
                client.open.side_effect = responses
                self.assertEqual(["v"+name for name in selected], update_cache.sync_previews(root))
                calls = client.open.call_args_list
                self.assertEqual(update_cache.RELEASES+"?per_page=30", calls[0].args[0].full_url)
                self.assertEqual([row["assets"][0]["browser_download_url"] for row in rows],
                                 [call.args[0] for call in calls[1:]])
                client.open.side_effect = [io.BytesIO(b"invalid")]
                with self.assertRaises(ValueError):
                    update_cache.sync_previews(root)
                self.assertEqual(5, len(update_cache.previews(root)))
                client.open.side_effect = [io.BytesIO(json.dumps(rows[:1]).encode())]
                self.assertEqual(["v5.2.4-music"], update_cache.sync_previews(root))
                self.assertEqual(1, len(update_cache.previews(root)))
                self.assertEqual(8, client.open.call_count)
            self.assertEqual(update_cache.manifest(stable), update_cache.latest(root))


if __name__ == "__main__":
    unittest.main()
