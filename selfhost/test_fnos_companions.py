"""Synthetic tag bytes and local temporary files only. No media service required."""
import hashlib
import io
import json
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch
import zlib

from fnos import companions, receiver


def pixel():
    def chunk(kind, data):
        return len(data).to_bytes(4, "big") + kind + data + zlib.crc32(kind + data).to_bytes(4, "big")
    header = bytes.fromhex("00000001 00000001 08 02 00 00 00")
    return (b"\x89PNG\r\n\x1a\n" + chunk(b"IHDR", header)
            + chunk(b"IDAT", zlib.compress(bytes(4))) + chunk(b"IEND", b""))


def tagged_mp3():
    def frame(name, content):
        return name + len(content).to_bytes(4, "big") + b"\0\0" + content
    tags = (frame(b"USLT", b"\x03eng\0[00:01.00]fixture")
            + frame(b"APIC", b"\x00image/jpeg\0\x03\0" + pixel()))
    size = bytes((len(tags) >> i) & 127 for i in (21, 14, 7, 0))
    return b"ID3\x03\0\0" + size + tags + (bytes.fromhex("ff fb 94 00") + bytes(380)) * 500


class CompanionFiles(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.library = Path(temp.name) / "library"
        self.local = Path(temp.name) / "companions"
        self.library.mkdir()
        self.local.mkdir()
        local = patch.object(companions, "LOCAL", self.local)
        local.start()
        self.addCleanup(local.stop)
        self.track = dict(key="ab" * 12, artist="A", name="B", source="netease", id="17", duration=12)
        self.path = self.library / ("A - B [" + self.track["key"][:12] + "].mp3")

    def existing(self):
        status = {}
        with patch.object(receiver.client, "open", side_effect=AssertionError("duplicate download")):
            result = receiver.receive(self.track, self.library, companion_status=status)
        self.assertEqual(("exists", self.path.stat().st_size), result)
        return status

    def test_signed_audio_bytes_and_filename_preserved_across_retry(self):
        audio = tagged_mp3()
        (self.local / (self.track["key"] + ".txt")).write_bytes(b"fallback")
        response = io.BytesIO(audio + hashlib.sha256(audio).digest())
        response.status, response.headers = 200, {"Content-Type": receiver.ACCOUNT_MIME}
        status = {}
        with patch.object(receiver.client, "open", return_value=response) as fetch:
            result = receiver.receive(self.track, self.library, delivery=object(), companion_status=status)
        self.assertEqual(1, fetch.call_count)
        self.assertEqual(("saved", len(audio)), result)
        self.assertEqual(dict(lyrics="saved", cover="saved"), status)
        self.assertEqual(audio, self.path.read_bytes())
        self.assertEqual(pixel(), self.path.with_suffix(".png").read_bytes())
        self.assertEqual(b"[00:01.00]fixture", self.path.with_suffix(".lrc").read_bytes())
        self.path.with_suffix(".lrc").write_bytes(b"[00:02]edited")
        self.assertEqual(dict(lyrics="exists", cover="exists"), self.existing())
        self.assertEqual(b"[00:02]edited", self.path.with_suffix(".lrc").read_bytes())
        self.assertFalse(list(self.library.glob("*.part")))

    def test_flac_comment_and_picture(self):
        def block(kind, data):
            return bytes([kind]) + len(data).to_bytes(3, "big") + data
        entry = b"LYRICS=fixture"
        tags = bytes(4) + (1).to_bytes(4, "little") + len(entry).to_bytes(4, "little") + entry
        art = (3).to_bytes(4, "big") + bytes(24) + len(pixel()).to_bytes(4, "big") + pixel()
        audio = b"fLaC" + block(0, bytes(34)) + block(4, tags) + block(134, art) + bytes(1024)
        self.path = self.path.with_suffix(".flac")
        self.path.write_bytes(audio)
        self.assertEqual(dict(lyrics="saved", cover="saved"), self.existing())
        self.assertEqual(b"fixture", self.path.with_suffix(".txt").read_bytes())
        self.assertEqual(pixel(), self.path.with_suffix(".png").read_bytes())
        self.assertEqual(audio, self.path.read_bytes())

    def test_m4a_skips_media_and_reads_only_ilst(self):
        def atom(kind, data):
            return (8 + len(data)).to_bytes(4, "big") + kind + data
        lyrics = atom(b"\xa9lyr", atom(b"data", b"\0\0\0\1" + bytes(4) + b"fixture"))
        cover = atom(b"covr", atom(b"data", b"\0\0\0\x0e" + bytes(4) + pixel()))
        meta = atom(b"meta", bytes(4) + atom(b"ilst", lyrics + cover))
        audio = atom(b"ftyp", b"M4A ") + atom(b"mdat", bytes(1024)) + atom(b"moov", atom(b"udta", meta))
        self.path = self.path.with_suffix(".m4a")
        self.path.write_bytes(audio)
        self.assertEqual(dict(lyrics="saved", cover="saved"), self.existing())
        self.assertEqual(b"fixture", self.path.with_suffix(".txt").read_bytes())
        self.assertEqual(pixel(), self.path.with_suffix(".png").read_bytes())

    def test_only_exact_key_and_regular_bounded_inputs(self):
        self.path.write_bytes(b"\xff\xfb" + bytes(1024))
        (self.local / (self.track["key"][:12] + ".txt")).write_bytes(b"unrelated")
        self.assertEqual(dict(lyrics="missing", cover="missing"), self.existing())
        source = self.local / (self.track["key"] + ".txt")
        source.write_bytes(b"x" * (companions.LIMIT["lyrics"] + 1))
        (self.local / (self.track["key"] + ".jpg")).write_bytes(pixel())
        self.assertEqual(dict(lyrics="failed", cover="saved"), self.existing())
        source.unlink()
        outside = self.library.parent / "outside.txt"
        outside.write_bytes(b"not for import")
        source.symlink_to(outside)
        self.assertEqual(dict(lyrics="failed", cover="exists"), self.existing())
        source.unlink()
        source.hardlink_to(outside)
        self.assertEqual(dict(lyrics="failed", cover="exists"), self.existing())
        source.unlink()
        self.assertFalse(self.path.with_suffix(".txt").exists())
        source.write_bytes(b"fixture")
        link = self.path.with_suffix(".txt")
        link.symlink_to(source)
        self.assertEqual(dict(lyrics="failed", cover="exists"), self.existing())
        self.assertTrue(link.is_symlink())
        self.assertEqual(b"fixture", source.read_bytes())

    def test_local_write_failure_is_independent_and_retry_only_fills_the_gap(self):
        self.path.write_bytes(b"\xff\xfb" + bytes(1024))
        (self.local / (self.track["key"] + ".lrc")).write_bytes("[00:01]样本".encode("utf-16"))
        (self.local / (self.track["key"] + ".png")).write_bytes(pixel())
        link = companions.os.link

        def fail_lyrics(source, target, **kwargs):
            if target.endswith(".lrc"):
                raise OSError("fixture")
            return link(source, target, **kwargs)

        with patch.object(companions.os, "link", side_effect=fail_lyrics):
            self.assertEqual(dict(lyrics="failed", cover="saved"), self.existing())
        self.assertFalse(list(self.library.glob("*.part")))
        self.assertEqual(dict(lyrics="saved", cover="exists"), self.existing())
        self.assertEqual("[00:01]样本".encode(), self.path.with_suffix(".lrc").read_bytes())

    def test_receipt_only_includes_negotiated_states(self):
        self.path.write_bytes(tagged_mp3())
        receive = receiver.receive
        for negotiated in (False, True):
            claim = dict(track=self.track, job="a"*24, lease="b"*32)
            if negotiated:
                claim["companions"] = True
            with patch.object(receiver, "call", return_value=claim) as call, \
                    patch.object(receiver, "receive", side_effect=lambda item, **kw: receive(item, self.library, **kw)), \
                    patch.object(receiver.client, "open", side_effect=AssertionError("duplicate download")):
                receiver.cycle("token", self.library)
            self.assertIs(True, call.call_args.args[1]["companions"])
            pending = self.library / "receipt.json"
            expected = dict(job=claim["job"], lease=claim["lease"], detail="exists", bytes=self.path.stat().st_size)
            if negotiated:
                expected.update(lyrics="exists", cover="exists")
            self.assertEqual(expected, json.loads(pending.read_text()))
            pending.unlink()
