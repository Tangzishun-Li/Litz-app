"""Choose native desktop PR checks. Manual runs bypass this planner entirely."""
import os
import re
import subprocess
import tomllib

MANIFEST = "desktop/Cargo.toml"
LOCK = "desktop/Cargo.lock"
REGISTRATION = {
    ".github/scripts/release_history.py", ".github/scripts/test_release_history.py",
    "app/build.gradle.kts", "app/src/test/java/site/litzs/pulse/ReleaseVersionTest.kt",
    "tools/release_gallery.py", "tools/test_release_manifest.py",
}
# Existing presentation modules only. Native controls, app shell, data, sync,
# platform code, packaging inputs and new files keep both native jobs.
UI = {"desktop/src/pages/" + path for path in (
    "books/reader/formatting.rs", "devices/insights/plots.rs",
    "music/controls.rs", "music/controls/player.rs", "music/playlist_ui.rs",
)}
RISK = re.compile(
    r"\b(cfg|cfg_attr|target_os|target_arch|unsafe|extern|"
    r"objc2?|metal|winapi|windows_sys|libc|rfd|keyring|rustls|reqwest|tokio|env|option_env)\b|"
    r"\binclude(_str|_bytes)?\s*!|\b(windows|macos|unix|os|fs|process|net|thread)\s*::|"
    r"password|credential|secret|token|auth|permission", re.IGNORECASE
)


def git(*args):
    return subprocess.check_output(["git", *args]).decode("utf-8")


def changes(base, head):
    # NUL-delimited, untruncated, with both sides of renames. Only ordinary
    # edits get a pair of blob IDs eligible for a lighter check.
    raw = git("diff", "--raw", "--no-renames", "--no-abbrev", "-z", base, head, "--")
    fields = iter(raw.split("\0"))
    result = {}
    for header in fields:
        if header:
            old_mode, new_mode, old, new, status = header.split()
            regular = old_mode == ":100644" and new_mode == "100644" and status == "M"
            result[next(fields)] = (old, new) if regular else None
    return result


def patch_only(files):
    texts = {path: [git("cat-file", "blob", oid) for oid in files[path]]
             for path in (MANIFEST, LOCK)}
    versions = []
    for manifest, lock in zip(texts[MANIFEST], texts[LOCK]):
        package = tomllib.loads(manifest)["package"]
        entry, = (p for p in tomllib.loads(lock)["package"] if p["name"] == "litz-desktop")
        if package["name"] != entry["name"] or package["version"] != entry["version"]:
            return False
        versions.append(package["version"])
    old, new = versions
    parsed = re.fullmatch(r"([0-9]+\.[0-9]+)\.(0|[1-9][0-9]*)(-preview\.[1-9][0-9]{0,3})", old)
    if not parsed or new != f"{parsed[1]}.{int(parsed[2]) + 1}{parsed[3]}":
        return False
    # Compare the original bytes (including dependency versions and checksums).
    field = 'name = "litz-desktop"\nversion = "{}"\n'
    return all(before.replace(field.format(old), field.format(new), 1) == after
               for before, after in texts.values())


def small_ui(files, base, head):
    stats = git("diff", "--numstat", "--no-renames", base, head, "--", *files)
    lines = sum(int(n) for row in stats.splitlines() for n in row.split("\t")[:2])
    if not 0 < lines <= 160:
        return False
    # Inspect both revisions, including unchanged conditional blocks.
    return all(not RISK.search(git("cat-file", "blob", oid).replace("#[cfg(test)]", ""))
               for pair in files.values() for oid in pair)


def plan(base_sha, head="HEAD", branch=""):
    base, = git("merge-base", "--all", base_sha, head).split()
    files = changes(base, head)
    # START.md is bundled. PROTOCOL.md and brand assets are shared contracts.
    files = {p: ids for p, ids in files.items()
             if p not in {"README.md", "desktop/README.md", "selfhost/sync/README.md"}
             and not (p.startswith(("desktop/docs/", "docs/")) and p.endswith(".md"))
             and not (p.startswith(("desktop/docs/", "docs/screens/")) and p.endswith(".png"))}
    if not files:
        return "none", "Documentation only"
    if branch.startswith(("integration/", "candidate/", "preview/", "rc/")):
        return "full", "Integration or release candidate"
    paths = set(files)
    if paths - REGISTRATION == {MANIFEST, LOCK} and files[MANIFEST] and files[LOCK]:
        if patch_only(files):
            return "none", "Patch registration only. Verify both bundles on the final release commit."
    if (not branch.startswith("release/") and paths <= UI and len(paths) <= 3
            and all(files.values()) and small_ui(files, base, head)):
        return "windows", "Small desktop UI edit. Run the full Windows job."
    return "full", "Run both native jobs"


def pull_request_scope():
    try:
        return plan(os.environ["BASE_SHA"], branch=os.environ["GITHUB_HEAD_REF"])
    except (subprocess.CalledProcessError, KeyError, ValueError, TypeError, StopIteration):
        return "full", "Could not establish a safe reduced scope. Run both native jobs."


if __name__ == "__main__":
    scope, reason = pull_request_scope()
    print(reason)
    with open(os.environ["GITHUB_OUTPUT"], "a", encoding="utf-8") as output:
        print(f"scope={scope}", file=output)
    with open(os.environ["GITHUB_STEP_SUMMARY"], "a", encoding="utf-8") as summary:
        print(reason, file=summary)
