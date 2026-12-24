#!/usr/bin/env python3
"""Offline Kotlin change checker (heuristic, not a compiler).

Detects new, project-source wildcard-import ambiguities for same-named types
relative to a Git base, including uncommitted/untracked Kotlin files and
unchanged callers affected by new declarations. Also prints non-blocking
review hints for suspicious visibility and method parameter/caller changes.

Only Python's standard library is used. This tool deliberately does not claim
to be Kotlin/Gradle compilation and never invokes Gradle, Android tools or the
network.
"""

from __future__ import annotations

import argparse
import difflib
import os
import re
import stat
import subprocess
import sys
from collections import Counter, defaultdict
from dataclasses import dataclass, field
from pathlib import Path
from typing import Iterable, Optional


class InputError(Exception):
    """Bad invocation, invalid base, or unreadable repository state."""


class ScanError(Exception):
    """A Kotlin source file could not be read/decoded during scanning."""


class UnsafeKotlinPath(Exception):
    """A candidate path would escape the repository or traverse a link/junction."""

    def __init__(self, reason: str) -> None:
        super().__init__(reason)
        self.reason = reason


FILE_ATTRIBUTE_REPARSE_POINT = getattr(stat, "FILE_ATTRIBUTE_REPARSE_POINT", 0x400)


def _validate_relative_path(rel: str) -> list[str]:
    if not isinstance(rel, str) or not rel:
        raise UnsafeKotlinPath("路径为空")
    if "\x00" in rel:
        raise UnsafeKotlinPath("路径包含 NUL 字符")
    if "\\" in rel:
        raise UnsafeKotlinPath("拒绝含反斜杠的仓库相对路径")
    if rel.startswith("/") or re.match(r"^[A-Za-z]:", rel):
        raise UnsafeKotlinPath("拒绝绝对路径或盘符路径")
    parts = rel.split("/")
    if any(part in ("", ".", "..") for part in parts):
        raise UnsafeKotlinPath("拒绝 . / .. / 空路径段")
    if any(":" in part for part in parts):
        raise UnsafeKotlinPath("拒绝含冒号的路径段")
    return parts


def _is_link_or_reparse(st: os.stat_result, path: Path) -> bool:
    if stat.S_ISLNK(st.st_mode):
        return True
    attrs = getattr(st, "st_file_attributes", 0)
    if attrs & FILE_ATTRIBUTE_REPARSE_POINT:
        return True
    try:
        if path.is_symlink():
            return True
    except OSError:
        return True
    isjunction = getattr(os.path, "isjunction", None)
    if isjunction is not None:
        try:
            if isjunction(path):
                return True
        except OSError:
            return True
    return False


def _same_or_child(root_real: Path, target_real: Path) -> bool:
    try:
        common = os.path.commonpath(
            [os.path.normcase(str(root_real)), os.path.normcase(str(target_real))]
        )
    except ValueError:
        return False
    return os.path.normcase(common) == os.path.normcase(str(root_real))


def safe_workspace_kt_path(root: Path, rel: str) -> tuple[str, Optional[Path]]:
    """Validate a repository-relative Kotlin path without following links.

    Returns ("ok", resolved_path) for a regular file fully inside root, or
    ("missing", None) when a parent/file does not exist. Raises
    UnsafeKotlinPath for traversal, symlinks/reparse points (including Windows
    junctions), non-regular files, or any path resolving outside root. Only
    lstat/realpath metadata is inspected here; file content is never read.
    """
    parts = _validate_relative_path(rel)
    root_real = Path(os.path.realpath(str(root)))
    if not root_real.is_dir():
        raise UnsafeKotlinPath("仓库根目录不可用")
    current = root_real
    for idx, part in enumerate(parts):
        candidate = current / part
        try:
            st = os.lstat(candidate)
        except FileNotFoundError:
            return "missing", None
        except OSError:
            raise UnsafeKotlinPath("无法安全检查路径组件")
        if _is_link_or_reparse(st, candidate):
            where = "父目录" if idx < len(parts) - 1 else "文件"
            raise UnsafeKotlinPath(f"{where}为符号链接/重解析点（含 Windows junction）")
        if idx < len(parts) - 1:
            if not stat.S_ISDIR(st.st_mode):
                return "missing", None
            current = candidate
            continue
        if not stat.S_ISREG(st.st_mode):
            raise UnsafeKotlinPath("不是普通文件")
        try:
            real = Path(os.path.realpath(str(candidate)))
        except OSError:
            raise UnsafeKotlinPath("无法确认真实路径")
        if not _same_or_child(root_real, real):
            raise UnsafeKotlinPath("解析后位于仓库外")
        return "ok", candidate
    return "missing", None


@dataclass(frozen=True)
class ImportDecl:
    target: str
    simple: Optional[str]
    alias: Optional[str]
    wildcard: bool
    line: int
    raw: str

    @property
    def local_name(self) -> Optional[str]:
        if self.wildcard:
            return None
        return self.alias or self.simple


@dataclass(frozen=True)
class TypeDecl:
    path: str
    package: str
    name: str
    fqn: str
    kind: str
    visibility: str
    line: int
    top_level: bool
    header: str = ""


@dataclass(frozen=True)
class FunctionDecl:
    path: str
    name: str
    params: str
    return_type: str
    visibility: str
    line: int
    signature: str


@dataclass(frozen=True)
class PropertyDecl:
    path: str
    name: str
    type_name: str
    visibility: str
    line: int


@dataclass
class KotlinModel:
    path: str
    text: str
    masked: str
    lines: list[str]
    masked_lines: list[str]
    package: str
    imports: list[ImportDecl]
    types: list[TypeDecl]
    all_type_names: set[str]
    functions: list[FunctionDecl]
    properties: list[PropertyDecl]
    import_lines: set[int]
    package_lines: set[int]


@dataclass(frozen=True)
class Ambiguity:
    path: str
    symbol: str
    candidates: tuple[TypeDecl, ...]
    imports: tuple[ImportDecl, ...]
    usages: tuple[tuple[int, str], ...]

    @property
    def candidate_fqns(self) -> tuple[str, ...]:
        return tuple(sorted({c.fqn for c in self.candidates}))


@dataclass
class ReviewHint:
    category: str
    message: str
    path: str = ""
    line: int = 0

    def key(self) -> tuple[str, str, int]:
        return (self.category, self.path, self.line)


