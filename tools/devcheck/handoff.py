#!/usr/bin/env python3
"""离线回执判定：只读一个 JSON 单文件，输出带时间、责任岗位与下一步的中文简报。

本工具不访问网络、不调用 Orca、不自动发送任何消息，也不写文件；只使用 Python 标准库，
可在 Windows / macOS / Linux 运行：``python -B tools/devcheck/handoff.py <JSON单文件>``。

输入 JSON（字段外的数据均为合成样例，由本人定义；完整样例见 test_handoff.py 头部）：

{
  "now": "2026-12-25T10:00:00+08:00",          # 可选；快照时间。缺省用 generated_at，再缺省用本机当前时间
  "stale_minutes": 5,                           # 可选；超过该分钟数无有效活动 = 超5分钟待确认（默认 5）
  "expire_minutes": 30,                         # 可选；未完成任务的自动过期阈值（默认 30）
  "latest_candidate_sha": "<40位十六进制>",      # 可选；任务未填写时的最新候选默认值
  "candidate_sha": "<40位十六进制>",             # 可选；任务未填写时的候选默认值
  "tasks": [
    {
      "id": "T4",                               # 可选；缺省显示“未命名”
      "title": "合成任务标题",                   # 可选
      "role": "客户端开发",                       # 必填；责任岗位
      "candidate_sha": "<40位十六进制>",          # 必填；当前任务绑定的候选
      "latest_candidate_sha": "<40位十六进制>",   # 可选；若与 candidate_sha 不同，任务过期
      "dispatched_at": "2026-12-25T09:55:00+08:00",  # 必填；派发时间
      "expires_at": "2026-12-25T10:30:00+08:00", # 可选；任务截止时间
      "accepted": {"at": "...", "delivery": "admitted_submitted", "request_id": "req-1"},
      "replies": [                               # 实际回复；accepted 字段/仅传输回执不算实际回复
        {
          "at": "2026-12-25T09:57:00+08:00",
          "candidate_sha": "<40位十六进制>",
          "kind": "ack|working|build|done|failed|blocked|needs_takeover|expired",
          "text": "合成回执摘要"
        }
      ],
      "build": {                                 # 也可用 builds 数组
        "status": "running|passed|failed|queued|cancelled",
        "candidate_sha": "<40位十六进制>",
        "started_at": "...", "updated_at": "...", "run_id": "...", "url": "..."
      },
      "checks": [                                # 也可用 results 数组
        {"name": "unit", "status": "passed|failed|running", "candidate_sha": "<40位十六进制>", "at": "..."}
      ]
    }
  ]
}

判定规则摘要：
* ``accepted`` / transport delivery 只表示传输层收件，不是实际回复，不推进“已接手”，也不刷新活动时间。
* 回执、回执候选、构建/检查证据都必须绑定完整 40 位候选 SHA；旧候选或未绑定证据忽略，不能让旧结果冒充最新。
* 失败优先：当前候选任一失败/阻塞证据优先于通过或完成结论；旧候选的失败不污染新候选。
* 信息不全不报绿：缺少责任岗位、有效候选/派发时间，或“完成”声明缺少实际回复文本与同候选通过证据，不得判为“完成/待验收”。
* 显式截止 ``expires_at``：截止前完成的有效回执可保留“完成/待验收”，截止后完成或未完成则“过期”；
  未填 ``expires_at`` 时，未完成任务超过 ``expire_minutes`` 无活动自动“过期”。
* 阶段：已派发、已接手、活跃构建、超5分钟待确认、需接手、完成/待验收、过期。时间戳必须是带时区的 ISO-8601。
"""
from __future__ import annotations

import argparse
import json
import re
import sys
from datetime import datetime, timedelta
from pathlib import Path
from typing import Any, Dict, List, Optional, Sequence, Tuple


STAGE_DISPATCHED = "已派发"
STAGE_TAKEN = "已接手"
STAGE_BUILDING = "活跃构建"
STAGE_CONFIRM = "超5分钟待确认"
STAGE_TAKEOVER = "需接手"
STAGE_DONE = "完成/待验收"
STAGE_EXPIRED = "过期"

