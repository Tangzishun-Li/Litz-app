"""Exercise the release screenshot allowlist offline, without fetching CI artifacts."""
import hashlib
from pathlib import Path
from tempfile import TemporaryDirectory
import unittest
import zipfile

import release_gallery as gallery


class ReleaseGallery(unittest.TestCase):
    def test_reports_use_distinct_destinations_and_valid_screenshots(self):
        destinations = set()
        for files in gallery.REPORTS.values():
            for name in files.values():
                self.assertEqual(Path(name).name, name)
                self.assertNotIn(name, destinations)
                destinations.add(name)
                gallery.check_png(name, (gallery.ROOT / "docs" / "screens" / name).read_bytes())

    def test_computer_panel_uses_only_the_synthetic_android_17_fixture(self):
        self.assertEqual(
            [("report-music17", "cloud-fixtures/pc-actions.png")],
            [(report, source) for report, files in gallery.REPORTS.items()
             for source, destination in files.items() if destination == "pc-actions.png"],
        )

    def test_reused_archives_require_the_exact_report_and_image_path(self):
        png = (gallery.ROOT / "docs" / "screens" / "owned-widget.png").read_bytes()
        with TemporaryDirectory() as folder:
            report = Path(folder) / "fixture.zip"
            with zipfile.ZipFile(report, "w") as archive:
                archive.writestr("gallery/demo.png", png)
                archive.writestr("reader-gallery/demo.png", png[:-3])
            artifact = {
                "size_in_bytes": report.stat().st_size,
                "digest": "sha256:" + hashlib.sha256(report.read_bytes()).hexdigest(),
            }
            files = {"gallery/demo.png": "widget.png"}
            self.assertEqual({"widget.png": png}, gallery.gallery(report, artifact, files))
            with self.assertRaisesRegex(SystemExit, "checksum mismatch"):
                gallery.gallery(report, dict(artifact, digest="sha256:" + "0" * 64), files)
            with self.assertRaisesRegex(SystemExit, "Missing"):
                gallery.gallery(report, artifact, {"demo.png": "widget.png"})
            with self.assertRaisesRegex(SystemExit, "Incomplete"):
                gallery.gallery(report, artifact, {"reader-gallery/demo.png": "widget.png"})


if __name__ == "__main__":
    unittest.main()