@dataclass
class CheckResult:
    root: Path
    base_input: str
    base_sha: str
    changed_files: list[str] = field(default_factory=list)
    untracked_files: list[str] = field(default_factory=list)
    deleted_files: list[str] = field(default_factory=list)
    current_count: int = 0
    baseline_count: int = 0
    blocking: list[Ambiguity] = field(default_factory=list)
    preexisting: list[Ambiguity] = field(default_factory=list)
    hints: list[ReviewHint] = field(default_factory=list)
    warnings: list[str] = field(default_factory=list)
    errors: list[str] = field(default_factory=list)


# ---------------------------------------------------------------------------
# Git helpers
# ---------------------------------------------------------------------------


def run_git(root: Path, args: list[str], *, binary: bool = False) -> bytes | str:
    cmd = ["git", "-c", "core.quotepath=false", *args]
    try:
        proc = subprocess.run(
            cmd,
            cwd=str(root),
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
            check=False,
        )
    except OSError as exc:
        raise InputError(f"无法执行 git: {exc}") from exc
    if proc.returncode != 0:
        err = proc.stderr.decode("utf-8", "replace").strip()
        raise InputError(f"git {' '.join(args)} 失败 (exit {proc.returncode}): {err}")
    if binary:
        return proc.stdout
    return proc.stdout.decode("utf-8", "surrogateescape")


def git_top_level(root: Path) -> Path:
    try:
        out = run_git(root, ["rev-parse", "--show-toplevel"])
    except InputError as exc:
        raise InputError(f"{root} 不是可用的 Git 工作树: {exc}") from exc
    return Path(str(out).strip()).resolve()


def resolve_base(root: Path, base: str) -> str:
    if not base or not base.strip():
        raise InputError("--base 需要非空的 Git 提交/引用")
    try:
        out = run_git(root, ["rev-parse", "--verify", "--quiet", f"{base}^{{commit}}"])
    except InputError as exc:
        raise InputError(f"无法解析基线提交 {base!r}: {exc}") from exc
    sha = str(out).strip()
    if not sha:
        raise InputError(f"无法解析基线提交 {base!r}")
    return sha


def split_z(data: bytes) -> list[str]:
    return [
        part.decode("utf-8", "surrogateescape").replace("\\", "/")
        for part in data.split(b"\0")
        if part
    ]


def changed_paths(root: Path, base_sha: str) -> list[str]:
    tracked = split_z(run_git(root, ["diff", "--name-only", "-z", base_sha], binary=True))
    untracked = split_z(
        run_git(
            root,
            ["ls-files", "--others", "--exclude-standard", "-z"],
            binary=True,
        )
    )
    paths = sorted({p for p in tracked + untracked if p.endswith(".kt")})
    return paths


def current_kotlin_paths(root: Path, errors: Optional[list[str]] = None) -> list[str]:
    data = run_git(
        root,
        ["ls-files", "--cached", "--others", "--exclude-standard", "-z", "--", "*.kt"],
        binary=True,
    )
    paths = sorted({p for p in split_z(data) if p.endswith(".kt")})
    safe: list[str] = []
    for rel in paths:
        try:
            status, _path = safe_workspace_kt_path(root, rel)
        except UnsafeKotlinPath as exc:
            if errors is not None:
                errors.append(f"拒绝读取不安全的 Kotlin 路径: {rel}（{exc.reason}）")
            continue
        if status == "ok":
            safe.append(rel)
    return safe


def baseline_kotlin_paths(root: Path, base_sha: str, errors: Optional[list[str]] = None) -> list[str]:
    data = run_git(root, ["ls-tree", "-r", "-z", base_sha], binary=True)
    paths: list[str] = []
    for record in data.split(b"\0"):
        if not record:
            continue
        if b"\t" not in record:
            if errors is not None:
                errors.append("基线树条目格式无法解析，已拒绝读取该条目")
            continue
        meta, raw_path = record.split(b"\t", 1)
        rel = raw_path.decode("utf-8", "surrogateescape")
        if not rel.endswith(".kt"):
            continue
        try:
            _validate_relative_path(rel)
        except UnsafeKotlinPath as exc:
            if errors is not None:
                errors.append(f"拒绝读取不安全的基线 Kotlin 路径: {rel}（{exc.reason}）")
            continue
        parts = meta.decode("utf-8", "replace").split()
        mode = parts[0] if parts else ""
        obj_type = parts[1] if len(parts) > 1 else ""
        if mode == "120000" or obj_type != "blob":
            if errors is not None:
                errors.append(f"拒绝读取不安全的基线 Kotlin 条目: {rel}（符号链接/子模块，不跟随）")
            continue
        paths.append(rel)
    return sorted(set(paths))


def read_baseline_files(root: Path, base_sha: str, paths: list[str]) -> tuple[dict[str, str], list[str]]:
    """Read many blobs with one `git cat-file --batch` process."""
    result: dict[str, str] = {}
    errors: list[str] = []
    if not paths:
        return result, errors
    request = "".join(f"{base_sha}:{p}\n" for p in paths).encode("utf-8", "surrogateescape")
    try:
        proc = subprocess.Popen(
            ["git", "-c", "core.quotepath=false", "cat-file", "--batch"],
            cwd=str(root),
            stdin=subprocess.PIPE,
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
        )
    except OSError as exc:
        raise InputError(f"无法执行 git cat-file: {exc}") from exc
    assert proc.stdin is not None and proc.stdout is not None and proc.stderr is not None
    try:
        stdout, stderr = proc.communicate(request)
    except Exception:
        proc.kill()
        raise
    if proc.returncode != 0:
        err = stderr.decode("utf-8", "replace").strip()
        raise InputError(f"git cat-file --batch 失败 (exit {proc.returncode}): {err}")
    stream = memoryview(stdout)
    pos = 0
    for path in paths:
        nl = stdout.find(b"\n", pos)
        if nl < 0:
            errors.append(f"基线对象读取截断: {path}")
            break
        header = stdout[pos:nl].decode("utf-8", "replace")
        pos = nl + 1
        parts = header.split()
        if len(parts) < 3 or parts[1] != "blob":
            errors.append(f"基线文件不可读（非 blob/缺失）: {path}: {header}")
            continue
        try:
            size = int(parts[2])
        except ValueError:
            errors.append(f"基线文件大小解析失败: {path}: {header}")
            continue
        content = bytes(stream[pos : pos + size])
        pos += size
        if pos < len(stdout) and stdout[pos : pos + 1] == b"\n":
            pos += 1
        try:
            result[path] = content.decode("utf-8-sig")
        except UnicodeDecodeError as exc:
            errors.append(f"基线文件不是有效 UTF-8: {path}: {exc}")
    return result, errors