STAGES = (
    STAGE_DISPATCHED,
    STAGE_TAKEN,
    STAGE_BUILDING,
    STAGE_CONFIRM,
    STAGE_TAKEOVER,
    STAGE_DONE,
    STAGE_EXPIRED,
)

_SHA_RE = re.compile(r"^[0-9a-fA-F]{40}$")

# accepted/delivered 等只是传输回执，不是责任人的实际回复。
TRANSPORT_KINDS = {
    "accepted",
    "accept",
    "delivered",
    "delivery",
    "admitted",
    "admitted_submitted",
    "admitted_queued",
    "sent",
    "queued",
    "dispatched",
    "transport",
}

ACK_KINDS = {
    "ack",
    "acknowledged",
    "taken",
    "takeover",
    "taking",
    "working",
    "started",
    "progress",
    "in_progress",
    "building",
    "running",
    "received_actual",
}

DONE_KINDS = {
    "done",
    "complete",
    "completed",
    "finished",
    "ready",
    "passed",
    "success",
    "succeeded",
}

FAILURE_KINDS = {
    "failed",
    "failure",
    "fail",
    "error",
    "errored",
    "broken",
    "rejected",
}

BLOCKED_KINDS = {
    "blocked",
    "needs_takeover",
    "need_takeover",
    "needs_help",
    "help_needed",
    "cannot_continue",
}

EXPIRED_KINDS = {
    "expired",
    "stale",
    "timed_out",
    "timeout",
}

SUCCESS_STATUSES = {
    "success",
    "succeeded",
    "passed",
    "pass",
    "ok",
    "completed",
    "complete",
    "done",
    "finished",
    "green",
}

RUNNING_STATUSES = {
    "running",
    "in_progress",
    "active",
    "building",
    "started",
    "queued",
    "pending",
    "waiting",
    "requested",
    "scheduled",
}

FAILURE_STATUSES = {
    "failure",
    "failed",
    "fail",
    "error",
    "errored",
    "broken",
    "cancelled",
    "canceled",
    "timed_out",
    "timeout",
}


class HandoffInputError(ValueError):
    """输入文件或顶层配置无法解析（CLI 以非零退出并打印中文说明）。"""


def _clean_text(value: Any) -> str:
    return value.strip() if isinstance(value, str) else ""


def _normalize_sha(value: Any) -> Optional[str]:
    text = _clean_text(value)
    return text.lower() if _SHA_RE.fullmatch(text) else None


def _normalize_status(value: Any) -> str:
    text = _clean_text(value).lower().replace("-", "_").replace(" ", "_")
    return text


def _parse_time(value: Any, label: str) -> datetime:
    if not isinstance(value, str) or not value.strip():
        raise ValueError(f"{label} 缺失")
    text = value.strip()
    if text.endswith(("Z", "z")):
        text = text[:-1] + "+00:00"
    try:
        parsed = datetime.fromisoformat(text)
    except ValueError as exc:
        raise ValueError(f"{label} 不是有效 ISO-8601 时间") from exc
    if parsed.tzinfo is None or parsed.utcoffset() is None:
        raise ValueError(f"{label} 必须包含时区")
    return parsed


def _parse_optional_time(value: Any, label: str) -> Tuple[Optional[datetime], Optional[str]]:
    if value is None or (isinstance(value, str) and not value.strip()):
        return None, None
    try:
        return _parse_time(value, label), None
    except ValueError as exc:
        return None, str(exc)


def _as_list(value: Any) -> List[Any]:
    if value is None:
        return []
    if isinstance(value, list):
        return value
    if isinstance(value, dict):
        return [value]
    return []


def _minutes(value: Any, name: str, default: int) -> int:
    if value is None:
        return default
    if isinstance(value, bool) or not isinstance(value, (int, float)):
        raise HandoffInputError(f"{name} 必须是非负数字")
    if value < 0:
        raise HandoffInputError(f"{name} 不能为负数")
    return int(value)


