"""Offline preview contract. No SDK, device, accounts or network required."""
import hashlib
import json
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile
import unittest

import android_preview as preview


ROOT = Path(__file__).resolve().parents[2]


def plan(*args, ok=True):
    result = subprocess.run([sys.executable, "-B", ".github/scripts/test-plan.py", *args],
                            cwd=ROOT, capture_output=True, encoding="utf-8")
    if (result.returncode == 0) != ok:
        raise AssertionError(result.stderr or result.stdout or args)
    return result.stdout.strip()


class PreviewTests(unittest.TestCase):
    def test_named_single_and_combined_sets(self):
        singles = set()
        for suite, count in (("preview-workspace", 7), ("preview-reader", 3), ("preview-music", 8)):
            names = preview.files(suite)
            self.assertEqual(len(names), count)
            self.assertFalse(singles.intersection(names))
            singles.update(names)
        self.assertEqual(set(preview.files("preview-all")), singles)
        self.assertEqual(len(preview.files("preview-all", "gallery")), 15)
        self.assertTrue({"home.png", "home-following.png", "home-reminders.png"} <=
                        set(preview.files("preview-workspace")))
        with self.assertRaises(ValueError):
            preview.files("preview-music", "reader-gallery")
        with self.assertRaises(ValueError):
            preview.files("preview-../music")

    def test_detail_set_keeps_existing_gallery_unchanged(self):
        self.assertEqual(preview.files("preview-hosts"), {"ops-overview.png": "hosts"})
        expected = set("library b5-rss-list discovery refresh-plan ops-overview ops-backup widgets-live music-favorites music-details music-candidates".split())
        self.assertEqual(preview.files("preview-details"), {name+".png": "details" for name in expected})
        self.assertFalse(set(preview.files("preview-details")) & set(preview.files("preview-all")))
        with tempfile.TemporaryDirectory() as tmp:
            for group in ("identity", "screenFixtures", "previewGallery"):
                (Path(tmp) / (group + ".log")).write_text("result", encoding="utf-8")
            plan("preview", "complete", "preview-details", tmp)
            (Path(tmp) / "screenFixtures.log").unlink()
            plan("preview", "complete", "preview-details", tmp, ok=False)

    def test_workflow_only_accepts_manual_preview_inputs(self):
        workflow = (ROOT / ".github/workflows/devcheck.yml").read_text(encoding="utf-8")
        self.assertIn("workflow_dispatch:", workflow)
        self.assertNotIn("pull_request:", workflow)
        choices = set(workflow.split("options: [", 1)[1].split("]", 1)[0].split(", "))
        original = {"compile", "reader", "workspace", "startup", "upgrade", "music17"}
        self.assertEqual(choices, original | set(preview.SUITES))
        debug = workflow.split("Build the debug pair", 1)[1].split("- name:", 1)[0]
        self.assertIn(":app:assembleDebug :app:assembleDebugAndroidTest", debug)
        self.assertNotIn("Release", debug)
        self.assertNotIn("docker", debug)
        self.assertIn("out/android-preview/manifest.json", workflow)
        self.assertIn("if-no-files-found: error", workflow)
        for step in workflow.split("- name:"):
            if "scripts/compile.sh" in step or "scripts/android-launch.sh" in step:
                self.assertIn("!startsWith(inputs.suite, 'preview-')", step)

    def test_dispatch_selection_cannot_register_or_verify_formal_suite(self):
        self.assertNotIn("previewGallery", plan("groups"))
        self.assertIn("GalleryTest", plan("screens"))
        self.assertIn("ReadingPerformanceTest", plan("performance"))
        self.assertEqual(plan("preview", "previewGallery"), "site.litzs.pulse.GalleryTest#renderGallery")
        with tempfile.TemporaryDirectory() as tmp:
            for group in ("identity", "previewReader"):
                (Path(tmp) / (group + ".log")).write_text("result", encoding="utf-8")
            plan("preview", "complete", "preview-reader", tmp)
            plan("preview", "complete", "preview-all", tmp, ok=False)
            plan("complete", "reader", tmp, ok=False)

    def test_skipped_and_wrong_test_methods_fail_even_with_ok(self):
        with tempfile.TemporaryDirectory() as tmp:
            log = Path(tmp) / "previewGallery.log"
            for method, status in (("renderGallery", 0), ("renderGallery", -3), ("renderWidgetGallery", 0)):
                log.write_text("INSTRUMENTATION_STATUS: class=site.litzs.pulse.GalleryTest\n"
                               f"INSTRUMENTATION_STATUS: test={method}\n"
                               f"INSTRUMENTATION_STATUS_CODE: {status}\nOK (1 test)\n", encoding="utf-8")
                plan("preview", "verify", "previewGallery", str(log),
                     ok=(method == "renderGallery" and status == 0))
            log.write_text("OK (0 tests)\n", encoding="utf-8")
            plan("preview", "verify", "previewGallery", str(log), ok=False)

    def test_provenance_checksums_and_strict_inputs(self):
        env = dict(SUITE="preview-workspace", GITHUB_SHA="1" * 40, PREVIEW_START="1000",
                   GITHUB_RUN_ID="17", GITHUB_RUN_ATTEMPT="2")
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            frames = root / "frames"
            frames.mkdir()
            # This temporary fixture exercises PNG and digest checks only.
            # A new gallery scene can precede its first published screenshot.
            samples = {"home-following.png": "albums.png", "home-reminders.png": "catalog.png"}
            for name in preview.files(env["SUITE"]):
                shutil.copyfile(ROOT / "docs/screens" / samples.get(name, name), frames / name)
            dest = root / "ready"
            preview.publish(frames, dest, env, 1035)
            manifest = json.loads((dest / "manifest.json").read_text(encoding="utf-8"))
            self.assertEqual(manifest["sha"], env["GITHUB_SHA"])
            self.assertEqual(manifest["first_transfer_seconds"], 35)
            self.assertEqual(manifest["run_attempt"], 2)
            self.assertEqual(len(manifest["images"]), 7)
            for shot in manifest["images"]:
                data = (dest / shot["file"]).read_bytes()
                self.assertEqual(shot["sha256"], hashlib.sha256(data).hexdigest())
            with self.assertRaises(FileExistsError):
                preview.publish(frames, dest, env, 1035)
            with self.assertRaises(ValueError):
                preview.publish(frames, root / "bad-sha", dict(env, GITHUB_SHA="short"), 1035)
            with self.assertRaises(ValueError):
                preview.publish(frames, root / "bad-time", env, 999)
            (frames / "extra.txt").touch()
            with self.assertRaises(ValueError):
                preview.publish(frames, root / "unexpected", env, 1035)
            (frames / "extra.txt").unlink()
            shutil.copyfile(frames / "home.png", frames / "devices.png")
            with self.assertRaisesRegex(ValueError, "Repeated"):
                preview.publish(frames, root / "duplicate", env, 1035)
            (frames / "home.png").write_bytes(b"\x89PNG\r\n\x1a\n")
            with self.assertRaisesRegex(SystemExit, "Incomplete"):
                preview.publish(frames, root / "invalid", env, 1035)
            (frames / "home.png").unlink()
            with self.assertRaises(ValueError):
                preview.publish(frames, root / "missing", env, 1035)


if __name__ == "__main__":
    unittest.main()
