#!/usr/bin/env python3
"""Tests for tools/devcheck/kotlin_check.py (stdlib only, offline)."""

from __future__ import annotations

import os
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path


ROOT = Path(__file__).resolve().parents[2]
SCRIPT = ROOT / "tools" / "devcheck" / "kotlin_check.py"


def isolated_env() -> dict[str, str]:
    env = os.environ.copy()
    env["GIT_CONFIG_GLOBAL"] = os.devnull
    env["GIT_CONFIG_NOSYSTEM"] = "1"
    env.pop("GIT_DIR", None)
    env.pop("GIT_WORK_TREE", None)
    return env


class TempRepo:
    def __init__(self) -> None:
        self._tmp = tempfile.TemporaryDirectory(prefix="kotlin-check-test-")
        self.root = Path(self._tmp.name)

    def cleanup(self) -> None:
        self._tmp.cleanup()

    def git(self, *args: str, check: bool = True) -> subprocess.CompletedProcess[bytes]:
        proc = subprocess.run(
            ["git", *args],
            cwd=str(self.root),
            env=isolated_env(),
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
            check=False,
        )
        if check and proc.returncode != 0:
            raise AssertionError(
                f"git {' '.join(args)} failed: {proc.stderr.decode('utf-8', 'replace')}"
            )
        return proc

    def init(self) -> None:
        self.git("init", "-q")
        self.git("config", "user.name", "Synthetic Test")
        self.git("config", "user.email", "synthetic@example.invalid")
        self.git("config", "commit.gpgsign", "false")

    def write(self, rel: str, content: str | bytes) -> None:
        path = self.root / rel
        path.parent.mkdir(parents=True, exist_ok=True)
        if isinstance(content, bytes):
            path.write_bytes(content)
        else:
            path.write_text(content, encoding="utf-8", newline="\n")

    def commit(self, message: str = "base") -> str:
        self.git("add", "-A")
        self.git("commit", "-q", "-m", message)
        return self.git("rev-parse", "HEAD").stdout.decode().strip()


def run_check(root: Path, base: str) -> tuple[int, str, str]:
    proc = subprocess.run(
        [sys.executable, "-B", str(SCRIPT), "--base", base, "--root", str(root)],
        cwd=str(root),
        env=isolated_env(),
        stdout=subprocess.PIPE,
        stderr=subprocess.PIPE,
        text=True,
        encoding="utf-8",
        errors="replace",
        check=False,
    )
    return proc.returncode, proc.stdout, proc.stderr


def actual_show(commit: str, rel: str) -> str | None:
    proc = subprocess.run(
        ["git", "show", f"{commit}:{rel}"],
        cwd=str(ROOT),
        env=isolated_env(),
        stdout=subprocess.PIPE,
        stderr=subprocess.PIPE,
        check=False,
    )
    if proc.returncode != 0:
        return None
    return proc.stdout.decode("utf-8-sig")


def actual_commit_exists(commit: str) -> bool:
    proc = subprocess.run(
        ["git", "cat-file", "-e", f"{commit}^{{commit}}"],
        cwd=str(ROOT),
        env=isolated_env(),
        stdout=subprocess.DEVNULL,
        stderr=subprocess.DEVNULL,
        check=False,
    )
    return proc.returncode == 0