def _iso(value: Optional[datetime]) -> Optional[str]:
    return value.isoformat(timespec="seconds") if value is not None else None


def _short_sha(value: Optional[str]) -> str:
    return value[:12] if value else "—"


def _kind(entry: Dict[str, Any]) -> str:
    return _normalize_status(entry.get("kind", entry.get("type", entry.get("status", ""))))


def _is_actual_reply(entry: Any) -> bool:
    if not isinstance(entry, dict):
        return False
    if entry.get("actual") is False:
        return False
    if entry.get("transport") is True:
        return False
    if entry.get("accepted") is True and "actual" not in entry:
        return False
    if entry.get("delivered") is True and "actual" not in entry:
        return False
    return _kind(entry) not in TRANSPORT_KINDS


def _default_now(document: Dict[str, Any], override: Optional[Any]) -> datetime:
    if override is not None:
        try:
            return _parse_time(override, "now")
        except ValueError as exc:
            raise HandoffInputError(str(exc)) from exc
    for key in ("now", "generated_at"):
        if key in document and document.get(key) is not None:
            try:
                return _parse_time(document.get(key), key)
            except ValueError as exc:
                raise HandoffInputError(str(exc)) from exc
    return datetime.now().astimezone()


def _extract_tasks(document: Any) -> List[Any]:
    if isinstance(document, list):
        return document
    if not isinstance(document, dict):
        raise HandoffInputError("JSON 顶层必须是对象或任务数组")
    if "tasks" in document:
        tasks = document.get("tasks")
        if not isinstance(tasks, list):
            raise HandoffInputError("tasks 必须是数组")
        return tasks
    # 也接受单任务对象，方便命令行临时判定。
    return [document]


def _accepted_present(task: Dict[str, Any]) -> bool:
    if task.get("accepted") is not None:
        return True
    if task.get("accepted_at") is not None:
        return True
    return False


def _collect_verification(
    raw_records: Sequence[Any],
    kind_name: str,
    candidate: Optional[str],
) -> Tuple[List[Dict[str, Any]], List[str], List[str]]:
    records: List[Dict[str, Any]] = []
    ignored: List[str] = []
    issues: List[str] = []
    for raw in raw_records:
        if not isinstance(raw, dict):
            issues.append(f"{kind_name} 记录格式无效")
            continue
        record_candidate = _normalize_sha(
            raw.get("candidate_sha", raw.get("candidate", raw.get("head_sha")))
        )
        if record_candidate is None:
            ignored.append(f"{kind_name} 未绑定有效候选 SHA，已忽略")
            continue
        if candidate is None or record_candidate != candidate:
            ignored.append(f"{kind_name} 绑定旧候选 {_short_sha(record_candidate)}，已忽略")
            continue
        status = _normalize_status(raw.get("status", raw.get("state", raw.get("conclusion", ""))))
        if not status:
            issues.append(f"{kind_name} 缺少有效状态")
        stamp = None
        for key in ("updated_at", "finished_at", "completed_at", "at", "started_at"):
            if raw.get(key) is None:
                continue
            parsed, error = _parse_optional_time(raw.get(key), f"{kind_name}.{key}")
            if error:
                issues.append(error)
            elif parsed is not None:
                stamp = parsed if stamp is None or parsed > stamp else stamp
        name = _clean_text(raw.get("name")) or kind_name
        records.append(
            {
                "kind": kind_name,
                "name": name,
                "status": status,
                "candidate_sha": record_candidate,
                "at": stamp,
            }
        )
    return records, ignored, issues


