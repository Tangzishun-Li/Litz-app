"""Exercise the desktop planner with synthetic PR blobs, without building Rust."""
import os
from pathlib import Path
import subprocess
import unittest
from unittest.mock import patch

import desktop_plan as desktop

VIEW = "desktop/src/pages/music/playlist_ui.rs"
EDIT = ('ui.label("a");', 'ui.label("b");')


def registration(new="5.4.2-preview.1"):
    package = 'name = "litz-desktop"\nversion = "{}"\n'
    manifest = '[package]\n' + package + '[dependencies]\negui = "0.31"\n'
    lock = 'version = 4\n[[package]]\n' + package + '[[package]]\nname = "egui"\nversion = "0.31.1"\n'
    return {path: (text.format("5.4.1-preview.1"), text.format(new))
            for path, text in ((desktop.MANIFEST, manifest), (desktop.LOCK, lock))}


def scope(files, branch="feature/layout", lines=12):
    def git(cmd, *args):
        if cmd == "merge-base":
            return "common\n"
        if cmd == "cat-file":
            return args[-1]  # The test uses blob contents directly as IDs.
        if cmd == "diff" and args[0] == "--numstat":
            return f"{lines}\t0\t{VIEW}\n"
        raise AssertionError((cmd, args))

    with patch.dict(os.environ, BASE_SHA="base", GITHUB_HEAD_REF=branch), \
            patch.object(desktop, "changes", return_value=files), patch.object(desktop, "git", git):
        return desktop.pull_request_scope()[0]


class DesktopPlanTest(unittest.TestCase):
    def test_documentation_and_files_shipped_with_the_bundle(self):
        docs = {"desktop/docs/music.md", "desktop/docs/images/player.png", "desktop/README.md",
                "selfhost/sync/README.md", "docs/testing.md", "docs/screens/music.png"}
        self.assertEqual("none", scope(dict.fromkeys(docs)))
        for path in ("desktop/START.md", "selfhost/sync/PROTOCOL.md", "desktop/build.rs",
                     "desktop/tools/package.py", "desktop/licenses/MIT.txt", "docs/brand/Litz.png",
                     "desktop/src/pages/books/pdf/mac.rs", "desktop/src/platform/windows.rs",
                     "selfhost/sync/vault.py", ".github/workflows/desktop.yml"):
            with self.subTest(path=path):
                self.assertEqual("full", scope({path: EDIT}))

    def test_exact_patch_registration_can_skip_repeat_build(self):
        files = registration() | dict.fromkeys(desktop.REGISTRATION) | {"docs/releases/5.4.2.md": None}
        self.assertEqual("none", scope(files, branch="release/5.4.2"))
        self.assertEqual("full", scope(files | {"desktop/src/shell.rs": EDIT}))
        self.assertEqual("full", scope(files | {"app/src/main/java/Pairing.kt": EDIT}))
        self.assertEqual("full", scope(files | {desktop.LOCK: None}))
        self.assertEqual("full", scope({desktop.LOCK: files[desktop.LOCK]}))

    def test_major_minor_preview_rollback_and_lock_mismatch_keep_both(self):
        for version in ("6.4.2-preview.1", "5.5.2-preview.1", "5.4.1-preview.2",
                        "5.4.0-preview.1", "5.4.3-preview.1", "5.4.2"):
            with self.subTest(version=version):
                self.assertEqual("full", scope(registration(version)))
        files = registration()
        files[desktop.LOCK] = registration("5.4.2-preview.2")[desktop.LOCK]
        self.assertEqual("full", scope(files))

    def test_dependencies_or_unknown_metadata_do_not_look_like_a_version_bump(self):
        for path in (desktop.MANIFEST, desktop.LOCK):
            files = registration()
            old, new = files[path]
            for changed in (new.replace("0.31", "0.32"), new + "# Extra field\n", "broken TOML"):
                with self.subTest(path=path, changed=changed):
                    self.assertEqual("full", scope(files | {path: (old, changed)}))

    def test_windows_only_for_bounded_existing_ui_edits(self):
        files = {VIEW: EDIT, "desktop/docs/music.md": None}
        self.assertEqual("windows", scope(files))
        self.assertEqual("full", scope(files, lines=161))
        self.assertEqual("full", scope(dict.fromkeys(sorted(desktop.UI)[:4], EDIT)))
        self.assertEqual("full", scope({VIEW: None}))
        self.assertEqual("full", scope(files | {"desktop/src/pages/music/play.rs": EDIT}))
        for branch in ("integration/all", "candidate/next", "preview/next", "rc/5.5", "release/test"):
            self.assertEqual("full", scope(files, branch))
        for native in ('#[cfg(target_os = "macos")]', "windows::Foundation", "unsafe { call() }",
                       'include_bytes!("new.png")', "std::os::unix", "std::env::consts::OS", "reset_token()"):
            self.assertEqual("full", scope({VIEW: (EDIT[0], native)}))
            self.assertEqual("full", scope({VIEW: (native, EDIT[1])}))

    def test_raw_diff_preserves_deletions_additions_and_modes(self):
        raw = (":100644 000000 a 0 D\0desktop/src/pages/music/play.rs\0"
               ":000000 100644 0 b A\0desktop/docs/example.md\0"
               ":100644 100755 c d M\0desktop/Cargo.toml\0"
               ":100644 100644 e f M\0desktop/Cargo.lock\0")
        with patch.object(desktop, "git", return_value=raw) as git:
            files = desktop.changes("common", "head")
            self.assertIn("--no-renames", git.call_args.args)
        self.assertIsNone(files[desktop.MANIFEST])
        self.assertEqual(("e", "f"), files[desktop.LOCK])
        self.assertEqual("full", scope(files))

    def test_missing_history_defaults_to_both(self):
        with patch.dict(os.environ, BASE_SHA="base", GITHUB_HEAD_REF="feature/ui"), \
                patch.object(desktop, "git", side_effect=subprocess.CalledProcessError(1, "git")):
            self.assertEqual("full", desktop.pull_request_scope()[0])

    def test_shared_fixtures_trigger_native_checks(self):
        workflow = Path(__file__).resolve().parents[2] / ".github/workflows/desktop.yml"
        source = workflow.read_text("utf-8")
        for path in ("selfhost/qa/monitor-sample.fixture", "app/src/androidTest/assets/ops-sample.json",
                     "app/src/androidTest/assets/monitor-sample.json", "app/src/androidTest/assets/release-v1.json"):
            self.assertIn(f"- '{path}'", source)
            self.assertEqual("full", scope({path: EDIT}))


if __name__ == "__main__":
    unittest.main()
