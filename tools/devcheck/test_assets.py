"""Reject invalid images even when they have a valid Android filename."""
from pathlib import Path
from tempfile import TemporaryDirectory
import unittest
from xml.etree import ElementTree

from check import check_asset


class ResourceTest(unittest.TestCase):
    def test_invalid_names_and_headers(self):
        with TemporaryDirectory() as folder:
            for name in ("Upper.png", "thumbnail.JPG", "blank.webp", "icon.png",
                         "corrupt.jpg", "bad-name.xml", "empty.ttf"):
                with self.subTest(name=name):
                    path = Path(folder) / name
                    path.write_bytes(b"" if name.startswith("empty") else b"not an asset")
                    with self.assertRaises(ValueError):
                        check_asset(path)

    def test_xml(self):
        with TemporaryDirectory() as folder:
            path = Path(folder) / "layout.xml"
            path.write_bytes(b"<resources />")
            check_asset(path)
            path.write_bytes(b"<resources>")
            with self.assertRaises(ElementTree.ParseError):
                check_asset(path)


if __name__ == "__main__":
    unittest.main()