def _evaluate_task(
    raw_task: Any,
    document: Dict[str, Any],
    now: datetime,
    stale_delta: timedelta,
    expire_delta: timedelta,
) -> Dict[str, Any]:
    if not isinstance(raw_task, dict):
        return {
            "id": "未命名",
            "title": "",
            "role": "未指定责任岗位",
            "candidate_sha": None,
            "stage": STAGE_TAKEOVER,
            "green": False,
            "reasons": ["信息不全：任务记录不是 JSON 对象"],
            "next_step": "修正任务记录格式后再判定（不报绿）",
            "evaluated_at": _iso(now),
            "last_activity_at": None,
            "ignored_evidence": [],
        }

    task = raw_task
    task_id = _clean_text(task.get("id")) or "未命名"
    title = _clean_text(task.get("title"))
    role = _clean_text(task.get("role") or task.get("responsible_role") or task.get("owner_role"))
    candidate = _normalize_sha(
        task.get("candidate_sha", task.get("candidate", task.get("head_sha")))
    )
    if candidate is None:
        candidate = _normalize_sha(
            document.get("candidate_sha", document.get("candidate", document.get("head_sha")))
        )

    latest_raw = task.get("latest_candidate_sha", document.get("latest_candidate_sha"))
    latest_candidate = None
    latest_error = None
    if latest_raw is not None and str(latest_raw).strip():
        latest_candidate = _normalize_sha(latest_raw)
        if latest_candidate is None:
            latest_error = "信息不全：最新候选 SHA 不是完整 40 位十六进制"

    issues: List[str] = []
    ignored: List[str] = []
    if not role:
        issues.append("缺少责任岗位 role")
    if candidate is None:
        issues.append("缺少有效候选 SHA（需完整 40 位十六进制）")
    if latest_error:
        issues.append(latest_error)

    dispatched_at = None
    if task.get("dispatched_at") is None:
        issues.append("缺少派发时间 dispatched_at")
    else:
        try:
            dispatched_at = _parse_time(task.get("dispatched_at"), "dispatched_at")
        except ValueError as exc:
            issues.append(str(exc))
        if dispatched_at is not None and dispatched_at > now:
            issues.append("派发时间晚于评估时间")

    expires_at = None
    if task.get("expires_at") is not None:
        try:
            expires_at = _parse_time(task.get("expires_at"), "expires_at")
        except ValueError as exc:
            issues.append(str(exc))

    # ----- 实际回复（accepted 不算） -----
    raw_replies: List[Any] = []
    if "reply" in task and task.get("reply") is not None:
        raw_replies.extend(_as_list(task.get("reply")))
    if "replies" in task:
        replies_value = task.get("replies")
        if isinstance(replies_value, (list, dict)):
            raw_replies.extend(_as_list(replies_value))
        elif replies_value is not None:
            issues.append("replies 必须是数组")

    accepted_seen = _accepted_present(task)
    bound_replies: List[Dict[str, Any]] = []
    transport_reply_count = 0
    for index, raw in enumerate(raw_replies):
        if not isinstance(raw, dict):
            issues.append("实际回复记录格式无效")
            continue
        if not _is_actual_reply(raw):
            accepted_seen = True
            if isinstance(raw, dict):
                transport_reply_count += 1
            continue
        reply_kind = _kind(raw) or "progress"
        if raw.get("failed") is True or raw.get("ok") is False:
            if reply_kind in ACK_KINDS or reply_kind not in FAILURE_KINDS and reply_kind not in BLOCKED_KINDS:
                reply_kind = "failed"
        reply_candidate = _normalize_sha(
            raw.get("candidate_sha", raw.get("candidate", raw.get("head_sha")))
        )
        if reply_candidate is None:
            ignored.append("实际回复未绑定有效候选 SHA，已忽略")
            continue
        if candidate is None or reply_candidate != candidate:
            ignored.append(
                f"实际回复绑定旧候选 {_short_sha(reply_candidate)}，已忽略"
            )
            continue

        at_value = raw.get("at", raw.get("replied_at", raw.get("received_at")))
        reply_at = None
        if at_value is None:
            issues.append(f"实际回复（{reply_kind}）缺少时间 at")
        else:
            try:
                reply_at = _parse_time(at_value, "reply.at")
                if reply_at > now:
                    issues.append("实际回复时间晚于评估时间")
                    reply_at = None
            except ValueError as exc:
                issues.append(str(exc))
        text = _clean_text(raw.get("text", raw.get("message", raw.get("summary"))))
        bound_replies.append(
            {
                "index": index,
                "kind": reply_kind,
                "at": reply_at,
                "text": text,
                "candidate_sha": reply_candidate,
                "failure": (
                    reply_kind in FAILURE_KINDS
                    or reply_kind in BLOCKED_KINDS
                    or raw.get("failed") is True
                    or raw.get("ok") is False
                ),
                "blocked": reply_kind in BLOCKED_KINDS,
                "expired": reply_kind in EXPIRED_KINDS,
            }
        )

    # ----- 构建 / 检查（同候选验证证据） -----
    raw_builds: List[Any] = []
    if "build" in task and task.get("build") is not None:
        raw_builds.extend(_as_list(task.get("build")))
    if "builds" in task:
        builds_value = task.get("builds")
        if isinstance(builds_value, (list, dict)):
            raw_builds.extend(_as_list(builds_value))
        elif builds_value is not None:
            issues.append("builds 必须是数组")
    raw_checks: List[Any] = []
    for key in ("checks", "results"):
        if key in task and task.get(key) is not None:
            value = task.get(key)
            if isinstance(value, (list, dict)):
                raw_checks.extend(_as_list(value))
            else:
                issues.append(f"{key} 必须是数组")

    builds, build_ignored, build_issues = _collect_verification(raw_builds, "build", candidate)
    checks, check_ignored, check_issues = _collect_verification(raw_checks, "check", candidate)
    issues.extend(build_issues)
    issues.extend(check_issues)
    ignored.extend(build_ignored)
    ignored.extend(check_ignored)

    verification = builds + checks
    verification_failures = [v for v in verification if v["status"] in FAILURE_STATUSES]
    verification_running = [v for v in verification if v["status"] in RUNNING_STATUSES]
    verification_success = [v for v in verification if v["status"] in SUCCESS_STATUSES]
    verification_other = [
        v
        for v in verification
        if v["status"] not in SUCCESS_STATUSES
        and v["status"] not in RUNNING_STATUSES
        and v["status"] not in FAILURE_STATUSES
    ]

    # 活动时间包含派发、实际回复和当前候选验证的时间戳；accepted 不刷新活动时间。
    activity_times: List[datetime] = []
    if dispatched_at is not None:
        activity_times.append(dispatched_at)
    for reply in bound_replies:
        if reply["at"] is not None:
            activity_times.append(reply["at"])
    for item in verification:
        if item["at"] is not None:
            activity_times.append(item["at"])
    last_activity = max(activity_times) if activity_times else None
    idle = now - last_activity if last_activity is not None else None

    # 按时间排序实际回复；同时间按输入顺序稳定处理。
    ordered_replies = sorted(
        bound_replies,
        key=lambda r: (r["at"] or datetime.min.replace(tzinfo=now.tzinfo), r["index"]),
    )
    latest_reply = ordered_replies[-1] if ordered_replies else None
    done_reply = (
        latest_reply
        if latest_reply is not None and latest_reply["kind"] in DONE_KINDS
        else None
    )
    failure_replies = [
        r
        for r in bound_replies
        if r["kind"] in FAILURE_KINDS
        or (r["failure"] and r["kind"] not in BLOCKED_KINDS)
    ]
    blocked_replies = [r for r in bound_replies if r["blocked"]]
    expired_replies = [r for r in bound_replies if r["expired"]]
    any_failure = bool(failure_replies or verification_failures)
    any_blocked = bool(blocked_replies)
    hard_expired = (
        task.get("expired") is True
        or bool(expired_replies)
        or (
            candidate is not None
            and latest_candidate is not None
            and latest_candidate != candidate
        )
    )

    completion_text_ok = bool(done_reply and done_reply["text"])
    verification_ok = (
        bool(verification)
        and not verification_running
        and not verification_failures
        and not verification_other
        and len(verification_success) == len(verification)
    )
    completion_time = done_reply["at"] if done_reply is not None else None
    complete_ready = (
        done_reply is not None
        and completion_text_ok
        and verification_ok
        and not any_failure
        and not any_blocked
    )

    reasons: List[str] = []
    ignored_note = ""
    if ignored:
        # 只给简短摘要，避免输出过长；结构化结果仍保留全部 ignored 条目。
        unique = []
        for item in ignored:
            if item not in unique:
                unique.append(item)
        ignored_note = "；".join(unique[:2])
        if len(unique) > 2:
            ignored_note += f" 等 {len(unique)} 项"

    def finish(stage: str, reason: str, next_step: str, green: bool = False) -> Dict[str, Any]:
        if ignored_note:
            reasons.append(f"已忽略非当前候选/未绑定证据（{ignored_note}）")
        if reason and reason not in reasons:
            reasons.append(reason)
        return {
            "id": task_id,
            "title": title,
            "role": role or "未指定责任岗位",
            "candidate_sha": candidate,
            "latest_candidate_sha": latest_candidate,
            "stage": stage,
            "green": bool(green),
            "reasons": reasons,
            "next_step": next_step,
            "evaluated_at": _iso(now),
            "last_activity_at": _iso(last_activity),
            "ignored_evidence": ignored,
            "accepted_only": accepted_seen and not bound_replies,
            "transport_reply_count": transport_reply_count,
            "latest_reply_kind": latest_reply["kind"] if latest_reply else None,
        }

    # 1) 基础字段不全：任何阶段都不得报绿。
    critical_issues = list(issues)
    if critical_issues:
        next_step = "补齐责任岗位、同候选 SHA、派发/回复时间与有效验证证据后再判定（不报绿）"
        return finish(
            STAGE_TAKEOVER,
            "信息不全：" + "；".join(dict.fromkeys(critical_issues)),
            next_step,
        )

    # 2) 明确的过期：标记过期、过期回执或候选已被更新。
    if hard_expired:
        if (
            candidate is not None
            and latest_candidate is not None
            and latest_candidate != candidate
        ):
            reason = (
                f"候选已过期：任务绑定 {_short_sha(candidate)}，最新候选 "
                f"{_short_sha(latest_candidate)}"
            )
            next_step = "按最新候选重新绑定并派发/回执，旧候选结果不得冒充最新"
        else:
            reason = "任务已标记过期或收到过期回执"
            next_step = "确认是否按当前候选重新派发，或保留记录并关闭"
        return finish(STAGE_EXPIRED, reason, next_step)

    # 3) 失败优先：当前候选任一失败/阻塞证据优先于通过或完成。
    if any_failure or any_blocked:
        details: List[str] = []
        if any_failure:
            for item in failure_replies:
                details.append(
                    f"失败回执（{item['kind']}"
                    + (f"：{item['text']}" if item["text"] else "")
                    + "）"
                )
            for item in verification_failures:
                details.append(
                    f"{item['kind']} {item['name']} 状态 {item['status']}"
                )
        else:
            for item in blocked_replies:
                details.append(
                    f"阻塞回执（{item['kind']}"
                    + (f"：{item['text']}" if item["text"] else "")
                    + "）"
                )
        prefix = "失败优先：" if any_failure else "阻塞待接手："
        next_step = (
            f"交{role}在候选 {_short_sha(candidate)} 上排查并补充同候选回归，不重跑旧头"
            if any_failure
            else f"协调{role}解除阻塞；无法继续时明确安排接手并回执"
        )
        return finish(STAGE_TAKEOVER, prefix + "；".join(details[:3]), next_step)

    # 4) 显式截止时间：完成时间在截止前才可作为完成；否则过期。
    if expires_at is not None and now > expires_at:
        if complete_ready and completion_time is not None and completion_time <= expires_at:
            pass  # 已在截止前完成，继续走完成判定。
        else:
            return finish(
                STAGE_EXPIRED,
                f"任务已过期（截止 {_iso(expires_at)}，评估 {_iso(now)}）",
                "确认是否按当前候选重新派发；不要沿用过期回执放行",
            )

    # 5) 完成：实际回复为完成，且有同候选验证文本与全部通过证据。
    if complete_ready:
        return finish(
            STAGE_DONE,
            f"完成回执已绑定候选 {_short_sha(candidate)}，同候选验证全部通过",
            f"提交责任岗位 {role} 的回执与验证证据供验收/复核，不由协调自动放行",
            green=True,
        )

    # 6) 完成声明缺证据/文本：信息不全，不得报绿；验证仍在运行则按活跃/待确认处理。
    if done_reply is not None and not verification_running:
        missing: List[str] = []
        if not verification:
            missing.append("缺少同候选构建/检查验证证据")
        elif verification_other:
            names = "、".join(f"{v['kind']} {v['name']}({v['status']})" for v in verification_other[:2])
            missing.append(f"同候选验证存在未通过/跳过/未知状态：{names}")
        elif not completion_text_ok:
            missing.append("完成回执缺少文字摘要")
        if not verification_ok and not missing:
            missing.append("同候选验证未全部通过")
        if missing:
            return finish(
                STAGE_TAKEOVER,
                "信息不全：" + "；".join(missing),
                f"要求{role}补齐同候选构建/检查证据与完整完成回执（不报绿）",
            )

    # 7) 未完成任务：计算过期与超5分钟；运行中的构建/检查需在有效活动期内才算活跃。
    if idle is not None and idle > expire_delta:
        return finish(
            STAGE_EXPIRED,
            f"超过有效期：最后活动 {_iso(last_activity)}，已 {int(idle.total_seconds() // 60)} 分钟无更新",
            "确认任务是否仍有效；如继续请按当前候选重新派发/回执",
        )

    running_note = ""
    if verification_running or done_reply is not None:
        if verification_running:
            running_note = "同候选构建/检查运行中"
        if done_reply is not None:
            running_note = (running_note + "；" if running_note else "") + "负责人已报完成但验证尚未结束"

    if idle is not None and idle > stale_delta:
        extra = ""
        if accepted_seen and not bound_replies:
            extra = "；仅传输 accepted，无负责人实际回复"
        elif bound_replies:
            extra = f"；最近实际回复为 {latest_reply['kind']}" if latest_reply else ""
        elif verification_running:
            extra = "；运行中证据已超过 5 分钟无更新"
        return finish(
            STAGE_CONFIRM,
            (
                f"最后有效活动 {_iso(last_activity)}，已 {int(idle.total_seconds() // 60)} 分钟无更新"
                + extra
            ),
            f"向责任岗位 {role} 确认是否仍在推进；无回应时明确安排接手",
        )

    if verification_running:
        since = f"（最后更新 {_iso(last_activity)}）" if last_activity else ""
        return finish(
            STAGE_BUILDING,
            "活跃构建：" + (running_note or "同候选构建/检查运行中") + since,
            f"继续低频跟进{role}的同候选构建结果，避免重复触发或重跑",
        )

    if latest_reply is not None:
        if done_reply is not None:
            # 理论上已在上面处理；保留安全兜底，避免误报绿。
            return finish(
                STAGE_TAKEOVER,
                "信息不全：完成回执未形成可验证的通过结论",
                f"要求{role}补齐同候选验证证据（不报绿）",
            )
        since = f"（{_iso(last_activity)}）" if last_activity else ""
        tail = ""
        if not verification:
            tail = "；尚无同候选构建/检查结果"
        elif verification_ok:
            tail = "；同候选验证已通过，等待负责人完成回执"
        return finish(
            STAGE_TAKEN,
            f"已收到实际回复 {latest_reply['kind']}{since}{tail}",
            f"继续跟进{role}的同候选验证与完成回执，不把 accepted 当作完成",
        )

    # 无实际回复：accepted 仅作传输说明；已有构建结果也不能替代完成回执。
    if accepted_seen:
        reason = "已派发：仅传输 accepted，尚无负责人实际回复"
    else:
        reason = "已派发：等待负责人实际回复"
    if verification:
        reason += "；已有构建/检查证据但无完成实际回复"
    return finish(
        STAGE_DISPATCHED,
        reason,
        f"确认责任岗位 {role} 是否接手，并等待与候选 {_short_sha(candidate)} 绑定的实际回复",
    )


