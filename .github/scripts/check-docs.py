"""Check local references and screenshot metadata. Never fetch a link or log a URL."""
from pathlib import Path
import re
import struct
from urllib.parse import unquote, urlsplit

root = Path(__file__).resolve().parents[2]
docs = root / "docs"
screens = docs / "screens"
references = 0
for document in [root / "README.md", *docs.rglob("*.md"), root / "AGENTS.md", root / "selfhost/fnos/README.md"]:
    for line, content in enumerate(document.read_text(encoding="utf-8").splitlines(), 1):
        for raw in re.findall(r'(?:\]\(|(?:href|src)=")([^)"\s]+)', content):
            url = urlsplit(raw)
            if url.scheme or url.netloc or not url.path:
                continue
            target = (document.parent / unquote(url.path)).resolve()
            if not target.is_relative_to(root) or not target.exists():
                raise SystemExit(f"Broken local reference in {document.name}, line {line}")
            references += 1

pictures = 0
for picture in screens.glob("*.png"):
    if picture.is_symlink() or not picture.is_file() or picture.stat().st_size > 16 << 20:
        raise SystemExit("Unexpected screenshot file")
    data = picture.read_bytes()
    if not data.startswith(b"\x89PNG\r\n\x1a\n"):
        raise SystemExit("Missing PNG signature")
    pos = 8
    chunks = []
    while pos + 12 <= len(data):
        count, kind = struct.unpack(">I4s",data[pos:pos+8])
        if kind in (b"eXIf", b"tEXt", b"zTXt", b"iTXt"):
            raise SystemExit("Remove metadata from the screenshot before publication")
        chunks.append(kind)
        pos += 12 + count
    if pos != len(data) or chunks[:1] != [b"IHDR"] or chunks[-1:] != [b"IEND"] or b"IDAT" not in chunks:
        raise SystemExit("Incomplete PNG file in the gallery")
    pictures += 1
if not references or not pictures:
    raise SystemExit("Missing documentation or gallery")
print(f"Verified {references} local references and checked metadata on {pictures} screenshots.")
