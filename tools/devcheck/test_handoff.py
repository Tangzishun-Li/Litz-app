"""离线回执判定测试。

合成 JSON 样例（本人定义，纯合成数据：不含真实账号、服务地址、密钥、私有配置或个人路径）。
输入契约与判定规则见 handoff.py 头部；下方是一个合法样例，所有 `a/b/c` 候选、角色、请求号与
回执文字均为测试自造，时间固定为 2026-12-25T10:00:00+08:00，便于离线、可重复测试：

{
  "now": "2026-12-25T10:00:00+08:00",
  "stale_minutes": 5,
  "expire_minutes": 30,
  "tasks": [
    {
      "id": "T4",
      "title": "合成回执样例",
      "role": "客户端开发",
      "candidate_sha": "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
      "dispatched_at": "2026-12-25T09:58:00+08:00",
      "accepted": {"at": "2026-12-25T09:58:05+08:00", "delivery": "admitted_submitted", "request_id": "req-synthetic-1"},
      "replies": [
        {
          "at": "2026-12-25T09:59:00+08:00",
          "candidate_sha": "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
          "kind": "ack",
          "text": "合成回复：已接手"
        }
      ],
      "build": {
        "status": "running",
        "candidate_sha": "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
        "updated_at": "2026-12-25T09:59:30+08:00",
        "run_id": "synthetic-run-1"
      },
      "checks": [
        {
          "name": "unit",
          "status": "passed",
          "candidate_sha": "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
          "at": "2026-12-25T09:59:20+08:00"
        }
      ]
    }
  ]
}

测试命令：python -B tools/devcheck/test_handoff.py
"""
import json
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
import handoff  # noqa: E402


NOW = "2026-12-25T10:00:00+08:00"
CAND = "a" * 40
OLD_CAND = "c" * 40
LATEST = "b" * 40
ROLE = "客户端开发"
ROLE_DATA = "服务与数据"


def make_task(**overrides):
    task = {
        "id": "T4",
        "title": "合成任务",
        "role": ROLE,
        "candidate_sha": CAND,
        "dispatched_at": "2026-12-25T09:58:00+08:00",
        "accepted": {
            "at": "2026-12-25T09:58:05+08:00",
            "delivery": "admitted_submitted",
            "request_id": "req-synthetic-1",
        },
    }
    task.update(overrides)
    return task


def make_doc(*tasks, **extra):
    document = {"now": NOW, "tasks": list(tasks)}
    document.update(extra)
    return document


def judge(task, **extra):
    return handoff.evaluate_document(make_doc(task, **extra))["tasks"][0]


def reply(kind, at="2026-12-25T09:59:00+08:00", candidate=CAND, text="合成回复", **extra):
    item = {"at": at, "candidate_sha": candidate, "kind": kind, "text": text}
    item.update(extra)
    return item


def build(status, updated="2026-12-25T09:59:30+08:00", candidate=CAND, **extra):
    item = {
        "status": status,
        "candidate_sha": candidate,
        "updated_at": updated,
        "run_id": "synthetic-run-1",
    }
    item.update(extra)
    return item


def check(name, status, at="2026-12-25T09:59:20+08:00", candidate=CAND):
    return {"name": name, "status": status, "candidate_sha": candidate, "at": at}


def check_with(name, status, conclusion=None, at="2026-12-25T09:59:20+08:00", candidate=CAND):
    item = check(name, status, at=at, candidate=candidate)
    if conclusion is not None:
        item["conclusion"] = conclusion
    return item


