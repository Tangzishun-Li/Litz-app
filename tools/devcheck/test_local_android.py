"""Exercise admission and eligibility without invoking Gradle or a device."""
from contextlib import nullcontext
import json
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest
from unittest.mock import patch

import local_android as android


class LocalAndroidTest(unittest.TestCase):
    def test_task_limits_and_offline_default(self):
        for mode in android.TASKS:
            cmd = android.commands(mode)
            self.assertIn("--offline", cmd)
            self.assertIn("--max-workers=4", cmd)
            self.assertIn("-Dorg.gradle.jvmargs=-Xmx4096m -Dfile.encoding=UTF-8", cmd)
            self.assertIn("-Pkotlin.compiler.execution.strategy=in-process", cmd)
            self.assertNotIn("--offline", android.commands(mode, online=True))
            self.assertFalse(any("sign" in t.lower() or "publish" in t.lower()
                                 or "install" in t.lower() for t in cmd))
        self.assertIn(":app:compileDebugAndroidTestKotlin", android.commands("fast"))
        self.assertIn(":app:testDebugUnitTest", android.commands("fast"))
        self.assertNotIn(":app:assembleRelease", android.commands("fast"))

    def test_missing_distribution_cannot_bootstrap_offline(self):
        with tempfile.TemporaryDirectory() as tmp, patch.object(Path, "home", return_value=Path(tmp)):
            self.assertFalse(android.wrapper_cached())

    def test_env_excludes_secrets_and_build_overrides(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            env = {"PATH": "bin", "GITHUB_ACTIONS": "true", "GITHUB_TOKEN": "synthetic",
                   "JAVA_TOOL_OPTIONS": "synthetic", "ORG_GRADLE_PROJECT_litzMigration": "synthetic"}
            with patch.dict(os.environ, env), patch.object(android, "ROOT", root), \
                    patch.object(Path, "home", return_value=root), \
                    patch.object(android, "java_home", return_value=root), \
                    patch.object(android, "sdk_home", return_value=root):
                result = android.environment(root)
                self.assertEqual(set(result) & set(env), {"PATH"})
                self.assertEqual(Path(result["ANDROID_USER_HOME"]), root / "android-user")
                (root / "gradle.properties").write_text("litzMigration=fake\n", encoding="utf8")
                with self.assertRaises(RuntimeError):
                    android.environment(root)

    @unittest.skipUnless(sys.platform == "win32", "Windows byte range lock")
    def test_busy_memory_and_single_slot(self):
        with tempfile.TemporaryDirectory() as tmp:
            def reserve(ready=True):
                return android.slot(Path(tmp), 0, lambda: ready)
            with self.assertRaises(TimeoutError), reserve(False):
                self.fail("low memory admitted")
            with reserve():
                with self.assertRaises(TimeoutError), reserve():
                    self.fail("two builds admitted")
            with reserve():
                pass

    @unittest.skipUnless(sys.platform == "win32", "Windows subprocess flags")
    def test_changed_checkout_invalidates_result(self):
        a, b = ("a"*40, "original"), ("a"*40, "edited")
        with tempfile.TemporaryDirectory() as tmp, patch.dict(os.environ, {"LOCALAPPDATA": tmp}), \
                patch.object(sys, "argv", ["local_android.py", "fast"]), \
                patch.object(android, "wrapper_cached", return_value=True), \
                patch.object(android, "slot", return_value=nullcontext()), \
                patch.object(android, "environment", return_value={}), \
                patch.object(android, "inputs", side_effect=[a, a, b]), \
                patch.object(subprocess, "run", return_value=subprocess.CompletedProcess([], 0)):
            self.assertEqual(android.main(), 1)
            report, = (Path(tmp) / "LitzDevCheck").glob("run-*.json")
            result = json.loads(report.read_text("utf8"))
            self.assertTrue(result["changedDuringBuild"])
            self.assertFalse(result["passed"])


if __name__ == "__main__":
    unittest.main()
