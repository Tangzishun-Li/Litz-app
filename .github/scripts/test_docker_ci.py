"""Offline regression checks. Never call the host Docker client."""
import os
from pathlib import Path
from subprocess import CompletedProcess
import tempfile
import unittest
from unittest.mock import patch

import docker_ci


class DockerChecks(unittest.TestCase):
    def setUp(self):
        root = Path(self.enterContext(tempfile.TemporaryDirectory()))
        self.env = root / "job.env"
        self.enterContext(patch.dict(os.environ, RUNNER_TEMP=str(root), GITHUB_ENV=str(self.env),
                                     DOCKER_CONFIG="original"))
        self.pull = self.enterContext(patch("docker_ci.subprocess.run"))
        self.pause = self.enterContext(patch("docker_ci.time.sleep"))
        self.output = self.enterContext(patch("docker_ci.print"))

    def test_isolated_per_job_and_only_retry_pull(self):
        ok = CompletedProcess([], 0)
        self.pull.side_effect = [CompletedProcess([], 1, stderr="429 Too Many Requests"), ok, ok]
        docker_ci.prepare(["python:3.12-slim"])
        docker_ci.prepare(["caddy:2-alpine"])
        configs = [line.removeprefix("DOCKER_CONFIG=") for line in self.env.read_text().splitlines()]
        self.assertEqual(2, len(set(configs)))
        for config in configs:
            self.assertEqual(self.env.parent, Path(config).parent)
            self.assertFalse(list(Path(config).iterdir()))
        self.assertEqual("original", os.environ["DOCKER_CONFIG"])
        self.pause.assert_called_once()
        for call, config, image in zip(self.pull.call_args_list, [configs[0], configs[0], configs[1]],
                                       ["python:3.12-slim"] * 2 + ["caddy:2-alpine"], strict=True):
            self.assertEqual(["docker", "pull", "--quiet", image], call.args[0])
            self.assertEqual(config, call.kwargs["env"]["DOCKER_CONFIG"])

    def test_permanent_errors_fail_once_and_transient_retries_stop(self):
        for reason, attempts in [("manifest unknown", 1), ("unauthorized", 1),
                                 ("too many failed login attempts", 3), ("TLS handshake timeout", 3)]:
            with self.subTest(reason=reason):
                self.pull.reset_mock()
                self.pull.return_value = CompletedProcess([], 1, stderr=reason + " private diagnostic")
                with self.assertRaises(SystemExit) as failure:
                    docker_ci.prepare(["python:3.12-slim"])
                self.assertNotIn("private diagnostic", str(failure.exception))
                self.assertNotIn("private diagnostic", str(self.output.call_args_list))
                self.assertEqual(attempts, self.pull.call_count)


if __name__ == "__main__":
    unittest.main()
