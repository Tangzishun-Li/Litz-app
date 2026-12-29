"""Synthetic scores, isolated files and local WSGI. No live subscriptions."""
from concurrent.futures import ProcessPoolExecutor, ThreadPoolExecutor
from copy import deepcopy
from datetime import date, datetime, timezone
import json
import multiprocessing
import os
from pathlib import Path
import stat
import tempfile
import unittest
from unittest.mock import Mock, patch

import radar_feedback as radar

OWNER = "a" * 64
OTHER = "b" * 64
REPO = "Example-Lab/Demo_2.0"
BASE = {
    "default": 6, "topics": ["图表", "写作", "音乐"],
    "feedback": [
        {"date": "2024-02-29", "topic": "图表", "rating": 3, "example": "demo/old"},
        {"topic": "图表", "signal": "like"},
    ],
    "explore_slots": [1, 3], "cycle_issues": 5, "extra": {"keep": ["unchanged"]},
}


def encoded(value):
    return json.dumps(value, ensure_ascii=False).encode()


def event_id(i):
    return f"00000000-0000-4000-8000-{i:012x}"


def read_request(**fields):
    return {"action": "read", "account": OWNER, "repo": REPO, **fields}


def rate_request(version, i=1, **change):
    return {**read_request(), "action": "rate", "version": version, "eventId": event_id(i),
            "topic": "图表", **(change or {"signal": "like"})}


def submit(folder, request):
    return radar.handle(folder, OWNER, encoded(request))


