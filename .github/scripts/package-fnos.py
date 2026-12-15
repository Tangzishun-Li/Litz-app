"""Build a deterministic, allowlisted Docker starter kit with no local configuration."""
import hashlib
import os
from pathlib import Path
import re
import zipfile

ROOT = Path(__file__).resolve().parents[2]
NAS = ROOT / "selfhost" / "fnos"
FILES = ("README.md", "env.example", "compose.yaml", "receiver.py", "inventory.py", "playback_code.py",
         "listen.yaml", "client.toml", "relay/Caddyfile", "relay/compose.yaml",
         "relay/server.toml", "relay/setup.sh", "LICENSE")


def build(version, path):
    if not re.fullmatch(r"5(?:\.[0-9]+){1,2}", version):
        raise ValueError("The release kit must use the same 5.x or 5.x.y version as Litz")
    target = path / ("Litz-" + version + "-fnOS.zip")
    payload = {}
    for name in FILES:
        source = (ROOT if name == "LICENSE" else NAS) / name
        assert source.is_file() and not source.is_symlink() and source.stat().st_size < (1 << 20)
        data = source.read_bytes()
        if name == "README.md":
            url = f"https://github.com/Tangzishun-Li/Litz-app/blob/v{version}/docs/server.md"
            data = data.replace(b"../../docs/server.md", url.encode())
        payload["Litz-fnOS/" + name] = data
    with zipfile.ZipFile(target, "w") as package:
        for name, data in payload.items():
            info = zipfile.ZipInfo(name, date_time=(2026, 1, 1, 0, 0, 0))
            info.create_system = 3
            info.external_attr = (0o100755 if name.endswith(".sh") else 0o100644) << 16
            package.writestr(info, data, compress_type=zipfile.ZIP_DEFLATED)
    with zipfile.ZipFile(target) as package:
        assert package.namelist() == list(payload)
        for key, data in payload.items():
            assert package.read(key) == data
    return target


if __name__ == "__main__":
    version, = re.findall(r'versionName = if \(migrationFile == null\) "([\d.]+)"', (ROOT/"app/build.gradle.kts").read_text())
    directory = ROOT/"out"/"fnos"
    directory.mkdir(parents=True, exist_ok=True)
    kit = build(version, directory)
    sha = hashlib.sha256(kit.read_bytes()).hexdigest()
    (directory/"SHA256SUMS").write_text(f"{sha}  {kit.name}\n")
    (directory/"commit.txt").write_text(os.environ["GITHUB_SHA"] + "\n")
    print(f"{kit.name} • {len(FILES)} public files • {sha}")
