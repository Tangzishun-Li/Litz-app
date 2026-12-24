#!/usr/bin/env python3
"""Synthetic tests for tools/devcheck/route.py (stdlib unittest only)."""

from __future__ import annotations

import importlib.util
import json
import os
import shutil
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

ROUTE_PATH = Path(__file__).resolve().with_name("route.py")


def _load_route():
    spec = importlib.util.spec_from_file_location("devcheck_route_under_test", ROUTE_PATH)
    module = importlib.util.module_from_spec(spec)
    sys.modules[spec.name] = module
    spec.loader.exec_module(module)
    return module


route = _load_route()


class GitSandbox:
    """Disposable local Git repository with isolated config; no user data."""

    def __init__(self) -> None:
        self.tmp = tempfile.TemporaryDirectory(prefix="litz-devcheck-")
        self.root = Path(self.tmp.name) / "repo"
        self.home = Path(self.tmp.name) / "home"
        self.root.mkdir()
        self.home.mkdir()
        empty_global = self.home / "gitconfig"
        empty_global.write_text("", encoding="utf-8")
        self.env = os.environ.copy()
        self.env.update(
            {
                "HOME": str(self.home),
                "USERPROFILE": str(self.home),
                "GIT_CONFIG_NOSYSTEM": "1",
                "GIT_CONFIG_GLOBAL": str(empty_global),
                "GIT_TERMINAL_PROMPT": "0",
            }
        )
        self.git("init")
        self.git("config", "user.name", "Synthetic Devcheck")
        self.git("config", "user.email", "devcheck@example.invalid")
        self.git("config", "commit.gpgsign", "false")
        self.git("config", "core.autocrlf", "false")

    def __enter__(self) -> "GitSandbox":
        return self

    def __exit__(self, exc_type, exc, tb) -> None:
        self.tmp.cleanup()

    def git(self, *args: str, check: bool = True) -> str:
        proc = subprocess.run(
            ["git", *args],
            cwd=str(self.root),
            env=self.env,
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
            text=True,
            encoding="utf-8",
            errors="replace",
        )
        if check and proc.returncode != 0:
            raise AssertionError(
                f"git {' '.join(args)} failed ({proc.returncode}): {proc.stderr}"
            )
        return proc.stdout

    def write(self, rel: str, content: str) -> Path:
        path = self.root / rel
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_bytes(content.encode("utf-8"))
        return path

    def delete(self, rel: str) -> None:
        (self.root / rel).unlink()

    def commit_base(self, files: dict[str, str]) -> str:
        for rel, content in files.items():
            self.write(rel, content)
        self.git("add", "-A")
        self.git("commit", "-m", "synthetic base")
        return self.git("rev-parse", "HEAD").strip()

    def run_route(self, base: str | None) -> tuple[subprocess.CompletedProcess, dict]:
        cmd = [sys.executable, "-B", str(ROUTE_PATH)]
        if base is not None:
            cmd.extend(["--base", base])
        proc = subprocess.run(
            cmd,
            cwd=str(self.root),
            env=self.env,
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
            text=True,
            encoding="utf-8",
            errors="replace",
        )
        if proc.returncode != 0:
            raise AssertionError(f"route.py exited {proc.returncode}: {proc.stderr}")
        data = json.loads(proc.stdout)
        assert isinstance(data["full"], bool)
        assert isinstance(data["suites"], list)
        assert isinstance(data["reasons"], list)
        return proc, data


