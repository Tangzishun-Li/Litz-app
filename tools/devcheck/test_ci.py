"""Offline CI routing tests. No network requests, emulators or production credentials."""
import os
import runpy
import sys
from pathlib import Path
import subprocess
import tempfile
import unittest
from unittest.mock import patch

import ci

APP = "app/src/main/java/site/litzs/pulse/"
TEST = "app/src/androidTest/java/site/litzs/pulse/"
MUSIC = APP + "ui/MusicPlayer.kt"
READER = APP + "ui/Reading.kt"
BASE, SHA, TREE, PREV = ("1"*40, "2"*40, "3"*40, "4"*40)


class Scope(unittest.TestCase):
    def test_no_mobile_build(self):
        for paths, expected in [
            (["docs/guide.md", "desktop/src/pages/music.rs"], []),
            (["selfhost/sync/relay.py"], ["gateway"]),
            (["selfhost/fnos/compose.yaml"], ["gateway", "playback"]),
            (["selfhost/music_shelf.py"], ["gateway", "playback"]),
            (["macos/App/Views.swift", "README.md"], []),
        ]:
            with self.subTest(paths=paths):
                self.assertEqual(ci.affected(paths).jobs, expected)

    def test_only_unit_tests(self):
        plan = ci.affected(["app/src/test/java/site/litzs/pulse/PageMotionTest.kt"])
        self.assertEqual((plan.build, plan.jobs), ("jvm", ["build"]))

    def test_focus_and_mixed_changes(self):
        for source, expected in {
            "ui/OrbitDock.kt": "focus_home", "ui/HomeMedia.kt": "focus_home",
            "ui/ReaderSegments.kt": "focus_rss", "ui/ReaderAlerts.kt": "focus_rss", "rss/ReaderSchedule.kt": "focus_rss",
            "ui/Reading.kt": "focus_reader", "ui/ShelfHeader.kt": "focus_reader",
            "ui/MusicPlayer.kt": "focus_music", "ui/TopicDesk.kt": "focus_workspace",
        }.items():
            with self.subTest(source=source):
                plan = ci.affected([APP + source, "desktop/src/pages/music.rs", "README.md"])
                self.assertEqual((plan.build, plan.suites), ("debug", (expected,)))
        self.assertEqual(set(ci.affected([APP+"ui/ReadingMusic.kt"]).suites), {"focus_music", "focus_reader"})
        plan = ci.affected([READER, MUSIC, "selfhost/feeds.py"])
        self.assertEqual(set(plan.suites), {"focus_music", "focus_reader"})
        self.assertEqual(plan.jobs, ["gateway", "build", "emulator"])

    def test_test_edits_must_cover_whole_class(self):
        self.assertEqual(ci.affected([TEST + "RepoTopicTest.kt"]).suites, ("focus_workspace",))
        self.assertIn("upgrade", ci.affected([TEST + "DirectUpgradeTest.kt"]).suites)
        self.assertIn("music17", ci.affected([TEST + "PlayerJourneyTest.kt"]).suites)
        self.assertEqual(ci.affected([TEST + "FailureFrame.kt"]).suites, ci.FULL)

    def test_full_suites_supersede_only_covered_focus_groups(self):
        with patch.object(sys, "argv", ["test-plan.py"]):
            registry = runpy.run_path(str(ci.SCRIPTS / "test-plan.py"))
        self.assertEqual(set(registry["focus"]), set(ci.FOCUS))
        self.assertEqual(registry["full_suites"], set(ci.FULL))
        for focus, suites in ci.COVERS.items():
            methods = set().union(*(registry["selected"](group) for name in suites
                                    for group in registry["suites"][name]))
            self.assertLessEqual(registry["selected"](focus), methods)
        self.assertNotIn("focus_music", ci.affected([MUSIC, TEST+"PlayerJourneyTest.kt"]).suites)

    def test_unknown_or_sensitive(self):
        for path in [APP+"sync/SyncWire.kt", APP+"data/LocalArchive.kt",
                     APP+"ui/NeteaseAuthorization.kt", "app/src/main/AndroidManifest.xml",
                     "app/src/release/java/site/litzs/pulse/data/PlaybackTransport.kt",
                     "gradle.properties", ".github/workflows/verify.yml", "unknown"]:
            with self.subTest(path=path):
                self.assertEqual(ci.affected([MUSIC, path]).suites, ci.FULL)
        with self.assertRaises(ValueError):
            ci.Plan("invalid", "debug", ("upgrade",))
        with self.assertRaises(ValueError):
            ci.Plan("invalid", "release", ())

    def test_manual(self):
        for mode in ci.FOCUS:
            plan = ci.decide("workflow_dispatch", "", SHA, "", TREE, mode)
            self.assertEqual((plan.build, plan.suites), ("debug", (mode,)))
        self.assertEqual(ci.decide("workflow_dispatch", "", SHA, "", TREE, "focus_all").suites, ci.FOCUS)
        self.assertEqual(ci.decide("workflow_dispatch", "", SHA, "", TREE).suites, ci.FULL)
        with self.assertRaises(ValueError):
            ci.decide("workflow_dispatch", "", SHA, "", TREE, "skip")

    def test_committed_diff_ignores_worktree_but_includes_both_sides_of_rename(self):
        with tempfile.TemporaryDirectory() as temp:
            old = os.getcwd()
            try:
                os.chdir(temp)
                ci.git("init", "-q")
                ci.git("config", "user.email", "test@example.invalid")
                ci.git("config", "user.name", "CI")
                Path("secret.kt").write_text("example", encoding="utf-8")
                ci.git("add", "secret.kt")
                ci.git("commit", "-qm", "base")
                ci.git("mv", "secret.kt", "README.md")
                ci.git("commit", "-qm", "move")
                Path("extra.kt").touch()
                base, head = ci.git("rev-parse", "HEAD^", "HEAD").decode().split()
                self.assertEqual(ci.changed(base, head), {"secret.kt", "README.md"})
                with self.assertRaises(subprocess.CalledProcessError):
                    ci.changed(head, base)
                with self.assertRaises(ValueError):
                    ci.changed("", head)
            finally:
                os.chdir(old)


