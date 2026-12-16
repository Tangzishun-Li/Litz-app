"""Offline reproductions for resets during a release download."""
import hashlib
import io
from pathlib import Path
import tempfile
import unittest
from unittest.mock import Mock

from fetch_baseline import fetch


class BaselineTest(unittest.TestCase):
    data = b"local-fixture"
    digest = hashlib.sha256(data).hexdigest()

    def setUp(self):
        folder = tempfile.TemporaryDirectory()
        self.addCleanup(folder.cleanup)
        self.dest = Path(folder.name) / "previous.apk"

    def response(self, data):
        stream = io.BytesIO(data)
        stream.headers = {"Content-Length": str(len(self.data))}
        return stream

    def test_reset_then_truncation_never_appends_two_files(self):
        interrupted = self.response(self.data)
        interrupted.read = Mock(side_effect=[b"partial", ConnectionResetError()])
        read = Mock(side_effect=[interrupted, self.response(b"cut"), self.response(self.data)])
        fetch("5.2.3", self.digest, self.dest, read, delay=Mock())
        self.assertEqual(read.call_count, 3)
        self.assertEqual(self.dest.read_bytes(), self.data)

    def test_preview_must_be_an_explicit_channel_under_the_project(self):
        download = Mock(return_value=self.response(self.data))
        for version in ("5.2.4-unknown", "../other", "5.2.4-reader/../../other", "5.2.4-music?foo"):
            with self.assertRaises(ValueError):
                fetch(version, self.digest, self.dest, download, delay=Mock())
        download.assert_not_called()
        fetch("5.2.4-interests", self.digest, self.dest, download, delay=Mock())
        request = download.call_args.args[0]
        self.assertEqual(request.full_url, "https://github.com/Tangzishun-Li/Litz-app/releases/"
                         "download/v5.2.4-interests/Litz-5.2.4-interests.apk")
        self.assertEqual(self.dest.read_bytes(), self.data)

    def test_repeated_disconnects_leave_no_installable_input(self):
        read = Mock(side_effect=ConnectionResetError())
        with self.assertRaises(ConnectionResetError):
            fetch("5.2.3", self.digest, self.dest, read, delay=Mock())
        self.assertEqual(read.call_count, 4)
        self.assertEqual(list(self.dest.parent.iterdir()), [])

    def test_complete_but_changed_input_fails_closed(self):
        read = Mock(return_value=self.response(self.data.upper()))
        with self.assertRaisesRegex(ValueError, "checksum"):
            fetch("5.2.3", self.digest, self.dest, read, delay=Mock())
        read.assert_called_once()
        self.assertFalse(self.dest.exists())


if __name__ == "__main__":
    unittest.main()