# ---------------------------------------------------------------------------
# Kotlin lexical helpers / lightweight parser
# ---------------------------------------------------------------------------


MASK_TOKEN_RE = re.compile(r'//|/\*|"""|"|\'')
NON_NEWLINE_RE = re.compile(r"[^\n]")
BLOCK_TOKEN_RE = re.compile(r"/\*|\*/")
STRING_STOP_RE = re.compile(r'["\\\n]')


def _blank(segment: str) -> str:
    return NON_NEWLINE_RE.sub(" ", segment)


def mask_kotlin(text: str) -> str:
    """Blank comments and string/char literals while preserving newlines/offsets."""
    chunks: list[str] = []
    n = len(text)
    pos = 0
    while pos < n:
        m = MASK_TOKEN_RE.search(text, pos)
        if m is None:
            chunks.append(text[pos:])
            break
        start = m.start()
        if start > pos:
            chunks.append(text[pos:start])
        token = m.group(0)
        if token == "//":
            end = text.find("\n", m.end())
            if end < 0:
                end = n
            chunks.append(_blank(text[start:end]))
            pos = end
        elif token == "/*":
            depth = 1
            cursor = m.end()
            end = n
            while depth > 0:
                nxt = BLOCK_TOKEN_RE.search(text, cursor)
                if nxt is None:
                    break
                cursor = nxt.end()
                if nxt.group(0) == "/*":
                    depth += 1
                else:
                    depth -= 1
                    if depth == 0:
                        end = cursor
                        break
            chunks.append(_blank(text[start:end]))
            pos = end
        elif token == '"""':
            close = text.find('"""', m.end())
            if close < 0:
                end = n
            else:
                end = close + 3
                while end < n and text[end] == '"':
                    end += 1
            chunks.append(_blank(text[start:end]))
            pos = end
        elif token == '"':
            cursor = m.end()
            end = n
            while cursor < n:
                stop = STRING_STOP_RE.search(text, cursor)
                if stop is None:
                    break
                cursor = stop.end()
                ch = stop.group(0)
                if ch == "\\":
                    cursor += 1
                    continue
                if ch == '"':
                    end = cursor
                    break
                if ch == "\n":
                    # Unterminated normal string on one line: stop to avoid hiding code.
                    end = stop.start()
                    break
            chunks.append(_blank(text[start:end]))
            pos = end
        else:  # single-quoted char literal
            cursor = m.end()
            end = n
            if cursor < n and text[cursor] == "\\":
                cursor += 2
            else:
                cursor += 1
            if cursor < n and text[cursor] == "'":
                cursor += 1
            end = min(cursor, n)
            chunks.append(_blank(text[start:end]))
            pos = end
    return "".join(chunks)


MODIFIERS = (
    "public|internal|private|protected|expect|actual|final|open|abstract|sealed|"
    "data|enum|annotation|inner|value|inline|fun|external|companion|strictfp|"
    "override|operator|infix|suspend|tailrec|const|lateinit|vararg|noinline|crossinline"
)
TYPE_RE = re.compile(
    r"^\s*(?P<mods>(?:(?:" + MODIFIERS + r")\s+)*)"
    r"(?P<kind>class|interface|object|typealias)\s+"
    r"(?:`(?P<bt>[^`]+)`|(?P<name>[A-Za-z_][A-Za-z0-9_]*))"
)
PROP_RE = re.compile(
    r"^\s*(?P<mods>(?:(?:" + MODIFIERS + r")\s+)*)"
    r"(?P<kind>val|var)\s+"
    r"(?:`(?P<bt>[^`]+)`|(?P<name>[A-Za-z_][A-Za-z0-9_]*))"
    r"\s*(?::\s*(?P<type>[^={\n]+?))?(?=\s*(?:=|$|\{|\n))"
)
FUN_TOKEN_RE = re.compile(r"(?<![A-Za-z0-9_])fun\b")
FUN_NAME_RE = re.compile(r"([A-Za-z_][A-Za-z0-9_]*|`[^`]+`)\s*$")
IDENT_RE = re.compile(r"[A-Za-z_][A-Za-z0-9_]*")


def visibility_from_mods(mods: str) -> str:
    tokens = set(re.findall(r"[a-z]+", mods))
    for v in ("private", "protected", "internal", "public"):
        if v in tokens:
            return v
    return "public"


def parse_imports(masked_lines: list[str]) -> tuple[str, list[ImportDecl], set[int]]:
    package = ""
    imports: list[ImportDecl] = []
    import_lines: set[int] = set()
    pkg_lines: set[int] = set()
    for idx, raw_line in enumerate(masked_lines, 1):
        s = raw_line.strip()
        if s.startswith("package "):
            m = re.match(r"package\s+([A-Za-z_][A-Za-z0-9_.]*)", s)
            if m and not package:
                package = m.group(1)
                pkg_lines.add(idx)
            continue
        if not s.startswith("import "):
            continue
        import_lines.add(idx)
        cleaned = s[len("import ") :].strip()
        parts = cleaned.split()
        if not parts:
            continue
        target = parts[0]
        wildcard = target.endswith(".*")
        if wildcard:
            target = target[:-2]
        alias = None
        if len(parts) >= 3 and parts[1] == "as":
            alias = parts[2].strip("`")
        simple = None if wildcard else target.rsplit(".", 1)[-1].strip("`")
        imports.append(
            ImportDecl(
                target=target,
                simple=simple,
                alias=alias,
                wildcard=wildcard,
                line=idx,
                raw=raw_line.strip(),
            )
        )
    return package, imports, import_lines, pkg_lines