def gradle(name, code):
    return (f'versionName = if (migrationFile == null) "{name}" else "4.1"\n'
            f'versionCode = if (migrationFile == null) {code} else 18\n')


class Releases(unittest.TestCase):
    def setUp(self):
        self.old = gradle("5.4.0", 55)
        self.new = gradle("5.4.1", 56)
        self.entry = '    "5.4.1":  (56, "5.4.0", "' + ci.STABLE["5.4.1"][2] + '"),\n'
        self.direct = {ci.GRADLE, ci.HISTORY, "docs/releases/5.4.1.md", ".github/scripts/test_release_history.py"}
        self.previous_changes = {MUSIC, "tools/devcheck/ci.py", ".github/workflows/verify.yml"}
        self.files = {
            (BASE, ci.GRADLE): self.old, (PREV, ci.GRADLE): self.old, (SHA, ci.GRADLE): self.new,
            (BASE, ci.HISTORY): "}\n", (PREV, ci.HISTORY): "}\n", (SHA, ci.HISTORY): self.entry + "}\n",
        }
        self.mock("blob", side_effect=lambda oid, path: self.files[oid, path])
        self.mock("changed", side_effect=lambda base, _: self.direct.copy() |
                  (self.previous_changes if base == PREV else set()))
        self.mock("git")
        self.tag = self.mock("tag", return_value=PREV)
        self.run_id = self.mock("verified_run", return_value=10001)

    def mock(self, key, **kwargs):
        obj = patch.object(ci, key, **kwargs)
        self.addCleanup(obj.stop)
        return obj.start()

    def decide(self, event):
        return ci.decide(event, "owner/repo", SHA, BASE, TREE)

    def test_only_registration_uses_preflight_then_builds_from_main(self):
        self.assertEqual(self.decide("pull_request").jobs, [])
        self.direct.add("app/src/test/java/site/litzs/pulse/ReleaseVersionTest.kt")
        self.assertEqual(self.decide("pull_request").build, "jvm")
        plan = self.decide("push")
        self.assertEqual(plan.build, "release")
        self.assertEqual(set(plan.suites), {"startup", "upgrade", "focus_music"})
        self.assertEqual(plan.jobs, ["gateway", "playback", "build", "emulator"])
        self.run_id.assert_not_called()

    def test_registration_does_not_hide_changes(self):
        self.direct.add(READER)
        self.assertEqual(self.decide("pull_request").suites, ("focus_reader",))
        self.assertIn("focus_reader", self.decide("push").suites)
        self.direct.add(".github/workflows/verify.yml")
        self.assertEqual(self.decide("push").suites, ci.FULL)
        for path in (ci.GRADLE, ci.HISTORY):
            self.files[SHA, path] += "\nextra_code()\n"
            self.assertEqual(self.decide("pull_request").suites, ci.FULL)
            self.files[SHA, path] = self.files[SHA, path].removesuffix("\nextra_code()\n")

    def test_risky_previous_change_and_new_series(self):
        self.previous_changes.add(APP+"sync/SyncWire.kt")
        self.assertEqual(self.decide("push").suites, ci.FULL)
        self.previous_changes.clear()
        self.files[SHA, ci.GRADLE] = gradle("5.4.0", 55)
        self.files[BASE, ci.GRADLE] = gradle("5.3.14", 54)
        self.assertEqual(self.decide("push").suites, ci.FULL)
        self.run_id.assert_not_called()

    def test_fix_after_registration_still_builds_release(self):
        self.files[BASE, ci.GRADLE] = self.new
        self.direct = {READER}
        self.tag.side_effect = [subprocess.CalledProcessError(1, "git"), PREV]
        plan = self.decide("push")
        self.assertEqual(plan.build, "release")
        self.assertIn("upgrade", plan.suites)
        self.run_id.assert_not_called()

    def test_ordinary_merge_reuses_or_recalculates(self):
        self.files[BASE, ci.GRADLE] = self.new
        self.direct = {MUSIC}
        self.assertEqual(self.decide("pull_request").suites, ("focus_music",))
        self.run_id.assert_not_called()
        plan = self.decide("push")
        self.assertEqual((plan.reused, plan.jobs), (10001, []))
        self.run_id.assert_called_once_with("owner/repo", SHA, BASE, TREE)
        self.run_id.return_value = None
        self.assertEqual(self.decide("push").suites, ("focus_music",))
        self.tag.side_effect = subprocess.CalledProcessError(1, "git")
        self.assertEqual(self.decide("push").suites, ci.FULL)


if __name__ == "__main__":
    unittest.main()