def evaluate_document(document: Any, now: Optional[Any] = None) -> Dict[str, Any]:
    """判定单个 JSON 文档，返回结构化结果（纯函数，无网络/无发送/无文件写入）。"""
    if isinstance(document, list):
        doc: Dict[str, Any] = {"tasks": document}
    elif isinstance(document, dict):
        doc = document
    else:
        raise HandoffInputError("JSON 顶层必须是对象或任务数组")
    evaluated_at = _default_now(doc, now)
    stale_minutes = _minutes(doc.get("stale_minutes"), "stale_minutes", 5)
    expire_minutes = _minutes(doc.get("expire_minutes"), "expire_minutes", 30)
    stale_delta = timedelta(minutes=stale_minutes)
    expire_delta = timedelta(minutes=expire_minutes)
    tasks = _extract_tasks(doc)
    results = [
        _evaluate_task(task, doc, evaluated_at, stale_delta, expire_delta)
        for task in tasks
    ]
    return {
        "evaluated_at": _iso(evaluated_at),
        "stale_minutes": stale_minutes,
        "expire_minutes": expire_minutes,
        "tasks": results,
    }


def format_report(result: Dict[str, Any]) -> str:
    """把结构化结果排成简短中文输出；每行包含评估时间、岗位、阶段、候选、依据与下一步。"""
    lines: List[str] = []
    evaluated = result.get("evaluated_at") or "—"
    for task in result.get("tasks", []):
        reasons = task.get("reasons") or []
        reason_text = "；".join(reasons[:3]) if reasons else "无补充说明"
        candidate = _short_sha(task.get("candidate_sha"))
        line = (
            f"[{evaluated}] {task.get('id', '未命名')} · {task.get('role', '未指定责任岗位')} · "
            f"{task.get('stage', STAGE_TAKEOVER)} · 候选 {candidate} · {reason_text} · "
            f"下一步：{task.get('next_step', '补充信息后再判定')}"
        )
        lines.append(line)
    if not lines:
        lines.append(
            f"[{evaluated}] 无任务 · 未指定责任岗位 · {STAGE_TAKEOVER} · "
            "信息不全：输入未包含任务 · 下一步：补充待协调任务清单后再判定（不报绿）"
        )
    return "\n".join(lines)


