"""Build a source deployment archive from an explicit allowlist only."""

import argparse
from hashlib import sha256
from pathlib import Path
from zipfile import ZipFile, ZipInfo, ZIP_DEFLATED


FILES = ("README.md", "PROTOCOL.md", "Dockerfile", ".dockerignore", "compose.yaml",
         "requirements.txt", "gunicorn.conf.py", "relay.py", "vault.py", "grants.py",
         "__init__.py", "test_relay.py")


def package(destination):
    directory = Path(__file__).resolve().parent
    sources = [directory / name for name in FILES] + [directory.parents[1] / "LICENSE"]
    if any(source.is_symlink() or not source.is_file() for source in sources):
        raise ValueError("Missing or invalid deployment file")
    with ZipFile(destination, "x") as out:
        manifest = []
        for source in sources:
            data = source.read_bytes().replace(b"\r\n", b"\n")
            manifest.append(sha256(data).hexdigest() + "  " + source.name + "\n")
            out.writestr(ZipInfo("Litz-sync/" + source.name), data, compress_type=ZIP_DEFLATED)
        out.writestr(ZipInfo("Litz-sync/SHA256SUMS"), "".join(manifest))
    return sha256(Path(destination).read_bytes()).hexdigest()


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("destination", type=Path)
    print(package(parser.parse_args().destination))
