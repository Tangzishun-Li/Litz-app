"""Hermetic checks for the optional preview mirror. No external downloads."""
import hashlib
import io
import json
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch

import update_cache


def manifest(name):
    raw = name.encode()
    tag, filename = "v" + name, "Litz-" + name + ".apk"
    url = f"https://github.com/{update_cache.PROJECT}/releases/download/{tag}/{filename}"
    asset = dict(name=filename, size=len(raw), browser_download_url=url, state="uploaded",
                 digest="sha256:" + hashlib.sha256(raw).hexdigest())
    return dict(tag_name=tag, draft=False, prerelease="-" in name, assets=[asset])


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