def load_document(path: Path) -> Any:
    try:
        with path.open("r", encoding="utf-8-sig") as stream:
            return json.load(stream)
    except FileNotFoundError as exc:
        raise HandoffInputError(f"找不到 JSON 文件：{path}") from exc
    except json.JSONDecodeError as exc:
        raise HandoffInputError(f"JSON 解析失败（第 {exc.lineno} 行）：{exc.msg}") from exc
    except OSError as exc:
        raise HandoffInputError(f"无法读取 JSON 文件：{exc}") from exc


def main(argv: Optional[Sequence[str]] = None) -> int:
    for stream in (sys.stdout, sys.stderr):
        reconfigure = getattr(stream, "reconfigure", None)
        if reconfigure is not None:
            try:
                reconfigure(encoding="utf-8", errors="replace")
            except (AttributeError, OSError, ValueError):
                pass
    parser = argparse.ArgumentParser(
        description="离线回执判定：读取单个 JSON 文件并输出带时间/岗位/下一步的中文简报（不联网、不发送）。"
    )
    parser.add_argument("json_file", type=Path, help="单个 JSON 回执聚合文件")
    args = parser.parse_args(argv)
    try:
        document = load_document(args.json_file)
        result = evaluate_document(document)
    except HandoffInputError as exc:
        print(f"错误：{exc}", file=sys.stderr)
        return 2
    print(format_report(result))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