def parse_models_text(path: str, text: str) -> KotlinModel:
    masked = mask_kotlin(text)
    lines = text.splitlines()
    masked_lines = masked.splitlines()
    # Keep line arrays aligned when a file lacks trailing newline etc.
    if len(masked_lines) < len(lines):
        masked_lines.extend([""] * (len(lines) - len(masked_lines)))
    package, imports, import_lines, package_lines = parse_imports(masked_lines)
    types: list[TypeDecl] = []
    all_type_names: set[str] = set()
    depth = 0
    for idx, (mask_line, orig_line) in enumerate(zip(masked_lines, lines), 1):
        stripped = mask_line.strip()
        if stripped:
            decl_line = re.sub(
                r"^(?:@[A-Za-z_][A-Za-z0-9_.]*(?:\([^)]*\))?\s*)+",
                "",
                stripped,
            )
            m = TYPE_RE.match(decl_line)
            if m:
                name = m.group("name") or m.group("bt")
                if name:
                    all_type_names.add(name)
                    vis = visibility_from_mods(m.group("mods") or "")
                    fqn = f"{package}.{name}" if package else name
                    types.append(
                        TypeDecl(
                            path=path,
                            package=package,
                            name=name,
                            fqn=fqn,
                            kind=m.group("kind"),
                            visibility=vis,
                            line=idx,
                            top_level=(depth == 0),
                            header=decl_line,
                        )
                    )
        depth += mask_line.count("{") - mask_line.count("}")
        if depth < 0:
            depth = 0
    functions = parse_functions(path, masked, lines)
    properties = parse_properties(path, masked_lines)
    return KotlinModel(
        path=path,
        text=text,
        masked=masked,
        lines=lines,
        masked_lines=masked_lines,
        package=package,
        imports=imports,
        types=types,
        all_type_names=all_type_names,
        functions=functions,
        properties=properties,
        import_lines=import_lines,
        package_lines=package_lines,
    )


def line_number_at(text: str, pos: int) -> int:
    return text.count("\n", 0, pos) + 1


def matching_paren(text: str, open_pos: int) -> int:
    depth = 0
    i = open_pos
    n = len(text)
    while i < n:
        ch = text[i]
        if ch == "(":
            depth += 1
        elif ch == ")":
            depth -= 1
            if depth == 0:
                return i
        i += 1
    return -1


def parse_functions(path: str, masked: str, original_lines: list[str]) -> list[FunctionDecl]:
    result: list[FunctionDecl] = []
    for m in FUN_TOKEN_RE.finditer(masked):
        start = m.start()
        pos = m.end()
        line_start = masked.rfind("\n", 0, start) + 1
        line_prefix = masked[line_start:start]
        if re.search(r"\b(interface|class|object)\b", line_prefix):
            continue
        # Find the opening parameter parenthesis close after `fun`.
        limit = min(len(masked), pos + 320)
        open_pos = -1
        j = pos
        while j < limit:
            ch = masked[j]
            if ch == "(":
                open_pos = j
                break
            if ch in "{};=\n":
                # Allow a wrapped declaration after a newline only when the
                # current fragment is still a plausible receiver/name header.
                if ch == "\n":
                    between = masked[pos:j]
                    if not re.match(r"^\s*(?:<[^<>]*>\s*)?[A-Za-z0-9_`.,<>?\s]*$", between):
                        break
                else:
                    break
            j += 1
        if open_pos < 0:
            continue
        between = masked[pos:open_pos]
        if re.search(r"\b(interface|class|object|val|var|fun)\b", between):
            continue
        # Optional generic type parameter list at the beginning of between.
        core = between.lstrip()
        if core.startswith("<"):
            angle = 0
            k = 0
            while k < len(core):
                if core[k] == "<":
                    angle += 1
                elif core[k] == ">":
                    angle -= 1
                    if angle == 0:
                        core = core[k + 1 :]
                        break
                k += 1
            else:
                continue
        core = core.strip()
        if not core:
            continue
        nm = FUN_NAME_RE.search(core)
        if not nm:
            continue
        raw_name = nm.group(1)
        if raw_name in {"forEach", "let", "run", "with", "apply", "also"} and "(" not in core[: nm.start()]:
            # These are normally infix/extension calls, not fun declarations;
            # false declarations are harmless for hints but avoid noise.
            pass
        name = raw_name.strip("`")
        if not name or not re.match(r"^[A-Za-z_][A-Za-z0-9_]*$", name):
            continue
        # Reject obvious call expressions/trailing garbage before the name.
        receiver_prefix = core[: nm.start()].strip()
        if receiver_prefix and not re.match(
            r"^[A-Za-z0-9_`.,<>?\s*]+\.$",
            receiver_prefix + ("." if not receiver_prefix.endswith(".") else ""),
        ):
            # Receivers such as `(Foo).bar` are intentionally left to the
            # conservative parser; skip malformed-looking fragments.
            if not re.match(r"^[A-Za-z0-9_`.,<>?\s*]*\.$", receiver_prefix):
                continue
        close_pos = matching_paren(masked, open_pos)
        if close_pos < 0:
            continue
        params = re.sub(r"\s+", " ", masked[open_pos + 1 : close_pos]).strip()
        after = close_pos + 1
        while after < len(masked) and masked[after] in " \t\r":
            after += 1
        return_type = ""
        if after < len(masked) and masked[after] == ":":
            k = after + 1
            while k < len(masked):
                ch = masked[k]
                if ch in "{\n=":
                    break
                k += 1
            return_type = re.sub(r"\s+", " ", masked[after + 1 : k]).strip()
        line = line_number_at(masked, start)
        prefix_vis = visibility_from_mods(line_prefix)
        signature = f"{name}({params})"
        if return_type:
            signature += f": {return_type}"
        result.append(
            FunctionDecl(
                path=path,
                name=name,
                params=params,
                return_type=return_type,
                visibility=prefix_vis,
                line=line,
                signature=signature,
            )
        )
    return result


def parse_properties(path: str, masked_lines: list[str]) -> list[PropertyDecl]:
    result: list[PropertyDecl] = []
    for idx, line in enumerate(masked_lines, 1):
        s = line.strip()
        if not s or s.startswith("@") or s.startswith("//") or s.startswith("/*"):
            continue
        if "val " not in s and "var " not in s:
            continue
        m = PROP_RE.match(line)
        if not m:
            continue
        name = m.group("name") or m.group("bt")
        if not name:
            continue
        type_raw = (m.group("type") or "").strip()
        type_name = ""
        if type_raw:
            tmatch = IDENT_RE.search(type_raw)
            if tmatch:
                type_name = tmatch.group(0)
        result.append(
            PropertyDecl(
                path=path,
                name=name,
                type_name=type_name,
                visibility=visibility_from_mods(m.group("mods") or ""),
                line=idx,
            )
        )
    return result


# ---------------------------------------------------------------------------
# Ambiguity analysis
# ---------------------------------------------------------------------------


