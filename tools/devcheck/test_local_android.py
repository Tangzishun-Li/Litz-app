"""Exercise admission and eligibility without invoking Gradle or a device."""
from contextlib import nullcontext
import json
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import time
import unittest
from unittest.mock import patch

import local_android as android


class LocalAndroidTest(unittest.TestCase):
    def test_ignored_sources_are_rejected_until_removed(self):
        with tempfile.TemporaryDirectory() as tmp, patch.dict(os.environ, {
            "GIT_CONFIG_GLOBAL": os.devnull, "GIT_CONFIG_NOSYSTEM": "1", "GIT_CONFIG_COUNT": "0",
        }):
            root = Path(tmp)
            def git(*args):
                subprocess.run(["git", *args], cwd=root, check=True, stdout=subprocess.DEVNULL)
            git("init", "-q")
            (root / ".gitignore").write_text("local/\n*.log\n**/build/\n", encoding="utf8")
            git("add", ".gitignore")
            git("-c", "user.name=Tester", "-c", "user.email=test@example.invalid",
                "-c", "commit.gpgsign=false", "commit", "-m", "Synthetic baseline")
            with patch.object(android, "ROOT", root):
                original = android.inputs()
                for path in ("app/src/main/java/example/local/Probe.kt", "app/src/main/assets/p.log"):
                    ignored = root / path
                    ignored.parent.mkdir(parents=True)
                    for contents in ("class Probe", "changed"):
                        ignored.write_text(contents, encoding="utf8")
                        with self.assertRaisesRegex(RuntimeError, "ignored inputs"):
                            android.inputs()
                    ignored.unlink()
                    self.assertEqual(original, android.inputs())
                (root / "app/build").mkdir()
                (root / "app/build/generated.log").write_text("output", encoding="utf8")
                self.assertEqual(original, android.inputs())

    @unittest.skipUnless(sys.platform == "win32", "Windows subprocess flags")
    def test_queued_input_change_never_starts_gradle(self):
        with tempfile.TemporaryDirectory() as tmp, patch.dict(os.environ, {"LOCALAPPDATA": tmp}), \
                patch.object(sys, "argv", ["local_android.py", "fast"]), \
                patch.object(android, "wrapper_cached", return_value=True), \
                patch.object(android, "slot", return_value=nullcontext()), \
                patch.object(android, "environment", return_value={}), \
                patch.object(android, "inputs", side_effect=[("a"*40, "x"), ("a"*40, "y")]), \
                patch.object(android, "run_build") as runner:
            with self.assertRaisesRegex(RuntimeError, "while queued"):
                android.main()
            runner.assert_not_called()

    @unittest.skipUnless(sys.platform == "win32", "Windows process interlock")
    def test_interrupted_launcher_does_not_release_child_build(self):
        # Only a disposable Python worker is started. Exit its synthetic parent
        # while it still owns the byte lock, then keep the child alive briefly.
        child = """
import time
from pathlib import Path
Path('alive').touch()
for _ in range(400):
    if Path('finish').exists():
        break
    time.sleep(.025)
Path('finished').touch()
"""
        parent = """
from pathlib import Path
import os, subprocess, sys, time
import local_android as a
root = a.ROOT = Path(sys.argv[1])
def interrupted(cmd, **kw):
    subprocess.Popen(cmd, **kw)
    os._exit(31)
with a.slot(root, 0, lambda: True):
    (root / 'locked').touch()
    for _ in range(400):
        if (root / 'go').exists():
            break
        time.sleep(.025)
    a.subprocess.run = interrupted
    a.run_build(root, 'a'*40, [sys.executable, '-B', '-c', sys.argv[2]], dict(os.environ))
"""
        with tempfile.TemporaryDirectory() as tmp:
            state = Path(tmp)
            def wait_file(name):
                for _ in range(300):
                    if (state / name).is_file():
                        return
                    time.sleep(.025)
                self.fail(name)
            def reserve():
                return android.slot(state, 0, lambda: True)
            with subprocess.Popen([sys.executable, "-B", "-c", parent, tmp, child],
                                  cwd=Path(android.__file__).parent,
                                  creationflags=subprocess.CREATE_NO_WINDOW,
                                  stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL) as proc:
                wait_file("locked")
                with self.assertRaises(TimeoutError), reserve():
                    self.fail("second process entered")
                (state / "go").touch()
                self.assertEqual(proc.wait(timeout=15), 31)
                wait_file("alive")
                with self.assertRaisesRegex(RuntimeError, "Interrupted"), reserve():
                    self.fail("orphan child admitted another build")
                (state / "finish").touch()
                wait_file("finished")
                time.sleep(.15)
                (state / "android.running").unlink()
                with reserve():
                    pass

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