class PureClassificationTests(unittest.TestCase):
    def classify(self, *paths: str):
        return route.classify_changes([route.ChangedPath(p) for p in paths])

    def test_no_changes_is_empty_not_full(self):
        result = route.classify_changes([])
        self.assertFalse(result["full"])
        self.assertEqual([], result["suites"])
        self.assertIn("no changes", result["reasons"][0])

    def test_docs_only_and_mixed_docs(self):
        result = self.classify("docs/testing.md", "README.md")
        self.assertFalse(result["full"])
        self.assertEqual(["docs"], result["suites"])
        self.assertEqual(["docs"], result["areas"])
        self.assertTrue(any("docs-only" in reason for reason in result["reasons"]))

        mixed = self.classify("docs/testing.md", "macos/App/Litz.swift")
        self.assertFalse(mixed["full"])
        self.assertEqual({"docs", "macos"}, set(mixed["suites"]))

    def test_malformed_or_ambiguous_paths_are_full(self):
        bad_paths = [
            " macos/evil.swift",
            " docs/foo.md",
            "docs/foo.md ",
            "macos/evil.swift\t",
            "C:/repo/docs/foo.md",
            "c:\\repo\\docs\\foo.md",
            "\\\\server\\share\\docs\\foo.md",
            "macos\\App\\Litz.swift",
            "/docs/foo.md",
            "docs/foo.md/",
            "docs//foo.md",
            "./docs/foo.md",
            "docs/./foo.md",
            "docs/../macos/evil.swift",
            "docs/\tfoo.md",
            "docs/foo.md\n",
            "docs/\x00foo.md",
            "",
        ]
        for path in bad_paths:
            with self.subTest(path=path):
                result = self.classify(path)
                self.assertTrue(result["full"], path)
                self.assertEqual(list(route.ALL_SUITES), result["suites"])
                self.assertIn("uncertain", result["areas"])
                self.assertTrue(any("uncertain" in r for r in result["reasons"]))

    def test_normal_chinese_filenames_are_supported(self):
        docs = self.classify("docs/中文说明.md", "docs/中文 说明.md")
        self.assertFalse(docs["full"])
        self.assertEqual(["docs"], docs["suites"])
        self.assertTrue(any("中文说明.md" in r for r in docs["reasons"]))

        desktop = self.classify("desktop/src/中文模块.txt")
        self.assertFalse(desktop["full"])
        self.assertEqual(["desktop"], desktop["suites"])

        widget = self.classify(
            "app/src/main/java/site/litzs/pulse/widget/中文小组件.kt"
        )
        self.assertFalse(widget["full"])
        self.assertEqual({"build", "workspace"}, set(widget["suites"]))

    def test_swift_mac_widgets_and_auth(self):
        mac = self.classify("macos/App/Litz.swift")
        self.assertFalse(mac["full"])
        self.assertEqual(["macos"], mac["suites"])
        self.assertIn("swift-mac", mac["areas"])

        widget = self.classify("macos/Widgets/Widgets.swift")
        self.assertFalse(widget["full"])
        self.assertEqual(["macos"], widget["suites"])
        self.assertIn("widgets", widget["areas"])

        auth = self.classify("macos/App/Keychain.swift")
        self.assertTrue(auth["full"])
        self.assertIn("auth", auth["areas"])
        self.assertEqual(list(route.ALL_SUITES), auth["suites"])

    def test_rust_dual_end_and_sync_relay(self):
        desktop = self.classify("desktop/src/pages/music.rs")
        self.assertFalse(desktop["full"])
        self.assertEqual(["desktop"], desktop["suites"])
        self.assertTrue({"rust-dual-end", "music"}.issubset(set(desktop["areas"])))

        feeds = self.classify("desktop/src/pages/feeds/state.rs")
        self.assertFalse(feeds["full"])
        self.assertIn("rss", feeds["areas"])

        relay = self.classify("selfhost/sync/relay.py")
        self.assertFalse(relay["full"])
        self.assertEqual(["gateway", "desktop"], relay["suites"])
        self.assertEqual(["rust-dual-end", "python-service"], relay["areas"])

        tls = self.classify("desktop/src/pages/tools/tls.rs")
        self.assertTrue(tls["full"])
        self.assertIn("auth", tls["areas"])

    def test_python_service_and_fnos(self):
        service = self.classify("selfhost/feeds.py")
        self.assertFalse(service["full"])
        self.assertEqual(["gateway"], service["suites"])
        self.assertEqual(["python-service", "rss"], service["areas"])

        fnos = self.classify("selfhost/fnos/playback_code.py")
        self.assertFalse(fnos["full"])
        self.assertEqual({"gateway", "playback"}, set(fnos["suites"]))
        self.assertTrue({"fnos", "python-service", "music"}.issubset(set(fnos["areas"])))

        music = self.classify("selfhost/music_shelf.py")
        self.assertFalse(music["full"])
        self.assertEqual({"gateway", "playback"}, set(music["suites"]))
        self.assertIn("music", music["areas"])

    def test_android_feature_families(self):
        rss = self.classify("app/src/main/java/site/litzs/pulse/rss/ReaderSchedule.kt")
        self.assertFalse(rss["full"])
        self.assertEqual({"build", "reader", "workspace", "music17"}, set(rss["suites"]))
        self.assertTrue({"rss", "android"}.issubset(set(rss["areas"])))

        music = self.classify("app/src/main/java/site/litzs/pulse/ui/MusicShelf.kt")
        self.assertFalse(music["full"])
        self.assertEqual({"build", "workspace", "music17"}, set(music["suites"]))
        self.assertTrue({"music", "android"}.issubset(set(music["areas"])))

        widget = self.classify("app/src/main/java/site/litzs/pulse/widget/WidgetPlate.kt")
        self.assertFalse(widget["full"])
        self.assertEqual({"build", "workspace"}, set(widget["suites"]))
        self.assertTrue({"widgets", "android"}.issubset(set(widget["areas"])))

        reader = self.classify(
            "app/src/main/java/site/litzs/pulse/reader/ChapterCache.kt",
            "app/src/main/java/io/legado/app/feature/reader/core/layout/ReaderPaginator.kt",
        )
        self.assertFalse(reader["full"])
        self.assertEqual({"build", "reader"}, set(reader["suites"]))

        startup = self.classify("app/src/main/java/site/litzs/pulse/LitzApplication.kt")
        self.assertFalse(startup["full"])
        self.assertEqual({"build", "startup"}, set(startup["suites"]))

        upgrade = self.classify("app/src/main/java/site/litzs/pulse/data/ReleaseDownload.kt")
        self.assertFalse(upgrade["full"])
        self.assertEqual({"build", "upgrade"}, set(upgrade["suites"]))

    def test_android_test_mappings(self):
        rss = self.classify("app/src/androidTest/java/site/litzs/pulse/RssWorkflowTest.kt")
        self.assertFalse(rss["full"])
        self.assertEqual({"build", "reader", "workspace", "music17"}, set(rss["suites"]))

        music = self.classify("app/src/androidTest/java/site/litzs/pulse/MusicShelfUiTest.kt")
        self.assertFalse(music["full"])
        self.assertEqual({"build", "workspace", "music17"}, set(music["suites"]))

        widget_jvm = self.classify("app/src/test/java/site/litzs/pulse/WidgetDataCardsTest.kt")
        self.assertFalse(widget_jvm["full"])
        self.assertEqual({"build", "workspace"}, set(widget_jvm["suites"]))
        self.assertIn("widgets", widget_jvm["areas"])

        reader = self.classify("app/src/androidTest/java/site/litzs/pulse/ReadingLibraryTest.kt")
        self.assertFalse(reader["full"])
        self.assertEqual({"build", "reader"}, set(reader["suites"]))

    def test_full_triggers_auth_public_data_workflow_unknown(self):
        paths = [
            ".github/workflows/verify.yml",
            ".github/scripts/android-launch.sh",
            "app/src/main/java/site/litzs/pulse/data/PhoneIdentity.kt",
            "app/src/main/java/site/litzs/pulse/data/LocalSecret.kt",
            "macos/App/Keychain.swift",
            "selfhost/device_access.py",
            "app/src/main/java/site/litzs/pulse/data/Models.kt",
            "app/src/main/java/site/litzs/pulse/data/SettingsRepository.kt",
            "app/src/main/AndroidManifest.xml",
            "app/src/main/res/values/strings.xml",
            "build.gradle.kts",
            "gradle/libs.versions.toml",
            "LICENSE",
            "misc/unclassified.txt",
            "app/src/main/java/site/litzs/pulse/unknown/Thing.kt",
        ]
        for path in paths:
            with self.subTest(path=path):
                result = self.classify(path)
                self.assertTrue(result["full"], path)
                self.assertEqual(list(route.ALL_SUITES), result["suites"])
                self.assertTrue(result["reasons"])
                self.assertTrue(any(reason.startswith("full/") for reason in result["reasons"]))

    def test_rename_old_new_and_deletion_are_both_classified(self):
        renamed = route.classify_changes(
            [
                route.ChangedPath("macos/App/Old.swift", "renamed-from"),
                route.ChangedPath(
                    "app/src/main/java/site/litzs/pulse/ui/MusicMoved.kt",
                    "renamed-to",
                ),
            ]
        )
        self.assertFalse(renamed["full"])
        self.assertTrue({"macos", "workspace", "music17", "build"}.issubset(set(renamed["suites"])))
        self.assertTrue(any("renamed-from" in r for r in renamed["reasons"]))
        self.assertTrue(any("renamed-to" in r for r in renamed["reasons"]))

        deleted = self.classify("desktop/src/removed.rs")
        self.assertFalse(deleted["full"])
        self.assertEqual(["desktop"], deleted["suites"])

        auth_renamed_to_docs = route.classify_changes(
            [
                route.ChangedPath("macos/App/Keychain.swift", "renamed-from"),
                route.ChangedPath("docs/notes.md", "renamed-to"),
            ]
        )
        self.assertTrue(auth_renamed_to_docs["full"])
        self.assertEqual(list(route.ALL_SUITES), auth_renamed_to_docs["suites"])