def visible_from(decl: TypeDecl, viewer_path: str) -> bool:
    return decl.visibility != "private" or decl.path == viewer_path


def find_usages(model: KotlinModel, symbol: str) -> list[tuple[int, str]]:
    masked = model.masked
    pattern = re.compile(r"(?<![A-Za-z0-9_])" + re.escape(symbol) + r"(?![A-Za-z0-9_])")
    usages: list[tuple[int, str]] = []
    for m in pattern.finditer(masked):
        line = line_number_at(masked, m.start())
        if line in model.import_lines or line in model.package_lines:
            continue
        # Qualified access (`foo.SourceRule`, `site.litzs.pulse.rss.SourceRule`)
        # is not a wildcard-import lookup.
        p = m.start() - 1
        while p >= 0 and masked[p] in " \t\r\n":
            p -= 1
        if p >= 0 and masked[p] == ".":
            continue
        q = m.end()
        while q < len(masked) and masked[q] in " \t\r":
            q += 1
        next_ch = masked[q] if q < len(masked) else ""
        if next_ch == "=" and not masked[q:].startswith("=="):
            # Named argument / assignment, not a type reference.
            continue
        if next_ch == "@":
            continue
        snippet = model.lines[line - 1].strip() if 0 < line <= len(model.lines) else symbol
        if len(snippet) > 180:
            snippet = snippet[:177] + "..."
        usages.append((line, snippet))
    return usages


def package_type_index(files: dict[str, KotlinModel]) -> dict[str, list[TypeDecl]]:
    declarations_by_package: dict[str, list[TypeDecl]] = defaultdict(list)
    for other in files.values():
        for decl in other.types:
            if decl.top_level:
                declarations_by_package[decl.package].append(decl)
    return declarations_by_package


def analyze_ambiguities(
    model: KotlinModel,
    files: Optional[dict[str, KotlinModel]] = None,
    declarations_by_package: Optional[dict[str, list[TypeDecl]]] = None,
) -> list[Ambiguity]:
    if declarations_by_package is None:
        if files is None:
            raise ValueError("files or declarations_by_package required")
        declarations_by_package = package_type_index(files)

    explicit_simple: set[str] = set()
    for imp in model.imports:
        if imp.wildcard:
            continue
        local = imp.local_name
        if local:
            explicit_simple.add(local)

    same_package_visible: set[str] = set()
    for decl in declarations_by_package.get(model.package, []):
        if visible_from(decl, model.path):
            same_package_visible.add(decl.name)

    candidates_by_symbol: dict[str, list[TypeDecl]] = defaultdict(list)
    candidate_imports: dict[str, list[ImportDecl]] = defaultdict(list)
    for imp in model.imports:
        if not imp.wildcard:
            continue
        for decl in declarations_by_package.get(imp.target, []):
            if not visible_from(decl, model.path):
                continue
            if decl.name in explicit_simple or decl.name in same_package_visible:
                continue
            if decl.name in model.all_type_names:
                # A nested/local declaration in this file may shadow the import;
                # avoid asserting a conflict without scope resolution.
                continue
            candidates_by_symbol[decl.name].append(decl)
            candidate_imports[decl.name].append(imp)

    result: list[Ambiguity] = []
    for symbol, decls in sorted(candidates_by_symbol.items()):
        distinct = {d.fqn for d in decls}
        if len(distinct) < 2:
            continue
        usages = find_usages(model, symbol)
        if not usages:
            continue
        unique_decls = tuple(sorted({(d.fqn, d): d for d in decls}.values(), key=lambda d: (d.fqn, d.path, d.line)))
        unique_imports = tuple(sorted({(i.target, i.line, i.raw): i for i in candidate_imports[symbol]}.values(), key=lambda i: i.line))
        result.append(
            Ambiguity(
                path=model.path,
                symbol=symbol,
                candidates=unique_decls,
                imports=unique_imports,
                usages=tuple(usages),
            )
        )
    return result


def baseline_ambiguity_index(ambiguities: Iterable[Ambiguity]) -> dict[tuple[str, str], list[frozenset[str]]]:
    idx: dict[tuple[str, str], list[frozenset[str]]] = defaultdict(list)
    for amb in ambiguities:
        idx[(amb.path, amb.symbol)].append(frozenset(amb.candidate_fqns))
    return idx


def is_new_ambiguity(amb: Ambiguity, baseline_idx: dict[tuple[str, str], list[frozenset[str]]]) -> bool:
    current_set = frozenset(amb.candidate_fqns)
    prior_sets = baseline_idx.get((amb.path, amb.symbol), [])
    for prior in prior_sets:
        if current_set == prior or current_set.issubset(prior):
            # Same ambiguity already existed (or narrowed), not a new conflict.
            return False
    return True


# ---------------------------------------------------------------------------
# Review hints: visibility, method parameters, call sites
# ---------------------------------------------------------------------------


def type_exposure_warnings(files: dict[str, KotlinModel]) -> dict[tuple[str, str, str, str], str]:
    internal_type_names: set[str] = set()
    for model in files.values():
        for decl in model.types:
            if decl.visibility in {"internal", "private"}:
                internal_type_names.add(decl.name)
    warnings: dict[tuple[str, str, str, str], str] = {}
    if not internal_type_names:
        return warnings
    for model in files.values():
        for fn in model.functions:
            if fn.visibility != "public":
                continue
            text = f"{fn.params} {fn.return_type}"
            for token in sorted(set(IDENT_RE.findall(text))):
                if token in internal_type_names:
                    key = (model.path, "fun", fn.name, token)
                    warnings[key] = (
                        f"public 声明 `{fn.name}({fn.params})` 引用了 "
                        f"internal/private 类型 `{token}`（请人工复核可见性）"
                    )
        for decl in model.types:
            if decl.visibility != "public":
                continue
            for token in sorted(set(IDENT_RE.findall(decl.header))):
                if token in internal_type_names and token != decl.name:
                    key = (model.path, "type", decl.name, token)
                    warnings[key] = (
                        f"public 类型 `{decl.name}` 的声明引用了 "
                        f"internal/private 类型 `{token}`（请人工复核可见性）"
                    )
        for prop in model.properties:
            if prop.visibility != "public" or not prop.type_name:
                continue
            if prop.type_name in internal_type_names:
                key = (model.path, "val/var", prop.name, prop.type_name)
                warnings[key] = (
                    f"public 属性 `{prop.name}: {prop.type_name}` 引用了 "
                    f"internal/private 类型（请人工复核可见性）"
                )
    return warnings


