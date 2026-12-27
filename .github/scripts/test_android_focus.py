"""Exercise the device selection and report contracts without a device or SDK."""
from contextlib import redirect_stdout
import io
import json
from pathlib import Path
import runpy
import subprocess
import sys
from tempfile import TemporaryDirectory
import unittest
from unittest.mock import patch

from preflight import bash_program


def plan(*args):
    script = str(Path(__file__).with_name("test-plan.py"))
    with patch.object(sys, "argv", [script, *args]), redirect_stdout(io.StringIO()) as output:
        state = runpy.run_path(script)
    return state, output.getvalue()


class FocusTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.state, output = plan("owners")
        cls.owners = json.loads(output)

    def test_only_whole_classes_get_a_focus_owner(self):
        self.assertEqual(self.owners["RepoTopicTest"], ["music17", "workspace", "focus_workspace"])
        self.assertEqual(self.owners["NavigationTest"], ["workspace", "focus_home"])
        self.assertEqual(self.owners["RssWorkflowTest"], ["music17", "reader", "workspace"])
        self.assertEqual(self.owners["DirectUpgradeTest"], ["upgrade"])
        self.assertNotIn("ReaderMigrationTest", self.owners)
        self.assertFalse(any(s.startswith("focus_") for s in self.owners["StartupAndCardsTest"]))

    def test_focus_cannot_supply_full_coverage_or_select_unknown_methods(self):
        s = self.state
        self.assertEqual(set(s["focus"]), {"focus_home", "focus_reader", "focus_music",
                                          "focus_rss", "focus_workspace"})
        full = set().union(*(s["selected"](group) for suite in s["full_suites"]
                             for group in s["suites"][suite]))
        self.assertEqual(full, s["hosted"])
        for name in s["focus"]:
            self.assertEqual(s["suites"][name], {"identity", name})
            selected = s["selected"](name)
            self.assertTrue(set() < selected < full)
            self.assertFalse(any(m.startswith("GalleryTest#") for m in selected))
        with patch.dict(s["groups"], focus_home="NavigationTest#typo"):
            with self.assertRaisesRegex(SystemExit, "No tests matched"):
                s["selected"]("focus_home")

    def log(self, group):
        for selector in sorted(self.state["selected"](group)):
            name, method = selector.split("#")
            package = self.state["packages"][name]
            yield (f"INSTRUMENTATION_STATUS: class={package}.{name}\n"
                   f"INSTRUMENTATION_STATUS: test={method}\n"
                   "INSTRUMENTATION_STATUS_CODE: 0\n")

    def test_skipped_missing_duplicate_and_unrelated_methods_block_even_with_ok(self):
        with TemporaryDirectory() as tmp:
            report = Path(tmp) / "focus_music.log"
            verify = self.state["verify_log"]
            rows = list(self.log("focus_music"))
            ok = f"OK ({len(rows)} tests)\n"
            report.write_text("".join(rows) + ok)
            verify("focus_music", report)
            for broken in (rows[1:], rows + rows[:1], rows[1:] + list(self.log("identity")),
                           [rows[0].replace("CODE: 0", "CODE: -3"), *rows[1:]]):
                report.write_text("".join(broken) + ok)
                with self.assertRaises(SystemExit):
                    verify("focus_music", report)

    def test_completion_requires_both_exact_logs_and_cannot_count_as_full(self):
        with TemporaryDirectory() as tmp:
            for group in ("identity", "focus_home"):
                rows = list(self.log(group))
                (Path(tmp) / f"{group}.log").write_text("".join(rows) + f"OK ({len(rows)} tests)\n")
            plan("complete", "focus_home", tmp)
            with self.assertRaises(SystemExit):
                plan("complete", "workspace", tmp)
            (Path(tmp) / "focus_home.log").write_text("OK (1 test)\n")
            with self.assertRaises(SystemExit):
                plan("complete", "focus_home", tmp)

    @unittest.skipUnless(bash_program(), "Bash unavailable for local shell checks")
    def test_input_allowlist_before_kvm(self):
        launch = Path(__file__).with_name("android-launch.sh").read_text(encoding="utf-8")
        # Run only the allowlist and checksum check, never the host or device steps.
        check = launch[launch.index('case "$SUITE" in'):launch.index("test -c /dev/kvm")]
        self.assertTrue(check)
        pair = ["debug.apk", "tests.apk"]
        triple = [*pair, "release.apk"]
        for suite, files, manifest, accepted in (
            ("focus_reader", pair, pair, True), ("focus_music", triple, triple, True),
            ("focus_rss", pair, pair[:1], False), ("focus_typo", pair, pair, False),
            ("reader", pair, pair, False), ("reader", triple, triple, True),
            ("previews", pair, pair, False), ("signed", ["release.apk"], ["release.apk"], True),
        ):
            with self.subTest(suite=suite, files=files), TemporaryDirectory() as tmp:
                inputs = Path(tmp) / "out/test"
                inputs.mkdir(parents=True)
                for filename in files:
                    (inputs / filename).write_bytes(filename.encode())
                cmd = 'set -euo pipefail\nSUITE=$0\n(cd out/test && sha256sum "$@" > SHA256SUMS)\n'
                run = subprocess.run([bash_program(), "-c", cmd + check, suite, *manifest],
                                     cwd=tmp, capture_output=True)
                self.assertEqual(run.returncode == 0, accepted, run.stderr)


if __name__ == "__main__":
    unittest.main()