class KotlinCheckTests(unittest.TestCase):
    def make_repo(self) -> TempRepo:
        repo = TempRepo()
        self.addCleanup(repo.cleanup)
        repo.init()
        return repo

    def test_new_wildcard_ambiguity_blocks_with_definite_evidence(self) -> None:
        repo = self.make_repo()
        repo.write(
            "src/rss/Model.kt",
            "package p.rss\ninternal data class SourceRule(val priority: Int = 0)\n",
        )
        repo.write(
            "src/widget/Model.kt",
            "package p.widget\ninternal data class SourceRule(val id: Long)\n",
        )
        repo.write(
            "src/Test.kt",
            "package p\nimport p.rss.*\nimport p.widget.*\n"
            "fun existing() = p.rss.SourceRule()\n",
        )
        base = repo.commit()
        # Uncommitted working-tree edit is enough; the tool must include it.
        repo.write(
            "src/Test.kt",
            "package p\nimport p.rss.*\nimport p.widget.*\n"
            "fun existing() = p.rss.SourceRule()\n"
            "fun changed() = SourceRule(0)\n",
        )
        code, out, err = run_check(repo.root, base)
        self.assertEqual(1, code, out + err)
        self.assertIn("[BLOCK] SourceRule", out)
        self.assertIn("p.rss.SourceRule", out)
        self.assertIn("p.widget.SourceRule", out)
        self.assertIn("import p.rss.*", out)
        self.assertIn("import p.widget.*", out)
        self.assertIn("line 5", out)
        self.assertIn("不是 Kotlin/Gradle 编译器", out)

    def test_untracked_file_with_conflict_blocks(self) -> None:
        repo = self.make_repo()
        repo.write("a/One.kt", "package a\nclass Clash\n")
        repo.write("b/Two.kt", "package b\nclass Clash\n")
        base = repo.commit()
        repo.write(
            "new/NewTest.kt",
            "package n\nimport a.*\nimport b.*\nval x = Clash()\n",
        )
        code, out, err = run_check(repo.root, base)
        self.assertEqual(1, code, out + err)
        self.assertIn("未跟踪 Kotlin", out)
        self.assertIn("[BLOCK] Clash", out)
        self.assertIn("new/NewTest.kt", out)

    def test_unchanged_caller_affected_by_new_type_declaration_blocks(self) -> None:
        repo = self.make_repo()
        repo.write("a/Model.kt", "package a\nclass Item\n")
        repo.write("b/Model.kt", "package b\nclass Other\n")
        repo.write(
            "Caller.kt",
            "package app\nimport a.*\nimport b.*\nval item = Item()\n",
        )
        base = repo.commit()
        repo.write("b/Model.kt", "package b\nclass Other\nclass Item\n")
        code, out, err = run_check(repo.root, base)
        self.assertEqual(1, code, out + err)
        self.assertIn("[BLOCK] Item @ Caller.kt", out)
        self.assertIn("未修改调用方受影响", out)

    def test_qualified_explicit_and_same_package_are_not_ambiguities(self) -> None:
        repo = self.make_repo()
        repo.write("rss/Model.kt", "package p.rss\nclass SourceRule\n")
        repo.write("widget/Model.kt", "package p.widget\nclass SourceRule\n")
        repo.write(
            "Qualified.kt",
            "package p\nimport p.rss.*\nimport p.widget.*\n"
            "val x = p.rss.SourceRule()\n",
        )
        repo.write(
            "Explicit.kt",
            "package p\nimport p.rss.*\nimport p.widget.*\n"
            "import p.widget.SourceRule\nval x = SourceRule()\n",
        )
        repo.write(
            "SamePkg.kt",
            "package p.rss\nimport p.widget.*\nval x = SourceRule()\n",
        )
        repo.write(
            "Alias.kt",
            "package p\nimport p.rss.*\nimport p.widget.*\n"
            "import p.rss.SourceRule as R\nval x = R()\n",
        )
        repo.write(
            "Nested.kt",
            "package p\nimport p.rss.*\nimport p.widget.*\n"
            "class Holder {\n    class SourceRule\n    fun x() = SourceRule()\n}\n",
        )
        base = repo.commit()
        repo.write(
            "Strings.kt",
            'package p\nimport p.rss.*\nimport p.widget.*\n'
            '// SourceRule()\nval s = "SourceRule()"\nval raw = """SourceRule()"""\n',
        )
        code, out, err = run_check(repo.root, base)
        self.assertEqual(0, code, out + err)
        self.assertIn("新增同名类型通配导入歧义: 未发现", out)
        self.assertNotIn("[BLOCK]", out)

    def test_preexisting_ambiguity_is_not_blocked_as_new(self) -> None:
        repo = self.make_repo()
        repo.write("a/Model.kt", "package a\nclass Clash\n")
        repo.write("b/Model.kt", "package b\nclass Clash\n")
        repo.write(
            "Old.kt",
            "package p\nimport a.*\nimport b.*\nval old = Clash()\n",
        )
        base = repo.commit()
        repo.write("Other.kt", "package p\nfun unrelated() = 1\n")
        code, out, err = run_check(repo.root, base)
        self.assertEqual(0, code, out + err)
        self.assertNotIn("[BLOCK]", out)
        self.assertIn("基线已存在同名通配歧义", out)

    def test_review_hints_for_visibility_parameters_and_callers_do_not_block(self) -> None:
        repo = self.make_repo()
        repo.write(
            "Lib.kt",
            "package p\n"
            "internal class InternalThing\n"
            "internal fun helper(name: String) = name\n"
            "fun other(value: Int) = value\n",
        )
        repo.write(
            "Caller.kt",
            "package p\n"
            "fun caller() = helper(\"x\")\n"
            "fun callerOther() = other(1)\n",
        )
        base = repo.commit()
        repo.write(
            "Lib.kt",
            "package p\n"
            "internal class InternalThing\n"
            "fun publicApi(): InternalThing = InternalThing()\n"
            "public fun helper(name: String, exclaim: Boolean = false) = name\n"
            "fun other(value: Int) = value\n",
        )
        repo.write(
            "Caller.kt",
            "package p\n"
            "fun caller() = helper(\"x\")\n"
            "fun callerOther() = other(2)\n",
        )
        code, out, err = run_check(repo.root, base)
        self.assertEqual(0, code, out + err)
        self.assertIn("[REVIEW:可见性]", out)
        self.assertIn("InternalThing", out)
        self.assertIn("可见性变化", out)
        self.assertIn("[REVIEW:方法参数]", out)
        self.assertIn("helper", out)
        self.assertIn("调用方", out)
        self.assertIn("[REVIEW:调用方]", out)
        self.assertIn("other", out)
        self.assertNotIn("[BLOCK]", out)

    def test_local_source_rule_snapshot_matches_0f31d67_and_current_fix(self) -> None:
        """Recreate the exact 0f31d67 failure shape and its current qualified fix."""
        repo = self.make_repo()
        paths = [
            "app/src/main/java/site/litzs/pulse/rss/ReadYouModel.kt",
            "app/src/main/java/site/litzs/pulse/widget/SourceSchedule.kt",
            "app/src/androidTest/java/site/litzs/pulse/RssWorkflowTest.kt",
        ]
        actual_parent = "0f31d67^"
        actual_bug = "0f31d67"
        actual_fix = "20e01f8"
        use_actual = (
            actual_commit_exists(actual_parent)
            and actual_commit_exists(actual_bug)
            and actual_commit_exists(actual_fix)
            and all(actual_show(actual_parent, p) is not None for p in paths)
            and all(actual_show(actual_bug, p) is not None for p in paths)
            and actual_show(actual_fix, paths[-1]) is not None
        )
        if use_actual:
            for rel in paths:
                repo.write(rel, actual_show(actual_parent, rel) or "")
            base = repo.commit("parent of 0f31d67")
            for rel in paths:
                repo.write(rel, actual_show(actual_bug, rel) or "")
            bad_code, bad_out, bad_err = run_check(repo.root, base)
            self.assertEqual(1, bad_code, bad_out + bad_err)
            self.assertIn("[BLOCK] SourceRule", bad_out)
            self.assertIn("site.litzs.pulse.rss.SourceRule", bad_out)
            self.assertIn("site.litzs.pulse.widget.SourceRule", bad_out)
            self.assertIn("6847", bad_out)
            repo.write(paths[-1], actual_show(actual_fix, paths[-1]) or "")
            good_code, good_out, good_err = run_check(repo.root, base)
            self.assertEqual(0, good_code, good_out + good_err)
            self.assertIn("新增同名类型通配导入歧义: 未发现", good_out)
            self.assertNotIn("[BLOCK]", good_out)
            return

        # Portable fallback when Git history is unavailable: same SourceRule
        # declarations, wildcard imports, unqualified bug line and qualified fix.
        repo.write(
            "src/rss/ReadYouModel.kt",
            "package site.litzs.pulse.rss\n"
            "enum class ReaderPriority { Quiet }\n"
            "data class SourceRule(val priority: ReaderPriority)\n",
        )
        repo.write(
            "src/widget/SourceSchedule.kt",
            "package site.litzs.pulse.widget\n"
            "data class SourceRule(val id: Long)\n",
        )
        repo.write(
            "src/RssWorkflowTest.kt",
            "package site.litzs.pulse\n"
            "import site.litzs.pulse.rss.*\n"
            "import site.litzs.pulse.widget.*\n"
            "fun test() { reader.saveRule(81L, Kind.Video, site.litzs.pulse.rss.SourceRule(ReaderPriority.Quiet)) }\n",
        )
        base = repo.commit("parent snapshot")
        repo.write(
            "src/RssWorkflowTest.kt",
            "package site.litzs.pulse\n"
            "import site.litzs.pulse.rss.*\n"
            "import site.litzs.pulse.widget.*\n"
            "fun test() { reader.saveRule(81L, Kind.Video, SourceRule(ReaderPriority.Quiet)) }\n",
        )
        bad_code, bad_out, bad_err = run_check(repo.root, base)
        self.assertEqual(1, bad_code, bad_out + bad_err)
        self.assertIn("[BLOCK] SourceRule", bad_out)
        self.assertIn("site.litzs.pulse.rss.SourceRule", bad_out)
        self.assertIn("site.litzs.pulse.widget.SourceRule", bad_out)
        repo.write(
            "src/RssWorkflowTest.kt",
            "package site.litzs.pulse\n"
            "import site.litzs.pulse.rss.*\n"
            "import site.litzs.pulse.widget.*\n"
            "fun test() { reader.saveRule(81L, Kind.Video, site.litzs.pulse.rss.SourceRule(ReaderPriority.Quiet)) }\n",
        )
        good_code, good_out, good_err = run_check(repo.root, base)
        self.assertEqual(0, good_code, good_out + good_err)
        self.assertIn("新增同名类型通配导入歧义: 未发现", good_out)
        self.assertNotIn("[BLOCK]", good_out)

    def test_real_repo_current_fix_against_0f31d67_is_clean(self) -> None:
        """The current checked-out fix must not be reported against the old failing commit."""
        if not actual_commit_exists("0f31d67"):
            # Shallow/archive copies may lack old history; the snapshot test
            # above still exercises the exact failure shape and qualified fix.
            current = (
                ROOT
                / "app/src/androidTest/java/site/litzs/pulse/RssWorkflowTest.kt"
            ).read_text(encoding="utf-8")
            self.assertIn(
                "site.litzs.pulse.rss.SourceRule(ReaderPriority.Quiet)",
                current,
            )
            return
        code, out, err = run_check(ROOT, "0f31d67")
        self.assertEqual(0, code, out + err)
        self.assertNotIn("[BLOCK]", out)
        self.assertIn("新增同名类型通配导入歧义: 未发现", out)

    def test_invalid_inputs_and_bad_utf8_are_explicit_exit_2(self) -> None:
        repo = self.make_repo()
        repo.write("Good.kt", "package p\nclass Good\n")
        base = repo.commit()

        code, out, err = run_check(repo.root, "does-not-exist")
        self.assertEqual(2, code, out + err)
        self.assertIn("输入错误", out)
        self.assertIn("ERROR", out)

        non_git = tempfile.TemporaryDirectory(prefix="kotlin-check-nogit-")
        self.addCleanup(non_git.cleanup)
        code, out, err = run_check(Path(non_git.name), base)
        self.assertEqual(2, code, out + err)
        self.assertIn("不是可用的 Git 工作树", out)

        repo.write("Broken.kt", b"\xff\xfe\x00not utf8\x80")
        code, out, err = run_check(repo.root, base)
        self.assertEqual(2, code, out + err)
        self.assertIn("UTF-8", out)
        self.assertIn("扫描错误", out)
        self.assertEqual("", err)

    def test_empty_kotlin_tree_is_explicit_error(self) -> None:
        repo = self.make_repo()
        repo.write("README.md", "no kotlin here\n")
        base = repo.commit()
        code, out, err = run_check(repo.root, base)
        self.assertEqual(2, code, out + err)
        self.assertIn("未找到当前可检查的 Kotlin", out)


if __name__ == "__main__":
    unittest.main()