def declaration_key(d: object, index: int) -> tuple[str, str, int]:
    kind = "fun" if isinstance(d, FunctionDecl) else "val/var" if isinstance(d, PropertyDecl) else "type"
    name = getattr(d, "name", "")
    return (kind, name, index)


def visibility_changes(
    path: str,
    baseline: Optional[KotlinModel],
    current: Optional[KotlinModel],
) -> list[ReviewHint]:
    hints: list[ReviewHint] = []
    if baseline is None or current is None:
        return hints
    for kind, before_list, after_list in (
        ("type", baseline.types, current.types),
        ("fun", baseline.functions, current.functions),
        ("val/var", baseline.properties, current.properties),
    ):
        grouped_before: dict[str, list[object]] = defaultdict(list)
        grouped_after: dict[str, list[object]] = defaultdict(list)
        for d in before_list:
            grouped_before[getattr(d, "name", "")].append(d)
        for d in after_list:
            grouped_after[getattr(d, "name", "")].append(d)
        for name in sorted(set(grouped_before) & set(grouped_after)):
            b = grouped_before[name]
            a = grouped_after[name]
            for idx in range(min(len(b), len(a))):
                v0 = getattr(b[idx], "visibility", "public")
                v1 = getattr(a[idx], "visibility", "public")
                if v0 != v1:
                    line = getattr(a[idx], "line", 0)
                    hints.append(
                        ReviewHint(
                            "visibility",
                            f"可见性变化: {kind} `{name}` 从 {v0} 变为 {v1}（{path}:{line}，请人工复核调用方/暴露面）",
                            path,
                            line,
                        )
                    )
    return hints


def function_signatures(function_name: str, fns: Iterable[FunctionDecl]) -> list[str]:
    return sorted(fn.signature for fn in fns)


def find_call_sites(files: dict[str, KotlinModel], name: str, *, max_samples: int = 6) -> tuple[int, list[str]]:
    pattern = re.compile(r"(?<![A-Za-z0-9_])" + re.escape(name) + r"\s*\(")
    count = 0
    samples: list[str] = []
    for path in sorted(files):
        model = files[path]
        masked = model.masked
        for m in pattern.finditer(masked):
            line_no = line_number_at(masked, m.start())
            if line_no in model.import_lines or line_no in model.package_lines:
                continue
            line_text = model.masked_lines[line_no - 1]
            if re.search(r"\bfun\s+(?:<[^>]*>\s*)?(?:[A-Za-z0-9_.`<>?]+\s*\.\s*)?" + re.escape(name) + r"\s*\(", line_text):
                continue
            if line_text.strip().startswith("import "):
                continue
            count += 1
            if len(samples) < max_samples:
                orig = model.lines[line_no - 1].strip() if line_no <= len(model.lines) else name
                samples.append(f"{path}:{line_no}: {orig[:140]}")
    return count, samples


def changed_line_numbers(before_lines: list[str], after_lines: list[str]) -> set[int]:
    _old, new_lines = changed_line_pairs(before_lines, after_lines)
    return new_lines


def changed_line_pairs(before_lines: list[str], after_lines: list[str]) -> tuple[set[int], set[int]]:
    old_changed: set[int] = set()
    new_changed: set[int] = set()
    matcher = difflib.SequenceMatcher(None, before_lines, after_lines, autojunk=False)
    for tag, i1, i2, j1, j2 in matcher.get_opcodes():
        if tag in {"replace", "delete"}:
            old_changed.update(range(i1 + 1, i2 + 1))
        if tag in {"replace", "insert"}:
            new_changed.update(range(j1 + 1, j2 + 1))
    return old_changed, new_changed


def method_review_hints(
    changed_paths: list[str],
    baseline_files: dict[str, KotlinModel],
    current_files: dict[str, KotlinModel],
) -> list[ReviewHint]:
    hints: list[ReviewHint] = []
    all_names = {
        fn.name
        for model in list(current_files.values()) + list(baseline_files.values())
        for fn in model.functions
    }
    # Compare parameter/signature changes in changed files.
    signature_changed: set[str] = set()
    for path in changed_paths:
        before = baseline_files.get(path)
        after = current_files.get(path)
        if before is None or after is None:
            if before is not None and after is None:
                # Deleted file: methods may be gone; report caller review.
                for name in sorted({fn.name for fn in before.functions}):
                    signature_changed.add(name)
            continue
        before_by_name: dict[str, list[FunctionDecl]] = defaultdict(list)
        after_by_name: dict[str, list[FunctionDecl]] = defaultdict(list)
        for fn in before.functions:
            before_by_name[fn.name].append(fn)
        for fn in after.functions:
            after_by_name[fn.name].append(fn)
        for name in sorted(set(before_by_name) | set(after_by_name)):
            old_sigs = sorted(fn.signature for fn in before_by_name.get(name, []))
            new_sigs = sorted(fn.signature for fn in after_by_name.get(name, []))
            if old_sigs == new_sigs:
                continue
            signature_changed.add(name)
            sample_fn = (after_by_name.get(name) or before_by_name.get(name))[0]
            old_desc = " | ".join(fn.signature for fn in before_by_name.get(name, [])) or "<无>"
            new_desc = " | ".join(fn.signature for fn in after_by_name.get(name, [])) or "<无>"
            call_count, samples = find_call_sites(current_files, name)
            caller_desc = f"当前发现 {call_count} 处调用"
            if samples:
                caller_desc += "；示例: " + "；".join(samples[:3])
            hints.append(
                ReviewHint(
                    "method_params",
                    f"方法参数/签名变化: `{name}` 由 [{old_desc}] 变为 [{new_desc}]"
                    f"（{path}:{sample_fn.line}，请人工复核调用方；{caller_desc}）",
                    path,
                    sample_fn.line,
                )
            )

    # Changed call expressions in changed files for project functions.
    call_changed: dict[str, list[str]] = defaultdict(list)
    for path in changed_paths:
        after = current_files.get(path)
        before = baseline_files.get(path)
        if after is not None:
            if before is not None:
                old_changed_lines, new_changed_lines = changed_line_pairs(before.lines, after.lines)
            else:
                old_changed_lines, new_changed_lines = set(), set(range(1, len(after.lines) + 1))
        else:
            old_changed_lines = set(range(1, len(before.lines) + 1)) if before is not None else set()
            new_changed_lines = set()
        for model, line_numbers, prefix in (
            (before, old_changed_lines, "-"),
            (after, new_changed_lines, ""),
        ):
            if model is None:
                continue
            for line_no in sorted(line_numbers):
                if line_no > len(model.masked_lines):
                    continue
                masked_line = model.masked_lines[line_no - 1]
                if line_no in model.import_lines or line_no in model.package_lines:
                    continue
                for m in IDENT_RE.finditer(masked_line):
                    name = m.group(0)
                    if name not in all_names:
                        continue
                    rest = masked_line[m.end() :]
                    if not re.match(r"\s*\(", rest):
                        continue
                    before_ctx = masked_line[: m.start()]
                    if re.search(r"\bfun\s+(?:<[^>]*>\s*)?(?:[A-Za-z0-9_.`<>?]+\s*\.\s*)?$", before_ctx):
                        continue
                    if name in signature_changed:
                        continue
                    sample = f"{prefix}{path}:{line_no}: {model.lines[line_no - 1].strip()[:140]}"
                    if sample not in call_changed[name]:
                        call_changed[name].append(sample)
    for name in sorted(call_changed):
        samples = call_changed[name]
        hints.append(
            ReviewHint(
                "caller",
                f"调用方变化: 方法 `{name}` 的调用行在变更文件中发生变化"
                f"（共 {len(samples)} 行，请核对参数/接收者；示例: {'；'.join(samples[:3])}）",
                "",
                0,
            )
        )
    return hints