class GitCliTests(unittest.TestCase):
    def test_chinese_untracked_filename_supported(self):
        with GitSandbox() as repo:
            base = repo.commit_base({"docs/a.md": "base docs\n"})
            repo.write("docs/中文说明.md", "合成中文文档\n")
            _, result = repo.run_route(base)
            self.assertFalse(result["full"])
            self.assertEqual(["docs"], result["suites"])
            reasons = "\n".join(result["reasons"])
            self.assertIn("docs/中文说明.md", reasons)

    def test_uncommitted_staged_untracked_and_ignored(self):
        with GitSandbox() as repo:
            base = repo.commit_base(
                {
                    ".gitignore": "ignored/\n",
                    "docs/a.md": "base docs\n",
                }
            )
            repo.write("docs/a.md", "unstaged docs edit\n")
            repo.write("docs/staged.md", "staged docs\n")
            repo.git("add", "docs/staged.md")
            repo.write("macos/App/New.swift", "synthetic swift\n")
            repo.write("desktop/src/pages/music.rs", "synthetic rust\n")
            repo.write("ignored/unknown.py", "ignored unknown\n")

            _, result = repo.run_route(base)
            self.assertFalse(result["full"])
            self.assertEqual({"docs", "macos", "desktop"}, set(result["suites"]))
            reasons = "\n".join(result["reasons"])
            self.assertIn("docs/a.md", reasons)
            self.assertIn("docs/staged.md", reasons)
            self.assertIn("macos/App/New.swift", reasons)
            self.assertIn("desktop/src/pages/music.rs", reasons)
            self.assertNotIn("ignored/unknown.py", reasons)

    def test_full_diff_includes_commits_after_base_and_uncommitted(self):
        with GitSandbox() as repo:
            base = repo.commit_base({"docs/a.md": "base\n"})
            repo.write(
                "app/src/main/java/site/litzs/pulse/ui/MusicShelf.kt",
                "synthetic music\n",
            )
            repo.git("add", "-A")
            repo.git("commit", "-m", "committed music change")
            repo.write("docs/b.md", "untracked docs\n")

            _, result = repo.run_route(base)
            self.assertFalse(result["full"])
            self.assertTrue({"docs", "build", "workspace", "music17"}.issubset(set(result["suites"])))
            reasons = "\n".join(result["reasons"])
            self.assertIn("MusicShelf.kt", reasons)
            self.assertIn("docs/b.md", reasons)

    def test_rename_reports_old_and_new_paths(self):
        content = "".join(
            f"// synthetic line {i} 0123456789 abcdefghijklmnopqrstuvwxyz\n"
            for i in range(20)
        )
        with GitSandbox() as repo:
            base = repo.commit_base({"macos/App/Move.swift": content})
            dest = "app/src/main/java/site/litzs/pulse/ui/MusicMoved.kt"
            (repo.root / dest).parent.mkdir(parents=True, exist_ok=True)
            repo.git("mv", "macos/App/Move.swift", dest)

            _, result = repo.run_route(base)
            self.assertFalse(result["full"])
            self.assertTrue({"macos", "build", "workspace", "music17"}.issubset(set(result["suites"])))
            reasons = "\n".join(result["reasons"])
            self.assertIn("macos/App/Move.swift", reasons)
            self.assertIn("renamed-from", reasons)
            self.assertIn(dest, reasons)
            self.assertIn("renamed-to", reasons)

    def test_rename_from_auth_path_forces_full(self):
        with GitSandbox() as repo:
            base = repo.commit_base({"macos/App/Keychain.swift": "synthetic keychain\n"})
            (repo.root / "docs").mkdir(exist_ok=True)
            repo.git("mv", "macos/App/Keychain.swift", "docs/notes.md")
            _, result = repo.run_route(base)
            self.assertTrue(result["full"])
            self.assertEqual(list(route.ALL_SUITES), result["suites"])
            self.assertTrue(any("Keychain.swift" in r for r in result["reasons"]))

    def test_unstaged_move_reports_deleted_and_untracked(self):
        with GitSandbox() as repo:
            base = repo.commit_base({"macos/App/Old.swift": "synthetic swift move\n"})
            dest = "desktop/src/pages/music.rs"
            (repo.root / dest).parent.mkdir(parents=True, exist_ok=True)
            os.replace(repo.root / "macos/App/Old.swift", repo.root / dest)
            _, result = repo.run_route(base)
            self.assertFalse(result["full"])
            self.assertTrue({"macos", "desktop"}.issubset(set(result["suites"])))
            reasons = "\n".join(result["reasons"])
            self.assertIn("macos/App/Old.swift", reasons)
            self.assertIn("desktop/src/pages/music.rs", reasons)
            self.assertIn("deleted", reasons)
            self.assertIn("untracked", reasons)

    def test_deletions_and_auth_deletion(self):
        with GitSandbox() as repo:
            base = repo.commit_base(
                {
                    "desktop/src/old.rs": "synthetic rust\n",
                    "docs/remove.md": "synthetic doc\n",
                    "app/src/main/java/site/litzs/pulse/data/PhoneIdentity.kt": "identity\n",
                }
            )
            repo.delete("desktop/src/old.rs")
            repo.delete("docs/remove.md")
            _, result = repo.run_route(base)
            self.assertFalse(result["full"])
            self.assertEqual({"docs", "desktop"}, set(result["suites"]))
            reasons = "\n".join(result["reasons"])
            self.assertIn("deleted: desktop/src/old.rs", reasons)
            self.assertIn("deleted: docs/remove.md", reasons)

            repo.delete("app/src/main/java/site/litzs/pulse/data/PhoneIdentity.kt")
            _, auth_result = repo.run_route(base)
            self.assertTrue(auth_result["full"])
            self.assertEqual(list(route.ALL_SUITES), auth_result["suites"])
            self.assertTrue(any("auth" in r for r in auth_result["reasons"]))

    def test_untracked_workflow_forces_full(self):
        with GitSandbox() as repo:
            base = repo.commit_base({"docs/a.md": "base\n"})
            repo.write(".github/workflows/new.yml", "name: synthetic\n")
            _, result = repo.run_route(base)
            self.assertTrue(result["full"])
            self.assertEqual(list(route.ALL_SUITES), result["suites"])
            self.assertTrue(any("workflow" in r for r in result["reasons"]))

    def test_missing_invalid_base_no_changes_and_non_repo(self):
        with GitSandbox() as repo:
            base = repo.commit_base({"docs/a.md": "base\n"})
            _, clean = repo.run_route(base)
            self.assertFalse(clean["full"])
            self.assertEqual([], clean["suites"])
            self.assertIn("no changes", clean["reasons"][0])

            _, invalid = repo.run_route("0" * 40)
            self.assertTrue(invalid["full"])
            self.assertEqual(list(route.ALL_SUITES), invalid["suites"])
            self.assertTrue(any("uncertain" in r for r in invalid["reasons"]))

            _, missing = repo.run_route(None)
            self.assertTrue(missing["full"])
            self.assertEqual(list(route.ALL_SUITES), missing["suites"])

        with tempfile.TemporaryDirectory(prefix="litz-devcheck-nonrepo-") as tmp:
            proc = subprocess.run(
                [sys.executable, "-B", str(ROUTE_PATH), "--base", "HEAD"],
                cwd=tmp,
                stdout=subprocess.PIPE,
                stderr=subprocess.PIPE,
                text=True,
                encoding="utf-8",
                errors="replace",
            )
            self.assertEqual(0, proc.returncode, proc.stderr)
            data = json.loads(proc.stdout)
            self.assertTrue(data["full"])
            self.assertEqual(list(route.ALL_SUITES), data["suites"])
            self.assertTrue(any("uncertain" in r for r in data["reasons"]))


if __name__ == "__main__":
    unittest.main()
