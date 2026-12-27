"""Read-only check for a PR run that already verified this exact main merge."""

from __future__ import annotations

import json
import os
import re
import subprocess


def _read(*args: str) -> str:
    return subprocess.check_output(
        args, stderr=subprocess.PIPE, encoding="utf-8", timeout=15
    )


def _get(repo: str, path: str):
    return json.loads(_read("gh", "api", "--method", "GET", f"repos/{repo}/{path}"))


def _items(page: dict, key: str) -> list:
    # Never decide uniqueness or recency from a partial page.
    items = page[key]
    if not isinstance(items, list) or _positive(page["total_count"]) != len(items):
        raise ValueError("Incomplete Actions response")
    return items


def _positive(value: int) -> int:
    if type(value) is not int or value <= 0:
        raise ValueError("Expected a positive identifier")
    return value


def _success(record: dict) -> bool:
    return record["status"] == "completed" and record["conclusion"] == "success"


def verified_run(repo: str, sha: str, before: str, tree: str) -> int | None:
    """Return the proven run ID, or None so the caller runs its usual checks."""
    try:
        if not os.environ.get("GH_TOKEN"):
            return None
        if not re.fullmatch(r"[\w-]+/[\w-][\w.-]*", repo, re.ASCII):
            return None
        commit, actual_tree, first, head = _read(
            "git", "--no-replace-objects", "show", "-s", "--format=%H %T %P", "HEAD"
        ).split()
        if (commit, actual_tree, first) != (sha, tree, before):
            return None
        if not all(re.fullmatch("[0-9a-f]{40}", oid) for oid in (sha, tree, before, head)):
            return None

        pr, = _get(repo, f"commits/{sha}/pulls?per_page=100")
        number = _positive(pr["number"])
        if (
            pr["state"] != "closed" or pr["draft"] is not False
            or not isinstance(pr["merged_at"], str) or not pr["merged_at"]
            or pr["merge_commit_sha"] != sha
            or pr["base"]["repo"]["full_name"] != repo or pr["base"]["ref"] != "main"
            or pr["head"]["repo"]["full_name"] != repo or pr["head"]["sha"] != head
            or not isinstance(pr["head"]["ref"], str) or not pr["head"]["ref"]
        ):
            return None

        page = _get(repo, "actions/workflows/verify.yml/runs"
                    f"?event=pull_request&head_sha={head}&per_page=100")
        # Choose before checking success. A newer cancellation invalidates an older pass.
        runs = _items(page, "workflow_runs")
        run = max(runs, key=lambda row: _positive(row["run_number"]))
        if (
            not _success(run) or run["event"] != "pull_request"
            or run["path"] != ".github/workflows/verify.yml"
            or run["repository"]["full_name"] != repo or run["head_repository"]["full_name"] != repo
            or run["head_sha"] != head or run["head_branch"] != pr["head"]["ref"]
            or sum(row["run_number"] == run["run_number"] for row in runs) != 1
        ):
            return None
        # GitHub may clear the PR association after merging. The gate below
        # still binds the PR number and original base, even if base.sha moved.
        if run["pull_requests"] != []:
            link, = run["pull_requests"]
            if (
                _positive(link["number"]) != number or link["head"]["sha"] != head
                or link["base"]["ref"] != "main"
            ):
                return None

        run_id = _positive(run["id"])
        attempt = _positive(run["run_attempt"])
        page = _get(repo, f"actions/runs/{run_id}/attempts/{attempt}/jobs?per_page=100")
        jobs = _items(page, "jobs")
        for job in jobs:
            if (
                _positive(job["run_id"]) != run_id or _positive(job["run_attempt"]) != attempt
                or job["head_sha"] != head
                or job["status"] != "completed" or job["conclusion"] not in ("success", "skipped")
            ):
                return None
        gate, = (job for job in jobs if job["name"].startswith("Litz proof "))
        expected = f"Litz proof v1 PR-{number} base-{before} tree-{tree}"
        if gate["name"] != expected or not _success(gate):
            return None
        step, = (s for s in gate["steps"] if s["name"] == "Confirm selected checks")
        return run_id if _success(step) else None
    except Exception:
        # An unavailable or unreadable proof must always cause fresh checks.
        return None