class HandoffRules(unittest.TestCase):
    def test_accepted_transport_is_not_an_actual_reply_or_fresh_activity(self):
        task = make_task()
        result = judge(task)
        self.assertEqual(handoff.STAGE_DISPATCHED, result["stage"])
        self.assertFalse(result["green"])
        self.assertTrue(result["accepted_only"])
        self.assertIn("accepted", "；".join(result["reasons"]))
        self.assertIn("实际回复", result["next_step"])

        transport_in_replies = make_task(
            replies=[{"kind": "accepted", "at": "2026-12-25T09:59:50+08:00", "candidate_sha": CAND, "text": "传输回执"}]
        )
        result = judge(transport_in_replies)
        self.assertEqual(handoff.STAGE_DISPATCHED, result["stage"])
        self.assertFalse(result["green"])

        stale_with_accepted = make_task(
            dispatched_at="2026-12-25T09:54:00+08:00",
            accepted={"at": "2026-12-25T09:59:50+08:00", "delivery": "admitted_submitted"},
        )
        result = judge(stale_with_accepted)
        self.assertEqual(handoff.STAGE_CONFIRM, result["stage"])
        self.assertFalse(result["green"])

    def test_actual_reply_moves_to_taken(self):
        task = make_task(replies=[reply("ack", text="合成接手回复")])
        result = judge(task)
        self.assertEqual(handoff.STAGE_TAKEN, result["stage"])
        self.assertFalse(result["green"])
        self.assertEqual("ack", result["latest_reply_kind"])
        self.assertIn("同候选", result["next_step"])

        # 实际回复与 accepted 同时存在时，只有实际回复推进阶段。
        task = make_task(replies=[reply("working", text="合成进行中")])
        result = judge(task)
        self.assertEqual(handoff.STAGE_TAKEN, result["stage"])
        self.assertFalse(result["accepted_only"])

    def test_running_build_is_active_building_only_within_five_minutes(self):
        task = make_task(
            replies=[reply("ack", at="2026-12-25T09:58:30+08:00")],
            build=build("running", updated="2026-12-25T09:59:30+08:00"),
        )
        result = judge(task)
        self.assertEqual(handoff.STAGE_BUILDING, result["stage"])
        self.assertFalse(result["green"])
        self.assertIn("活跃构建", "；".join(result["reasons"]))

        # 运行中但超过 5 分钟没有更新：待确认，不报活跃。
        task["dispatched_at"] = "2026-12-25T09:50:00+08:00"
        task["build"]["updated_at"] = "2026-12-25T09:54:00+08:00"
        task["replies"] = [reply("ack", at="2026-12-25T09:53:00+08:00")]
        result = judge(task)
        self.assertEqual(handoff.STAGE_CONFIRM, result["stage"])
        self.assertFalse(result["green"])

        # 恰好 5 分钟不算“超 5 分钟”。
        task["build"]["updated_at"] = "2026-12-25T09:55:00+08:00"
        task["replies"] = [reply("ack", at="2026-12-25T09:54:00+08:00")]
        result = judge(task)
        self.assertEqual(handoff.STAGE_BUILDING, result["stage"])

    def test_five_minute_and_expiry_boundaries(self):
        exact_five = make_task(dispatched_at="2026-12-25T09:55:00+08:00")
        self.assertEqual(handoff.STAGE_DISPATCHED, judge(exact_five)["stage"])

        over_five = make_task(dispatched_at="2026-12-25T09:54:59+08:00")
        result = judge(over_five)
        self.assertEqual(handoff.STAGE_CONFIRM, result["stage"])
        self.assertFalse(result["green"])
        self.assertIn("5 分钟", "；".join(result["reasons"]))

        expired = make_task(dispatched_at="2026-12-25T09:25:00+08:00")
        result = judge(expired)
        self.assertEqual(handoff.STAGE_EXPIRED, result["stage"])
        self.assertFalse(result["green"])

    def test_done_requires_actual_reply_matching_candidate_and_green_evidence(self):
        complete = make_task(
            replies=[reply("done", at="2026-12-25T09:59:10+08:00", text="合成完成")],
            build=build("passed", updated="2026-12-25T09:59:20+08:00"),
            checks=[check("unit", "passed")],
        )
        result = judge(complete)
        self.assertEqual(handoff.STAGE_DONE, result["stage"])
        self.assertTrue(result["green"])
        self.assertIn("候选", "；".join(result["reasons"]))
        self.assertIn("验收", result["next_step"])

        # 只有构建通过、没有负责人实际完成回复：不得完成。
        only_build = make_task(
            replies=[reply("ack", text="合成接手")],
            build=build("passed"),
        )
        result = judge(only_build)
        self.assertEqual(handoff.STAGE_TAKEN, result["stage"])
        self.assertFalse(result["green"])
        self.assertIn("完成回执", result["next_step"])

        # 完成回复存在但缺验证证据：信息不全，需接手且不报绿。
        no_evidence = make_task(replies=[reply("done", text="合成完成")])
        result = judge(no_evidence)
        self.assertEqual(handoff.STAGE_TAKEOVER, result["stage"])
        self.assertFalse(result["green"])
        self.assertIn("信息不全", "；".join(result["reasons"]))
        self.assertIn("验证证据", "；".join(result["reasons"]))

        # 完成回复缺少文字摘要：不报绿。
        no_text = make_task(
            replies=[reply("done", text="")],
            build=build("passed"),
        )
        result = judge(no_text)
        self.assertEqual(handoff.STAGE_TAKEOVER, result["stage"])
        self.assertFalse(result["green"])
        self.assertIn("文字摘要", "；".join(result["reasons"]))

        # 验证含 skipped：不能当通过。
        skipped = make_task(
            replies=[reply("done", text="合成完成")],
            build=build("passed"),
            checks=[check("instrumentation", "skipped")],
        )
        result = judge(skipped)
        self.assertEqual(handoff.STAGE_TAKEOVER, result["stage"])
        self.assertFalse(result["green"])
        self.assertIn("skipped", "；".join(result["reasons"]))

    def test_completed_status_requires_consistent_conclusion(self):
        complete = make_task(
            replies=[reply("done", at="2026-12-25T09:59:10+08:00", text="合成完成")],
            build=build("completed", conclusion="success"),
            checks=[check_with("unit", "completed", "success")],
        )
        result = judge(complete)
        self.assertEqual(handoff.STAGE_DONE, result["stage"])
        self.assertTrue(result["green"])

        cases = [
            ("failure", {"build": build("completed", conclusion="failure")}, "失败优先"),
            ("cancelled", {"build": build("completed", conclusion="cancelled")}, "失败优先"),
            ("skipped", {"build": build("completed", conclusion="skipped")}, "skipped"),
            ("missing", {"build": build("completed")}, "缺少 conclusion"),
            (
                "contradiction-pass-fail",
                {"build": build("passed", conclusion="failure")},
                "失败优先",
            ),
            (
                "contradiction-fail-pass",
                {"build": build("failed", conclusion="success")},
                "失败优先",
            ),
            (
                "contradiction-running",
                {"build": build("completed", conclusion="in_progress")},
                "矛盾",
            ),
            (
                "check-failure",
                {
                    "build": build("completed", conclusion="success"),
                    "checks": [check_with("unit", "completed", "failure")],
                },
                "失败优先",
            ),
            (
                "check-skipped",
                {
                    "build": build("completed", conclusion="success"),
                    "checks": [check_with("unit", "completed", "skipped")],
                },
                "skipped",
            ),
            (
                "check-missing",
                {
                    "build": build("completed", conclusion="success"),
                    "checks": [check_with("unit", "completed")],
                },
                "缺少 conclusion",
            ),
        ]
        for name, fields, expected in cases:
            with self.subTest(name=name):
                task = make_task(
                    replies=[reply("done", at="2026-12-25T09:59:10+08:00", text="合成完成")],
                    **fields,
                )
                result = judge(task)
                self.assertFalse(result["green"])
                self.assertEqual(handoff.STAGE_TAKEOVER, result["stage"])
                self.assertIn(expected, "；".join(result["reasons"]))

    def test_delivery_failed_is_not_delivered_and_not_overridden_by_success(self):
        failed_transport = make_task(accepted={"delivery": "failed"})
        result = judge(failed_transport)
        self.assertEqual(handoff.STAGE_TAKEOVER, result["stage"])
        self.assertFalse(result["green"])
        self.assertFalse(result["accepted_only"])
        self.assertIn("失败优先", "；".join(result["reasons"]))
        self.assertIn("投递失败", "；".join(result["reasons"]))

        later_success = make_task(
            accepted={"delivery": "failed"},
            replies=[reply("done", at="2026-12-25T09:59:10+08:00", text="合成完成")],
            build=build("completed", conclusion="success"),
            checks=[check_with("unit", "completed", "success")],
        )
        result = judge(later_success)
        self.assertEqual(handoff.STAGE_TAKEOVER, result["stage"])
        self.assertFalse(result["green"])
        self.assertIn("失败优先", "；".join(result["reasons"]))
        self.assertIn("投递失败", "；".join(result["reasons"]))

        transport_entry = make_task(
            accepted={"delivery": "admitted_submitted"},
            replies=[
                {
                    "kind": "accepted",
                    "at": "2026-12-25T09:58:30+08:00",
                    "candidate_sha": CAND,
                    "delivery": "failed",
                    "text": "合成回执未送达",
                },
                reply("done", at="2026-12-25T09:59:10+08:00", text="合成完成"),
            ],
            build=build("completed", conclusion="success"),
        )
        result = judge(transport_entry)
        self.assertEqual(handoff.STAGE_TAKEOVER, result["stage"])
        self.assertFalse(result["green"])
        self.assertIn("投递失败", "；".join(result["reasons"]))

        top_level_failed = make_task(
            delivery="failed",
            replies=[reply("done", at="2026-12-25T09:59:10+08:00", text="合成完成")],
            build=build("completed", conclusion="success"),
        )
        result = judge(top_level_failed)
        self.assertEqual(handoff.STAGE_TAKEOVER, result["stage"])
        self.assertFalse(result["green"])
        self.assertFalse(result["accepted_only"])
        self.assertIn("投递失败", "；".join(result["reasons"]))

        delivered = make_task(accepted={"delivery": "admitted_submitted"})
        result = judge(delivered)
        self.assertEqual(handoff.STAGE_DISPATCHED, result["stage"])
        self.assertTrue(result["accepted_only"])

        # 旧候选的投递失败不能污染当前候选。
        old_transport = make_task(
            replies=[
                {
                    "kind": "accepted",
                    "at": "2026-12-25T09:58:30+08:00",
                    "candidate_sha": OLD_CAND,
                    "delivery": "failed",
                },
                reply("ack", at="2026-12-25T09:59:00+08:00", text="当前候选接手"),
            ]
        )
        result = judge(old_transport)
        self.assertEqual(handoff.STAGE_TAKEN, result["stage"])
        self.assertFalse(result["green"])
        self.assertIn("旧候选", "；".join(result["reasons"]))

    def test_explicit_invalid_candidate_no_fallback_and_latest_blank_does_not_mask_top_level(self):
        for invalid in ("bad", "", None):
            with self.subTest(explicit_candidate=invalid):
                task = make_task(
                    candidate_sha=invalid,
                    replies=[reply("done", at="2026-12-25T09:59:10+08:00", text="合成完成")],
                    build=build("completed", conclusion="success"),
                )
                result = judge(task, candidate_sha=CAND)
                self.assertEqual(handoff.STAGE_TAKEOVER, result["stage"])
                self.assertFalse(result["green"])
                self.assertIsNone(result["candidate_sha"])
                self.assertIn("不回退顶层", "；".join(result["reasons"]))

        # 任务完全省略 candidate_sha 时才允许使用顶层候选。
        fallback_task = make_task(
            replies=[reply("done", at="2026-12-25T09:59:10+08:00", text="合成完成")],
            build=build("completed", conclusion="success"),
        )
        del fallback_task["candidate_sha"]
        result = handoff.evaluate_document(
            {"now": NOW, "candidate_sha": CAND, "tasks": [fallback_task]}
        )["tasks"][0]
        self.assertEqual(handoff.STAGE_DONE, result["stage"])
        self.assertTrue(result["green"])

        # 任务 latest_candidate_sha 为空/空白/空值时不能遮盖顶层最新候选。
        for blank in ("", "   ", None):
            with self.subTest(blank_latest=blank):
                task = make_task(
                    latest_candidate_sha=blank,
                    replies=[reply("done", at="2026-12-25T09:59:10+08:00", text="旧候选完成")],
                    build=build("completed", conclusion="success"),
                    checks=[check_with("unit", "completed", "success")],
                )
                result = judge(task, latest_candidate_sha=LATEST)
                self.assertEqual(handoff.STAGE_EXPIRED, result["stage"])
                self.assertFalse(result["green"])
                self.assertIn("候选已过期", "；".join(result["reasons"]))

        # 非空但非法的最新候选不是“空值”，不能被顶层有效值自动洗白。
        invalid_latest = make_task(
            latest_candidate_sha="not-a-sha",
            replies=[reply("done", at="2026-12-25T09:59:10+08:00", text="合成完成")],
            build=build("completed", conclusion="success"),
        )
        result = judge(invalid_latest, latest_candidate_sha=LATEST)
        self.assertEqual(handoff.STAGE_TAKEOVER, result["stage"])
        self.assertFalse(result["green"])
        self.assertIn("latest_candidate_sha", "；".join(result["reasons"]))

    def test_failure_priority_beats_done_and_pass_on_current_candidate(self):
        failed_build = make_task(
            replies=[reply("done", at="2026-12-25T09:59:10+08:00", text="合成完成")],
            build=build("failed", updated="2026-12-25T09:59:20+08:00"),
            checks=[check("unit", "passed")],
        )
        result = judge(failed_build)
        self.assertEqual(handoff.STAGE_TAKEOVER, result["stage"])
        self.assertFalse(result["green"])
        self.assertIn("失败优先", "；".join(result["reasons"]))

        # 较早的失败回执不能被较新的完成回复覆盖。
        failed_reply = make_task(
            replies=[
                reply("failed", at="2026-12-25T09:58:30+08:00", text="合成失败"),
                reply("done", at="2026-12-25T09:59:10+08:00", text="合成完成"),
            ],
            build=build("passed"),
        )
        result = judge(failed_reply)
        self.assertEqual(handoff.STAGE_TAKEOVER, result["stage"])
        self.assertFalse(result["green"])
        self.assertIn("失败优先", "；".join(result["reasons"]))

        blocked = make_task(replies=[reply("blocked", text="合成阻塞")])
        result = judge(blocked)
        self.assertEqual(handoff.STAGE_TAKEOVER, result["stage"])
        self.assertFalse(result["green"])
        self.assertIn("阻塞", "；".join(result["reasons"]))

    def test_old_candidate_evidence_is_ignored_and_does_not_pollute_new_candidate(self):
        # 旧候选的完成和失败证据都不能冒充当前候选的最新结果。
        old_done = make_task(
            dispatched_at="2026-12-25T09:54:00+08:00",
            replies=[reply("done", at="2026-12-25T09:59:50+08:00", candidate=OLD_CAND, text="旧候选完成")],
            build=build("passed", updated="2026-12-25T09:59:50+08:00", candidate=OLD_CAND),
            checks=[check("unit", "passed", at="2026-12-25T09:59:50+08:00", candidate=OLD_CAND)],
        )
        result = judge(old_done)
        self.assertEqual(handoff.STAGE_CONFIRM, result["stage"])
        self.assertFalse(result["green"])
        self.assertIn("旧候选", "；".join(result["reasons"]))
        self.assertTrue(result["ignored_evidence"])

        old_failure = make_task(
            replies=[reply("working", at="2026-12-25T09:59:00+08:00", text="当前候选接手")],
            build=build("failed", updated="2026-12-25T09:59:30+08:00", candidate=OLD_CAND),
        )
        result = judge(old_failure)
        self.assertEqual(handoff.STAGE_TAKEN, result["stage"])
        self.assertFalse(result["green"])
        self.assertNotIn("失败优先", "；".join(result["reasons"]))

        unbound = make_task(
            replies=[reply("done", text="缺少候选", candidate="")],
            build=build("passed", candidate=""),
        )
        result = judge(unbound)
        self.assertEqual(handoff.STAGE_DISPATCHED, result["stage"])
        self.assertFalse(result["green"])
        self.assertIn("未绑定", "；".join(result["reasons"]))

    def test_candidate_superseded_and_explicit_expiry(self):
        superseded = make_task(
            latest_candidate_sha=LATEST,
            replies=[reply("done", at="2026-12-25T09:59:10+08:00", text="旧候选完成")],
            build=build("passed"),
        )
        result = judge(superseded)
        self.assertEqual(handoff.STAGE_EXPIRED, result["stage"])
        self.assertFalse(result["green"])
        self.assertIn("候选已过期", "；".join(result["reasons"]))

        expired = make_task(
            expires_at="2026-12-25T09:59:00+08:00",
        )
        result = judge(expired)
        self.assertEqual(handoff.STAGE_EXPIRED, result["stage"])
        self.assertFalse(result["green"])
        self.assertIn("任务已过期", "；".join(result["reasons"]))

        # 截止前完成的有效回执可保留“完成/待验收”；截止后完成的不可报绿。
        done_before = make_task(
            expires_at="2026-12-25T09:59:30+08:00",
            replies=[reply("done", at="2026-12-25T09:59:00+08:00", text="截止前完成")],
            build=build("passed", updated="2026-12-25T09:59:10+08:00"),
        )
        result = judge(done_before)
        self.assertEqual(handoff.STAGE_DONE, result["stage"])
        self.assertTrue(result["green"])

        done_after = make_task(
            expires_at="2026-12-25T09:59:00+08:00",
            replies=[reply("done", at="2026-12-25T09:59:30+08:00", text="截止后完成")],
            build=build("passed", updated="2026-12-25T09:59:40+08:00"),
        )
        result = judge(done_after)
        self.assertEqual(handoff.STAGE_EXPIRED, result["stage"])
        self.assertFalse(result["green"])

        expired_reply = make_task(replies=[reply("expired", text="合成过期")])
        result = judge(expired_reply)
        self.assertEqual(handoff.STAGE_EXPIRED, result["stage"])
        self.assertFalse(result["green"])

    def test_incomplete_information_never_reports_green(self):
        cases = [
            ("role", make_task(role="")),
            ("candidate", make_task(candidate_sha="abc")),
            ("dispatched", make_task(dispatched_at="2026-12-25T09:58:00")),
            ("expiry", make_task(expires_at="not-a-time")),
        ]
        for name, task in cases:
            with self.subTest(name=name):
                result = judge(task)
                self.assertEqual(handoff.STAGE_TAKEOVER, result["stage"])
                self.assertFalse(result["green"])
                self.assertIn("信息不全", "；".join(result["reasons"]))
                self.assertIn("不报绿", result["next_step"])

        missing_role = judge(make_task(role=""))
        self.assertEqual("未指定责任岗位", missing_role["role"])

        non_object = handoff.evaluate_document(make_doc("synthetic-bad-task"))["tasks"][0]
        self.assertEqual(handoff.STAGE_TAKEOVER, non_object["stage"])
        self.assertFalse(non_object["green"])
        self.assertIn("信息不全", non_object["reasons"][0])

        # 即使有完成回复与通过构建，只要候选无效就不得报绿。
        invalid_candidate = make_task(
            candidate_sha="a" * 39,
            replies=[reply("done", text="合成完成")],
            build=build("passed"),
        )
        result = judge(invalid_candidate)
        self.assertEqual(handoff.STAGE_TAKEOVER, result["stage"])
        self.assertFalse(result["green"])

    def test_multiple_tasks_cover_all_seven_stages_and_cli_output(self):
        tasks = [
            make_task(id="T1", role=ROLE),
            make_task(
                id="T2",
                role=ROLE_DATA,
                replies=[reply("ack", at="2026-12-25T09:59:00+08:00", text="已接手")],
            ),
            make_task(
                id="T3",
                role=ROLE,
                replies=[reply("ack", at="2026-12-25T09:58:30+08:00", text="进行中")],
                build=build("running", updated="2026-12-25T09:59:30+08:00"),
            ),
            make_task(id="T4", role=ROLE_DATA, dispatched_at="2026-12-25T09:54:00+08:00"),
            make_task(id="T5", role=ROLE, replies=[reply("done", text="完成")]),
            make_task(
                id="T6",
                role=ROLE_DATA,
                replies=[reply("done", text="完成")],
                build=build("passed"),
                checks=[check("unit", "passed")],
            ),
            make_task(id="T7", role=ROLE, dispatched_at="2026-12-25T09:25:00+08:00"),
        ]
        result = handoff.evaluate_document(make_doc(*tasks))
        stages = [item["stage"] for item in result["tasks"]]
        self.assertEqual(
            [
                handoff.STAGE_DISPATCHED,
                handoff.STAGE_TAKEN,
                handoff.STAGE_BUILDING,
                handoff.STAGE_CONFIRM,
                handoff.STAGE_TAKEOVER,
                handoff.STAGE_DONE,
                handoff.STAGE_EXPIRED,
            ],
            stages,
        )
        self.assertEqual([False, False, False, False, False, True, False],
                         [item["green"] for item in result["tasks"]])

        report = handoff.format_report(result)
        lines = report.splitlines()
        self.assertEqual(7, len(lines))
        for line, stage, role in zip(lines, stages, [ROLE, ROLE_DATA, ROLE, ROLE_DATA, ROLE, ROLE_DATA, ROLE]):
            self.assertIn("[2026-12-25T10:00:00+08:00]", line)
            self.assertIn(stage, line)
            self.assertIn(role, line)
            self.assertIn("下一步：", line)
            self.assertGreater(len(line.split("下一步：", 1)[1].strip()), 0)

        script = Path(__file__).with_name("handoff.py")
        with tempfile.TemporaryDirectory() as folder:
            path = Path(folder) / "synthetic-handoff.json"
            path.write_text(json.dumps(make_doc(*tasks), ensure_ascii=False), encoding="utf-8")
            completed = subprocess.run(
                [sys.executable, "-B", str(script), str(path)],
                capture_output=True,
                text=True,
                encoding="utf-8",
                check=False,
            )
        self.assertEqual(0, completed.returncode, completed.stderr)
        self.assertEqual(report, completed.stdout.rstrip("\n"))

    def test_cli_errors_are_chinese_and_nonzero(self):
        script = Path(__file__).with_name("handoff.py")
        with tempfile.TemporaryDirectory() as folder:
            missing = subprocess.run(
                [sys.executable, "-B", str(script), str(Path(folder) / "missing.json")],
                capture_output=True, text=True, encoding="utf-8", check=False,
            )
            self.assertEqual(2, missing.returncode)
            self.assertIn("错误", missing.stderr)
            self.assertIn("找不到", missing.stderr)

            bad = Path(folder) / "bad.json"
            bad.write_text("{not valid json", encoding="utf-8")
            invalid = subprocess.run(
                [sys.executable, "-B", str(script), str(bad)],
                capture_output=True, text=True, encoding="utf-8", check=False,
            )
            self.assertEqual(2, invalid.returncode)
            self.assertIn("错误", invalid.stderr)
            self.assertIn("JSON 解析失败", invalid.stderr)

    def test_empty_input_is_not_green(self):
        result = handoff.evaluate_document(make_doc())
        self.assertEqual([], result["tasks"])
        report = handoff.format_report(result)
        self.assertIn("无任务", report)
        self.assertIn("需接手", report)
        self.assertIn("下一步：", report)
        self.assertIn("不报绿", report)

    def test_single_task_object_and_task_array_inputs(self):
        single = handoff.evaluate_document(make_task(replies=[reply("ack")]), now=NOW)
        self.assertEqual([handoff.STAGE_TAKEN], [t["stage"] for t in single["tasks"]])
        from_list = handoff.evaluate_document([make_task(replies=[reply("ack")])], now=NOW)
        self.assertIn("evaluated_at", from_list)
        self.assertEqual(handoff.STAGE_TAKEN, from_list["tasks"][0]["stage"])


if __name__ == "__main__":
    unittest.main()
