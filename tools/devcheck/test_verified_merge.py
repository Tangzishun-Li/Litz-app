"""Synthetic merge proofs. No GitHub access or local credentials required."""

from __future__ import annotations

import importlib.util
import json
import os
import subprocess
import sys
import unittest
from pathlib import Path
from unittest.mock import patch


def _load_module():
    path = Path(__file__).resolve().with_name("verified_merge.py")
    spec = importlib.util.spec_from_file_location("devcheck_verified_merge_under_test", path)
    module = importlib.util.module_from_spec(spec)
    sys.modules[spec.name] = module
    spec.loader.exec_module(module)
    return module


proof = _load_module()
REPO = "example/project"
SHA, TREE, BASE, HEAD, OTHER = (digit * 40 for digit in "abcde")
TITLE = f"Litz proof v1 PR-7 base-{BASE} tree-{TREE}"
SUCCESS = {"status": "completed", "conclusion": "success"}


@patch.dict(os.environ, GH_TOKEN="synthetic")
class VerifiedMergeTests(unittest.TestCase):
    def setUp(self):
        self.git = f"{SHA} {TREE} {BASE} {HEAD}\n"
        self.pr = {
            "number": 7, "state": "closed", "draft": False,
            "merged_at": "2026-01-01T12:00:00Z", "merge_commit_sha": SHA,
            "base": {"repo": {"full_name": REPO}, "ref": "main", "sha": OTHER},
            "head": {"repo": {"full_name": REPO}, "ref": "topic", "sha": HEAD},
        }
        self.run = {
            **SUCCESS, "id": 83, "run_number": 5, "run_attempt": 2,
            "path": ".github/workflows/verify.yml", "event": "pull_request",
            "head_sha": HEAD, "head_branch": "topic", "pull_requests": [],
            "repository": {"full_name": REPO}, "head_repository": {"full_name": REPO},
        }
        self.older = dict(self.run, id=81, run_number=4, conclusion="skipped")
        self.runs = {"total_count": 2, "workflow_runs": [self.older, self.run]}
        self.step = {**SUCCESS, "name": "Confirm selected checks"}
        self.gate = {
            **SUCCESS, "name": TITLE, "run_id": 83, "run_attempt": 2,
            "head_sha": HEAD, "steps": [self.step],
        }
        self.unselected = dict(self.gate, name="Unselected suite", conclusion="skipped", steps=[])
        self.jobs = {"total_count": 2, "jobs": [self.gate, self.unselected]}
        mock = patch.object(subprocess, "check_output")
        self.cli = mock.start()
        self.addCleanup(mock.stop)

    def responses(self):
        return [self.git, json.dumps([self.pr]), json.dumps(self.runs), json.dumps(self.jobs)]

    def verify(self, responses=None):
        self.cli.reset_mock()
        self.cli.side_effect = self.responses() if responses is None else responses
        result = proof.verified_run(REPO, SHA, BASE, TREE)
        self.assertLessEqual(self.cli.call_count, 4)
        return result

    def reject(self, record, **fields):
        for key, value in fields.items():
            with self.subTest(key=key, value=value), patch.dict(record, {key: value}):
                self.assertIsNone(self.verify())

    def test_merged_pr_without_run_links_and_with_moving_base(self):
        self.assertEqual(83, self.verify())
        self.assertEqual([
            ("git", "--no-replace-objects", "show", "-s", "--format=%H %T %P", "HEAD"),
            ("gh", "api", "--method", "GET", f"repos/{REPO}/commits/{SHA}/pulls?per_page=100"),
            ("gh", "api", "--method", "GET", f"repos/{REPO}/actions/workflows/verify.yml/runs"
             f"?event=pull_request&head_sha={HEAD}&per_page=100"),
            ("gh", "api", "--method", "GET", f"repos/{REPO}/actions/runs/83/attempts/2/jobs?per_page=100"),
        ], [call.args[0] for call in self.cli.call_args_list])

    def test_head_must_be_that_exact_two_parent_merge(self):
        for result in (
            f"{SHA} {TREE} {BASE}", f"{self.git.strip()} {OTHER}",
            f"{OTHER} {TREE} {BASE} {HEAD}", f"{SHA} {OTHER} {BASE} {HEAD}",
            f"{SHA} {TREE} {HEAD} {BASE}", f"{SHA} {TREE} {BASE} {OTHER}",
        ):
            with self.subTest(result=result):
                self.git = result
                self.assertIsNone(self.verify())

    def test_requires_one_merged_same_repository_pr(self):
        self.reject(self.pr, draft=True, state="open", merged_at=None, merge_commit_sha=OTHER, number=True)
        self.reject(self.pr["head"], sha=OTHER, repo={"full_name": "fork/project"})
        self.reject(self.pr["base"], ref="other", repo={"full_name": "other/project"})
        for rows in ([], [self.pr, self.pr]):
            data = self.responses()
            data[1] = json.dumps(rows)
            self.assertIsNone(self.verify(data))

    def test_latest_run_only_even_if_older_one_succeeded(self):
        self.older["conclusion"] = "success"
        for conclusion in ("failure", "cancelled", "skipped", None):
            self.reject(self.run, conclusion=conclusion)
            self.assertEqual(3, self.cli.call_count, "must not fetch stale jobs")
        self.reject(self.run, status="in_progress", run_number=4, id=False, run_attempt=0)
        self.reject(self.runs, total_count=3)

    def test_reject_fork_wrong_workflow_head_or_pr_link(self):
        self.reject(self.run, path=".github/workflows/other.yml", event="push",
                    head_sha=OTHER, head_branch="other", repository={"full_name": "other/project"},
                    head_repository={"full_name": "fork/project"}, pull_requests=None)
        link = {"number": 7, "head": {"sha": HEAD}, "base": {"ref": "main"}}
        self.run["pull_requests"] = [link]
        self.assertEqual(83, self.verify())
        self.reject(link, number=8, head={"sha": OTHER}, base={"ref": "other"})

    def test_gate_and_step_require_exact_unique_success_in_current_attempt(self):
        for name in ("Verify", TITLE + " extra", TITLE.replace("PR-7", "PR-8"),
                     TITLE.replace(BASE, OTHER), TITLE.replace(TREE, OTHER)):
            self.reject(self.gate, name=name)
        self.reject(self.gate, status="queued", conclusion="skipped", run_attempt=1,
                    run_id=81, head_sha=OTHER, steps=[])
        self.reject(self.gate, steps=[self.step, self.step])
        self.reject(self.step, name="Confirm selected checks (copy)", status="queued", conclusion="skipped")
        self.reject(self.jobs, total_count=3, jobs=[self.gate, self.gate])
        self.reject(self.unselected, conclusion="failure")

    def test_missing_token_and_unexpected_api_data_fall_back(self):
        with patch.dict(os.environ, GH_TOKEN=""):
            self.assertIsNone(self.verify())
            self.cli.assert_not_called()
        for index, error in enumerate((FileNotFoundError(), subprocess.CalledProcessError(1, "gh"),
                                       subprocess.TimeoutExpired("gh", 15), "not json")):
            data = self.responses()
            data[index] = error
            self.assertIsNone(self.verify(data))
        for response in ("null", "[]", "{}", '{"total_count":1,"jobs":[null]}'):
            self.assertIsNone(self.verify([*self.responses()[:3], response]))

    def test_invalid_repository_or_object_id_never_reaches_github(self):
        for repo in ("", "owner/../other", "owner/repo?redirect", "not-a-repository"):
            self.assertIsNone(proof.verified_run(repo, SHA, BASE, TREE))
        self.cli.assert_not_called()
        self.git = f"{SHA} {TREE} {BASE} short"
        self.assertIsNone(self.verify())
        self.assertEqual(1, self.cli.call_count)


if __name__ == "__main__":
    unittest.main()
