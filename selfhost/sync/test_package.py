"""Catch missing imports that a source checkout would otherwise supply."""

from pathlib import Path
import shutil
import subprocess
import sys
import tempfile
import unittest
from zipfile import ZipFile


class SyncPackaging(unittest.TestCase):
    def test_standalone_and_docker_runtime_include_grants(self):
        source = Path(__file__).resolve().parent
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            # CI mounts selfhost alone, so stage a fixture licence at the expected depth.
            (root / "LICENSE").write_text("test fixture\n", encoding="utf-8")
            staged = root / "selfhost" / "sync"
            staged.mkdir(parents=True)
            for name in ("package.py", "README.md", "PROTOCOL.md", "Dockerfile",
                         ".dockerignore", "compose.yaml", "requirements.txt",
                         "gunicorn.conf.py", "relay.py", "vault.py", "grants.py",
                         "__init__.py", "test_relay.py"):
                shutil.copyfile(source / name, staged / name)
            archive = root / "sync.zip"
            subprocess.run([sys.executable, "-I", "-B", str(staged / "package.py"), str(archive)],
                           cwd=root, check=True, capture_output=True, timeout=20)
            with ZipFile(archive) as bundle:
                runtime = root / "runtime"
                runtime.mkdir()
                allow = bundle.read("Litz-sync/.dockerignore").decode().splitlines()
                recipe = bundle.read("Litz-sync/Dockerfile").decode().splitlines()
                for instruction in recipe:
                    if instruction.startswith("COPY ") and instruction.endswith(" ./"):
                        for name in instruction.split()[1:-1]:
                            self.assertEqual(name, Path(name).name)
                            self.assertIn("!" + name, allow)
                            (runtime / name).write_bytes(bundle.read("Litz-sync/" + name))
                self.assertTrue((runtime / "grants.py").is_file())
            # -I -S plus this single directory rules out imports from the checkout.
            subprocess.run([sys.executable, "-I", "-S", "-B", "-c",
                            "import sys; sys.path.insert(0, '.'); import relay, vault, grants"],
                           cwd=runtime, check=True, capture_output=True, timeout=20)
