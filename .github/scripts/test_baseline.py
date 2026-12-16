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