# ---------------------------------------------------------------------------
# Main checker
# ---------------------------------------------------------------------------


def parse_all(texts: dict[str, str], errors: list[str]) -> dict[str, KotlinModel]:
    models: dict[str, KotlinModel] = {}
    for path in sorted(texts):
        try:
            models[path] = parse_models_text(path, texts[path])
        except Exception as exc:  # defensive: never silently drop a file
            errors.append(f"解析 {path} 失败: {type(exc).__name__}: {exc}")
    return models


def read_current_files(root: Path, paths: list[str]) -> tuple[dict[str, str], list[str], list[str]]:
    texts: dict[str, str] = {}
    errors: list[str] = []
    deleted: list[str] = []
    for rel in paths:
        try:
            status, fp = safe_workspace_kt_path(root, rel)
        except UnsafeKotlinPath as exc:
            errors.append(f"拒绝读取不安全的 Kotlin 路径: {rel}（{exc.reason}）")
            continue
        if status == "missing" or fp is None:
            deleted.append(rel)
            continue
        try:
            data = fp.read_bytes()
            texts[rel] = data.decode("utf-8-sig")
        except UnicodeDecodeError as exc:
            errors.append(f"当前文件不是有效 UTF-8: {rel}: {exc}")
        except OSError as exc:
            errors.append(f"当前文件不可读: {rel}: {type(exc).__name__}")
    return texts, errors, deleted


def check_repository(root_arg: str, base_arg: str) -> CheckResult:
    root = Path(root_arg).resolve()
    if not root.exists():
        raise InputError(f"工作目录不存在: {root}")
    root = git_top_level(root)
    base_sha = resolve_base(root, base_arg)
    result = CheckResult(root=root, base_input=base_arg, base_sha=base_sha)

    changed = changed_paths(root, base_sha)
    result.changed_files = changed
    untracked_raw = split_z(
        run_git(root, ["ls-files", "--others", "--exclude-standard", "-z"], binary=True)
    )
    result.untracked_files = sorted(p for p in untracked_raw if p.endswith(".kt"))

    cur_paths = current_kotlin_paths(root, result.errors)
    base_paths = baseline_kotlin_paths(root, base_sha, result.errors)
    if not cur_paths:
        result.errors.append("未找到当前可检查的 Kotlin (.kt) 文件")
        return result

    cur_texts, cur_errors, deleted = read_current_files(root, cur_paths)
    result.deleted_files = deleted
    result.errors.extend(cur_errors)
    base_texts, base_errors = read_baseline_files(root, base_sha, base_paths)
    result.errors.extend(base_errors)
    result.current_count = len(cur_texts)
    result.baseline_count = len(base_texts)

    cur_models = parse_all(cur_texts, result.errors)
    base_models = parse_all(base_texts, result.errors)
    if result.errors:
        # Still compute what we can, but mark output as scan/input error.
        result.warnings.append("存在读取/扫描错误，结果不完整；请先修复错误输入再依赖结论")

    cur_pkg_index = package_type_index(cur_models)
    base_pkg_index = package_type_index(base_models)
    cur_ambiguities = [
        amb
        for model in cur_models.values()
        for amb in analyze_ambiguities(model, declarations_by_package=cur_pkg_index)
    ]
    base_ambiguities = [
        amb
        for model in base_models.values()
        for amb in analyze_ambiguities(model, declarations_by_package=base_pkg_index)
    ]
    base_idx = baseline_ambiguity_index(base_ambiguities)
    for amb in cur_ambiguities:
        if is_new_ambiguity(amb, base_idx):
            result.blocking.append(amb)
        else:
            result.preexisting.append(amb)

    changed_set = set(changed)
    for amb in result.blocking:
        if amb.path not in changed_set:
            result.warnings.append(
                f"未修改调用方受影响: {amb.path}:{amb.usages[0][0]}（由基线后的类型声明/包变化引起）"
            )

    # Visibility hints: changed declarations + newly exposed internal/private types.
    changed_union = sorted(set(changed) | set(cur_models) - set(base_models))
    hint_map: dict[tuple[str, str, int], ReviewHint] = {}
    for path in changed_union:
        for hint in visibility_changes(
            path,
            base_models.get(path),
            cur_models.get(path),
        ):
            hint_map[(hint.category, hint.path, hint.line)] = hint

    base_exposure = type_exposure_warnings(base_models)
    cur_exposure = type_exposure_warnings(cur_models)
    for key in sorted(set(cur_exposure) - set(base_exposure)):
        path, kind, name, type_name = key
        # Find a representative line for this declaration.
        line = 0
        model = cur_models.get(path)
        if model is not None:
            for fn in model.functions:
                if fn.name == name:
                    line = fn.line
                    break
            if not line:
                for prop in model.properties:
                    if prop.name == name:
                        line = prop.line
                        break
            if not line:
                for decl in model.types:
                    if decl.name == name:
                        line = decl.line
                        break
        msg = cur_exposure[key]
        hint_map[("visibility_expose", path, line)] = ReviewHint(
            "visibility", msg + f"（{path}:{line}）", path, line
        )

    for hint in method_review_hints(changed, base_models, cur_models):
        hint_map.setdefault((hint.category, hint.path, hint.line, hint.message), hint)
    result.hints = sorted(
        hint_map.values(),
        key=lambda h: (
            {"visibility": 0, "method_params": 1, "caller": 2}.get(h.category, 9),
            h.path,
            h.line,
            h.message,
        ),
    )
    return result