class RadarFeedbackTest(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.folder = Path(temp.name) / "radar"
        self.folder.mkdir()
        self.profile = self.folder / "profile.json"
        self.profile.write_bytes(encoded(dict(BASE, account=OWNER)))
        self.journal = self.folder / radar.JOURNAL
        self.hints = self.folder / "suggestions.json"

    def success(self, request=None):
        status, reply = submit(self.folder, request or read_request())
        self.assertEqual(200, status, reply)
        self.assertRegex(reply["version"], r"^[0-9a-f]{64}$")
        return reply

    def test_disabled_by_default_and_scoped_to_the_active_owner(self):
        self.profile.unlink()
        self.folder.rmdir()
        unavailable = (404, {"code": "radar_unavailable"})
        self.assertEqual(unavailable, submit(self.folder, read_request()))
        self.assertFalse(self.folder.exists())
        self.folder.mkdir()
        self.assertEqual(unavailable, submit(self.folder, read_request()))
        self.profile.write_bytes(encoded(BASE))
        self.assertEqual(unavailable, submit(self.folder, read_request()))
        self.profile.write_bytes(encoded(dict(BASE, account=OTHER)))
        mismatch = (409, {"code": "rss_account"})
        self.assertEqual(mismatch, submit(self.folder, read_request()))
        self.assertEqual(mismatch, submit(self.folder, read_request(account=OTHER)))
        self.assertFalse(self.journal.exists())

    def test_levels_suggestions_and_feedback_only_projection(self):
        original = deepcopy(BASE)
        self.assertEqual(BASE, radar.combined(self.folder, OWNER, BASE))
        self.hints.write_bytes(encoded({"account": OTHER, "repos": {REPO: "音乐"}}))
        self.assertEqual("", self.success()["suggested"])
        self.hints.write_bytes(encoded({"account": OWNER, "repos": {REPO.lower(): "音乐"}}))
        read = self.success()
        self.assertEqual({"schema", "account", "repo", "version", "levels", "suggested", "feedbackV2"}, set(read))
        self.assertIs(read["feedbackV2"], True)
        self.assertEqual((1, OWNER, REPO, "音乐"), tuple(read[k] for k in ("schema", "account", "repo", "suggested")))
        self.assertEqual({"图表": 4, "写作": 6, "音乐": 6}, read["levels"])
        self.assertFalse(self.journal.exists())
        sequence = [({"signal": "like"}, 5), ({"rating": 10}, 10), ({"signal": "like"}, 10),
                    ({"rating": 1}, 1), ({"signal": "dislike"}, 1), ({"rating": 7}, 7),
                    ({"signal": "dislike"}, 6)]
        prior = read
        for i, (change, expected) in enumerate(sequence):
            reply = self.success(rate_request(prior["version"], i, **change))
            self.assertEqual(set(read) | {"eventId", "topic", "rating", "previous"}, set(reply))
            self.assertEqual((event_id(i), "图表", prior["levels"]["图表"], expected),
                             tuple(reply[k] for k in ("eventId", "topic", "previous", "rating")))
            self.assertEqual(expected, reply["levels"]["图表"])
            self.assertEqual(6, reply["levels"]["音乐"])
            self.assertNotEqual(prior["version"], reply["version"])
            prior = reply
        self.assertEqual(prior["version"], self.success()["version"])
        with patch.object(radar, "_writer", side_effect=AssertionError("reader tried to lock")):
            self.profile.unlink()
            merged = radar.combined(self.folder, OWNER, BASE)
        additions = merged["feedback"][len(BASE["feedback"]):]
        self.assertEqual(len(sequence), len(additions))
        for (change, _), item in zip(sequence, additions):
            day = date.fromisoformat(item["date"])
            self.assertEqual({"topic": "图表", "example": REPO, "date": day.isoformat(), **change}, item)
        self.assertEqual(dict(BASE, feedback=BASE["feedback"] + additions), merged)
        merged["extra"]["keep"].clear()
        self.assertEqual(original, BASE)

    def test_lost_reply_replay_collision_stale_version_and_delayed_retry(self):
        first = rate_request(self.success()["version"])
        reply = self.success(first)
        start = self.journal.read_bytes()
        self.assertEqual(reply, self.success(dict(reversed(list(first.items())))))
        conflict = (409, {"code": "radar_conflict"})
        for stale in (dict(first, signal="dislike"), dict(first, eventId=event_id(2)),
                      dict(first, repo="demo/other"), dict(first, version=reply["version"])):
            self.assertEqual(conflict, submit(self.folder, stale))
        self.assertEqual(start, self.journal.read_bytes())
        newer = rate_request(reply["version"], 2, signal="dislike")
        self.success(newer)
        self.assertEqual(conflict, submit(self.folder, first))
        self.profile.write_bytes(encoded(dict(BASE, account=OWNER, default=8)))
        self.assertEqual(conflict, submit(self.folder, newer))
        self.assertEqual(2, len(json.loads(self.journal.read_bytes())["events"]))

    def test_account_changed_before_commit_after_commit_or_during_read(self):
        mismatch = (409, {"code": "rss_account"})
        read = encoded(read_request())
        write = encoded(rate_request(self.success()["version"]))
        for callback in (Mock(side_effect=[OWNER, OTHER]), Mock(side_effect=OSError("synthetic"))):
            self.assertEqual(mismatch, radar.handle(self.folder, OWNER, write, current=callback))
            self.assertFalse(self.journal.exists())
            self.assertFalse(list(self.folder.glob(".pending-*")))
        self.assertEqual(mismatch, radar.handle(self.folder, OWNER, read, current=Mock(side_effect=[OWNER, OTHER])))
        # A commit already made for the old owner cannot produce a receipt for the new owner.
        self.assertEqual(mismatch, radar.handle(self.folder, OWNER, write, current=Mock(side_effect=[OWNER, OWNER, OTHER])))
        self.profile.write_bytes(encoded(dict(BASE, account=OTHER)))
        self.assertEqual(mismatch, radar.handle(self.folder, OTHER, encoded(read_request(account=OTHER))))
        with self.assertRaisesRegex(ValueError, "^radar feedback unavailable$"):
            radar.combined(self.folder, OTHER, BASE)
        self.assertEqual(1, len(json.loads(self.journal.read_bytes())["events"]))

    def test_profile_rotation_during_read_and_write_rejects_stale_state(self):
        request = rate_request(self.success()["version"])
        original = radar._suggestion

        def rotate(folder, account, repo, levels):
            self.profile.write_bytes(encoded(dict(BASE, account=OTHER)))
            return original(folder, account, repo, levels)

        with patch.object(radar, "_suggestion", side_effect=rotate):
            for body in (read_request(), request):
                self.profile.write_bytes(encoded(dict(BASE, account=OWNER)))
                self.assertEqual((409, {"code": "rss_account"}), submit(self.folder, body))
                self.assertFalse(self.journal.exists())

    def test_read_only_consumer_observes_whole_snapshots_and_local_calendar_day(self):
        before = self.success(rate_request(self.success()["version"]))
        original = radar.combined(self.folder, OWNER, BASE)
        replace = os.replace

        def inspect_pending(source, target):
            self.assertEqual(original, radar.combined(self.folder, OWNER, BASE))
            replace(source, target)
            self.assertEqual(1 + len(original["feedback"]), len(radar.combined(self.folder, OWNER, BASE)["feedback"]))

        request = rate_request(before["version"], 2, topic="写作", signal="dislike")
        instant = datetime(2024, 2, 28, 16, 0, tzinfo=timezone.utc)
        with patch.object(radar.os, "replace", side_effect=inspect_pending), patch.object(radar, "datetime") as clock:
            clock.now.side_effect = instant.astimezone
            receipt = self.success(request)
        self.assertEqual(receipt, self.success(request))
        result = radar.combined(self.folder, OWNER, BASE)
        self.assertEqual("2024-02-29", result["feedback"][-1]["date"])
        self.assertEqual(5, receipt["levels"]["写作"])

    def test_strict_request_types_reject_ambiguous_fields_and_repo_paths(self):
        valid = rate_request(self.success()["version"])
        cases = [b"\xff", b"[]", b'{"action":"read","action":"rate"}', b" " * 4097,
                 encoded(read_request(topic="写作")), encoded(dict(valid, action="delete")),
                 encoded(dict(valid, rating=2)), encoded(dict(valid, signal="other")),
                 encoded(dict(valid, version="A" * 64)), encoded(dict(valid, topic="unknown")),
                 encoded(dict(valid, eventId=event_id(15).upper())),
                 encoded(dict(valid, eventId=event_id(1).replace("-4000-", "-1000-"))),
                 encoded(dict(valid, note="synthetic-only"))]
        for value in [True, False, 0, 11, 6.0, "6", [], None]:
            cases.append(encoded(rate_request(valid["version"], rating=value)))
        for repo in ["bad--owner/item", "foo/.", "foo/..", "owner/repo.git", "a/b/x",
                     "a/b?q=test", "a/b\n", "a//b", "../b", {}, "a/" + "z" * 101]:
            cases.append(encoded(read_request(repo=repo)))
        for body in cases:
            self.assertEqual((400, {"code": "radar_request"}), radar.handle(self.folder, OWNER, body))
        self.assertFalse(self.journal.exists())

    def test_malformed_state_never_resets_prior_feedback_or_exposes_input(self):
        valid = self.success(rate_request(self.success()["version"]))
        write = rate_request(valid["version"], 2)
        data = json.loads(self.journal.read_bytes())
        data["events"][0]["signal"] = "dislike"
        damaged = [encoded(data), b'{"private":"synthetic-only"', b"{}", b"x" * (radar.MAX_JOURNAL + 1)]
        for raw in damaged:
            self.journal.write_bytes(raw)
            self.assertEqual((503, {"code": "radar_unavailable"}), submit(self.folder, write))
            with self.assertRaisesRegex(ValueError, "^radar feedback unavailable$"):
                radar.combined(self.folder, OWNER, BASE)
            self.assertEqual(raw, self.journal.read_bytes())

    def test_invalid_profile_and_failed_replace_leave_the_journal_intact(self):
        valid = self.success(rate_request(self.success()["version"]))
        write = rate_request(valid["version"], 2)
        saved = self.journal.read_bytes()
        original = self.profile.read_bytes()
        for bad in ({"topics": []}, {"topics": ["a", "a"]}, {"topics": [str(i) for i in range(65)]},
                    {"default": True}, {"feedback": [{"topic": "音乐", "signal": "unknown"}]}):
            self.profile.write_bytes(encoded(dict(BASE, account=OWNER, **bad)))
            self.assertEqual((503, {"code": "radar_unavailable"}), submit(self.folder, write))
        self.profile.write_bytes(original)
        with patch.object(radar.os, "replace", side_effect=OSError("synthetic-only")):
            self.assertEqual((503, {"code": "radar_unavailable"}), submit(self.folder, write))
        with patch.object(radar, "MAX_EVENTS", 1):
            self.assertEqual((503, {"code": "radar_unavailable"}), submit(self.folder, write))
        self.assertFalse(list(self.folder.glob(".pending-*")))
        self.assertEqual(saved, self.journal.read_bytes())

    def test_threads_and_independent_workers_serialize_writes(self):
        first = rate_request(self.success()["version"])
        with ThreadPoolExecutor(max_workers=5) as pool:
            replies = list(pool.map(submit, [self.folder] * 8, [first] * 8))
        self.assertTrue(all(response == replies[0] for response in replies))
        self.assertEqual(200, replies[0][0])
        version = replies[0][1]["version"]
        with ProcessPoolExecutor(max_workers=3, mp_context=multiprocessing.get_context("spawn")) as pool:
            writes = [rate_request(version, i) for i in range(2, 8)]
            statuses = [status for status, _ in pool.map(submit, [self.folder] * len(writes), writes)]
        self.assertEqual([200] + [409] * 5, sorted(statuses))
        self.assertEqual(2, len(json.loads(self.journal.read_bytes())["events"]))
        self.assertEqual(6, self.success()["levels"]["图表"])

    @unittest.skipUnless(os.name == "posix", "POSIX setgid and filesystem modes")
    def test_posix_setgid_group_read_only_and_no_symlinks(self):
        self.folder.chmod(0o2750)
        mask = os.umask(0o077)
        try:
            self.success(rate_request(self.success()["version"]))
        finally:
            os.umask(mask)
        self.assertEqual(0o640, stat.S_IMODE(self.journal.stat().st_mode))
        self.assertEqual(self.folder.stat().st_gid, self.journal.stat().st_gid)
        self.assertEqual(0o600, stat.S_IMODE((self.folder / ".writer.lock").stat().st_mode))
        source = self.journal.rename(self.folder / "original")
        self.journal.symlink_to(source)
        self.assertEqual((503, {"code": "radar_unavailable"}), submit(self.folder, read_request()))
        with self.assertRaises(ValueError):
            radar.combined(self.folder, OWNER, BASE)


class SignedRadarGatewayTest(unittest.TestCase):
    def test_only_the_signed_edge_post_reaches_local_feedback(self):
        import test_gateway
        server = test_gateway.ServerTest()
        self.addCleanup(server.doCleanups)
        server.setUp()
        path = "/rss/radar"
        data = read_request()
        self.assertEqual(401, server.send("/pulse-edge" + path, "POST", encoded(data))[0])
        self.assertEqual(401, server.api(path, data)[0])
        server.activate()
        self.assertEqual(404, server.api(path, data, hub=True)[0])
        self.assertEqual(405, server.api(path)[0])
        self.assertEqual(404, server.api(path, data)[0])
        folder = server.root / "radar"
        folder.mkdir()
        (folder / "profile.json").write_bytes(encoded(dict(BASE, account=OWNER)))
        with patch.object(server.app.feeds, "settings", return_value=({}, OWNER)), \
                patch.object(server.app.feeds, "route", side_effect=AssertionError("unexpected RSS request")):
            self.assertEqual(409, server.api(path, read_request(account=OTHER))[0])
            status, raw = server.api(path, data)
            self.assertEqual(200, status)
            version = json.loads(raw)["version"]
            change = rate_request(version, signal="dislike")
            receipt = server.api(path, change)
            self.assertEqual(200, receipt[0])
            self.assertEqual(3, json.loads(receipt[1])["rating"])
            self.assertEqual(receipt, server.api(path, change))
            self.assertEqual(1, len(json.loads((folder / radar.JOURNAL).read_bytes())["events"]))


if __name__ == "__main__":
    unittest.main()