# ---------------------------------------------------------------------------
# Rendering / CLI
# ---------------------------------------------------------------------------


def render(result: CheckResult, *, max_hints: int = 40, max_blocks: int = 40) -> str:
    out: list[str] = []
    out.append("Kotlin 变更静态检查（离线启发式，不是 Kotlin/Gradle 编译器）")
    out.append(f"基线: {result.base_input} -> {result.base_sha}")
    out.append(
        f"扫描: 当前 {result.current_count} 个 .kt；基线 {result.baseline_count} 个；"
        f"相对基线变更 {len(result.changed_files)} 个（未跟踪 {len(result.untracked_files)} 个）"
    )
    if result.changed_files:
        preview = ", ".join(result.changed_files[:12])
        if len(result.changed_files) > 12:
            preview += f", ... (+{len(result.changed_files) - 12})"
        out.append(f"变更 Kotlin: {preview}")
    if result.untracked_files:
        out.append("未跟踪 Kotlin（已纳入扫描）: " + ", ".join(result.untracked_files[:12]))
    if result.deleted_files:
        out.append("当前不存在的基线 Kotlin（跳过当前解析）: " + ", ".join(result.deleted_files[:12]))

    if result.errors:
        out.append("")
        out.append("输入/扫描错误（结果不可视为通过）:")
        for err in result.errors:
            out.append(f"  [ERROR] {err}")
        for warn in result.warnings:
            out.append(f"  [WARN] {warn}")
        out.append("结果: 输入或扫描错误（exit 2）")
        out.extend(_limitations())
        return "\n".join(out)

    if result.blocking:
        out.append("")
        out.append("阻断项（新增同名类型通配导入歧义；有确定源码证据）:")
        for amb in sorted(result.blocking, key=lambda a: (a.path, a.symbol, a.candidate_fqns))[:max_blocks]:
            import_text = ", ".join(f"{i.raw} (line {i.line})" for i in amb.imports)
            out.append(f"  [BLOCK] {amb.symbol} @ {amb.path}")
            out.append(f"    候选类型: " + "；".join(
                f"{d.fqn} [{d.visibility}] ({d.path}:{d.line})" for d in amb.candidates
            ))
            out.append(f"    通配导入: {import_text}")
            usage_preview = "；".join(f"line {ln}: {snip}" for ln, snip in amb.usages[:6])
            if len(amb.usages) > 6:
                usage_preview += f"；... (+{len(amb.usages) - 6})"
            out.append(f"    未限定引用: {usage_preview}")
        if len(result.blocking) > max_blocks:
            out.append(f"  ... 其余 {len(result.blocking) - max_blocks} 项未显示")
    else:
        out.append("")
        out.append("新增同名类型通配导入歧义: 未发现（仅确定的新增冲突才阻断）")

    if result.preexisting:
        names = ", ".join(sorted({f"{a.path}:{a.symbol}" for a in result.preexisting})[:8])
        out.append(f"基线已存在同名通配歧义（非新增，未作为本轮阻断）: {names}")

    if result.hints:
        out.append("")
        out.append("人工复核提示（不阻断；不是编译器结论）:")
        shown = result.hints[:max_hints]
        for hint in shown:
            label = {
                "visibility": "可见性",
                "method_params": "方法参数",
                "caller": "调用方",
            }.get(hint.category, hint.category)
            out.append(f"  [REVIEW:{label}] {hint.message}")
        if len(result.hints) > max_hints:
            out.append(f"  ... 其余 {len(result.hints) - max_hints} 项提示未显示（共 {len(result.hints)} 项）")

    for warn in result.warnings:
        out.append(f"[WARN] {warn}")

    if result.errors:
        out.append("结果: 输入或扫描错误（exit 2）")
    elif result.blocking:
        out.append(f"结果: 阻断（{len(result.blocking)} 项新增通配导入歧义，exit 1）")
    elif result.hints:
        out.append(f"结果: 通过（{len(result.hints)} 项人工复核提示，exit 0）")
    else:
        out.append("结果: 通过（未发现新增通配导入歧义，exit 0）")
    out.extend(_limitations())
    return "\n".join(out)


def _limitations() -> list[str]:
    return [
        "说明/限制: 这不是编译器，也不替代 Kotlin/Gradle 编译或仪器测试；仅做词法剥离后的项目源码级",
        "  通配/显式导入与未限定标识符检查。无法完整解析库依赖、默认导入、复杂泛型/作用域/局部遮蔽、",
        "  字符串模板内表达式、注解处理器、expect/actual 多平台差异；解析或读取失败会明确报错，不会静默当作通过。",
    ]


def build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(
        prog="kotlin_check.py",
        description="检查相对 Git 基线新增的 Kotlin 同名通配导入歧义（启发式，不是编译器）。",
    )
    parser.add_argument("--base", required=True, help="Git 基线提交/引用（相对它检查工作树含未提交/未跟踪）")
    parser.add_argument(
        "--root",
        default=".",
        help="仓库或子目录路径（默认当前目录；自动定位 Git 顶层）",
    )
    return parser


def main(argv: Optional[list[str]] = None) -> int:
    parser = build_parser()
    args = parser.parse_args(argv)
    try:
        result = check_repository(args.root, args.base)
    except InputError as exc:
        print("Kotlin 变更静态检查（离线启发式，不是 Kotlin/Gradle 编译器）")
        print(f"[ERROR] 输入错误: {exc}")
        print("结果: 输入错误（exit 2）")
        return 2
    except Exception as exc:  # defensive top-level error, never silent
        print("Kotlin 变更静态检查（离线启发式，不是 Kotlin/Gradle 编译器）")
        print(f"[ERROR] 未预期扫描错误: {type(exc).__name__}: {exc}")
        print("结果: 扫描错误（exit 2）")
        return 2
    print(render(result))
    if result.errors:
        return 2
    if result.blocking:
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
