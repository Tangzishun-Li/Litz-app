"""Read-only bridge from local, structured health records to the ops v1 allowlist.

No collector or backup modules are imported. Values from unstructured issues are
classified locally and never copied into the report. Missing evidence stays absent.
"""
from collections import defaultdict
from datetime import datetime, timedelta, timezone
import json
import math
from pathlib import Path

TZ = timezone(timedelta(hours=8))
HOSTS = ("ca", "gz", "seoul", "tw", "west", "nas")
GROUPS = frozenset("site release app conf packages identity rustdb capy library rss apps feeds account usage".split())
MODES = frozenset("daily rights book change release manual".split())
SERVICES = frozenset(("web studio api monitor identity relay music books reader feeds database sync notify "
                      "auth meter backup containers journal scheduler legacy other").split())
STATES = ("up", "down", "unexpected", "unknown")
ISSUES = frozenset(("offline service disk memory load log backup_failed backup_late nas duplicate "
                    "clock defender container maintenance other").split())
STAMP = "%Y-%m-%d_%H-%M-%S"
CHECKED = "%Y-%m-%d %H:%M:%S"
DAY = 86400
LIMIT = 128 * 1024


def unique(items):
    result = {}
    for key, value in items:
        if key in result:
            raise ValueError("duplicate field")
        result[key] = value
    return result


def decode(data):
    if len(data) > LIMIT:
        raise ValueError("record too large")
    return json.loads(data.decode("utf-8-sig"), object_pairs_hook=unique)


def document(path):
    if path.is_symlink() or path.resolve() != path.absolute():
        raise ValueError("link")
    with path.open("rb") as source:
        return decode(source.read(LIMIT + 1))


def timestamp(value, pattern=STAMP):
    tm = datetime.strptime(value, pattern)
    if tm.strftime(pattern) != value:
        raise ValueError("invalid time")
    return int(tm.replace(tzinfo=TZ).timestamp())


def from_month(value, checked):
    # Older NAS records store only MM-DD HH:MM, including across New Year.
    year = datetime.fromtimestamp(checked, TZ).year
    for candidate in (year, year - 1):
        try:
            sample = timestamp(str(candidate) + "-" + value, "%Y-%m-%d %H:%M")
        except (ValueError, TypeError):
            continue
        if checked - 366 * DAY < sample <= checked + 300:
            return sample
    return None


def number(value, integer=False):
    return (type(value) is int or (not integer and type(value) is float and math.isfinite(value))) and 0 <= value < 2**63


def field(out, src, name, dest=None, integer=True):
    value = src.get(name)
    if number(value, integer):
        out[dest or name] = value


def code(text):
    if not isinstance(text, str):
        return "other"
    if text in ISSUES:
        return text
    # No suffix, captured service name, filesystem path, or exception is exported.
    for kind, tests in (
        ("duplicate", ("旧服务", "重复的主控", "第二个 RustDesk", "旧阅读", "重新启用", "再次启动", "脚本重新出现")),
        ("backup_late", ("最新备份超过", "备份任务超过")),
        ("backup_failed", ("采集有异常", "缺少可用备份", "密文", "备份失败", "校验异常")),
        ("container", ("容器健康异常", "容器未运行")),
        ("service", ("未运行 ", "任务未启用", "最近任务异常", "系统服务或计时器", "归集上次运行异常", "复制任务异常")),
        ("disk", ("系统盘可用", "第二盘可用")),
        ("memory", ("可用内存低",)),
        ("load", ("CPU 或负载偏高",)),
        ("clock", ("时差",)),
        ("defender", ("Defender",)),
        ("log", ("日志",)),
        ("maintenance", ("轮转", "维护", "发布回退")),
    ):
        if any(label in text for label in tests):
            return kind
    return "other"


def safe_list(value):
    return value if isinstance(value, list) else []


def source_issues(nas):
    """Only explicit, unambiguous references may move a local NAS issue to its source."""
    by_host = defaultdict(set)
    moved = set()
    if not isinstance(nas, dict):
        return moved, by_host
    issues = safe_list(nas.get("issues"))
    by_index = defaultdict(list)
    for ref in safe_list(nas.get("sourceIssues")):
        if isinstance(ref, dict) and type(ref.get("index")) is int:
            by_index[ref["index"]].append(ref)
    for index, refs in by_index.items():
        if len(refs) != 1 or not 0 <= index < len(issues) or not isinstance(issues[index], str):
            continue
        kind = refs[0].get("kind")
        sources = safe_list(refs[0].get("hosts"))
        issue = issues[index]
        # Some legacy collection warnings also mention ciphertext. A separate
        # storage check, even with a misplaced reference, must stay on the NAS.
        storage = "校验异常" in issue or ("密文" in issue and "采集有异常" not in issue)
        if (storage or kind not in ("backup_failed", "backup_late") or code(issue) not in (kind, "other")
                or not sources or not all(sid in HOSTS[:-1] for sid in sources)):
            continue
        moved.add(index)
        for sid in sources:
            by_host[sid].add(kind)
    return moved, by_host


def host_row(sid, item, maintenance, checked):
    output = {"id": sid, "reachable": isinstance(item, dict) and bool(item), "issues": []}
    if not output["reachable"]:
        return output
    codes = {code(i) for i in safe_list(item.get("issues"))}
    if not isinstance(item.get("issues"), list):
        codes.add("other")
    for key in ("total", "free"):
        field(output, item, key)
    if not output.get("total") or output.get("free", 0) > output["total"] or "free" not in output:
        codes.add("other")
        output.pop("total", None)
        output.pop("free", None)
    if sid == "nas":
        field(output, item, "verified")
        field(output, item, "empty_books", "emptyBooks")
    else:
        for key in ("mem", "avail", "load", "logs"):
            field(output, item, key, integer=False)
        if not output.get("mem") or output.get("avail", 0) > output["mem"] or "avail" not in output:
            codes.add("other")
            output.pop("mem", None)
            output.pop("avail", None)
        if "load" not in output or sid == "ca" and output["load"] > 100:
            codes.add("other")
            output.pop("load", None)
        # The legacy monitor describes even one high sample as an issue.
        # Let the independent checker apply the sustained-condition rule.
        if "load" in output:
            codes.discard("load")
        if "mem" in output and "avail" in output:
            codes.discard("memory")
        for key in ("checks", "retained"):
            field(output, item, key)
        if sid == "ca":
            field(output, item, "rotated")
            info = item.get("defender")
            if isinstance(info, dict) and type(info.get("running")) is bool:
                status = {"running": info["running"]}
                if type(info.get("realtime")) is bool:
                    status["realtime"] = info["realtime"]
                field(status, info, "working", integer=False)
                if number(info.get("cpu")) and info["cpu"] <= 100:
                    field(status, info, "cpu", integer=False)
                output["defender"] = status
        else:
            for key in ("journal", "cap"):
                field(output, item, key, integer=False)
            for key in ("containers", "pending"):
                field(output, item, key)
        services = {}
        for srv in safe_list(item.get("services")):
            if (isinstance(srv, dict) and isinstance(srv.get("id"), str)
                    and srv["id"] in SERVICES and srv.get("state") in STATES):
                # Prefer the worst result when several checks share a public role.
                previous = services.get(srv["id"])
                severity = ("up", "unknown", "unexpected", "down")
                if previous is None or severity.index(srv["state"]) > severity.index(previous):
                    services[srv["id"]] = srv["state"]
        if services:
            output["services"] = [{"id": k, "state": v} for k, v in sorted(services.items())]
            if "down" in services.values():
                codes.discard("service")  # a concrete role already identifies this incident
            if services.get("legacy") == "unexpected":
                codes.discard("duplicate")
        if isinstance(maintenance, dict):
            try:
                day = timestamp(maintenance["day"], "%Y-%m-%d")
                if 0 < day <= checked:
                    output["maintainedAt"] = day  # Maintenance records are day precision.
                    field(output, maintenance, "bytes", "freedBytes")
            except (ValueError, KeyError, TypeError):
                pass
    output["issues"] = sorted(codes)
    return output


def policy_rows(items):
    allowed = {}
    if not isinstance(items, list) or len(items) > 96:
        raise ValueError("policy")
    for item in items:
        key = (item["host"], item["group"])
        if (key[0] not in HOSTS[:-1] or key[1] not in GROUPS or key in allowed
                or item["mode"] not in MODES):
            raise ValueError("policy")
        clean = dict(host=key[0], group=key[1], mode=item["mode"])
        for k in ("days", "months", "keep"):
            field(clean, item, k)
        allowed[key] = clean
    return allowed


def backup_rows(rows, policies, checked, extra):
    """Count retained versions, but all stage times belong to the current collection only."""
    grouped = defaultdict(lambda: defaultdict(list))
    for rec in rows:
        key = rec.get("sid"), rec.get("code")
        if key not in policies or rec.get("status") not in ("ok", "pending", "missing"):
            continue
        collected = timestamp(rec["stamp"])
        if 0 < collected <= checked:
            grouped[key][collected].append(rec)

    evidence = defaultdict(list)
    batch = datetime.fromtimestamp(checked, TZ).strftime(CHECKED)
    groups = extra.get("groups") if isinstance(extra, dict) and extra.get("checked") == batch else None
    for entry in safe_list(groups):
        if not isinstance(entry, dict):
            continue
        identity = entry.get("host"), entry.get("group"), entry.get("stamp")
        if all(isinstance(part, str) for part in identity) and identity[:2] in policies:
            evidence[identity].append(entry)

    out = []
    for key, rule in sorted(policies.items()):
        versions = grouped[key]
        good = {at for at, group in versions.items() if all(r["status"] == "ok" for r in group)}
        pending = sum(any(r["status"] == "pending" for r in group) for group in versions.values())
        row = dict(rule, versions=len(good), pending=pending, failed=False, empty=not good)
        out.append(row)
        if not versions:
            continue
        at = max(versions)
        row["collectedAt"] = at
        current = versions[at]
        matches = evidence[(*key, current[0]["stamp"])]
        row["failed"] = (any(r["status"] == "missing" for r in current)
                         or any(f.get("failed") is True for f in matches))
        if at not in good:
            continue
        # A ledger recheck proves decryption, never upload, presence or a restore.
        for record in current:
            try:
                verified = timestamp(record.get("checked"))
            except (TypeError, ValueError, OverflowError, OSError):
                continue
            if at <= verified <= checked:
                row["verifiedAt"] = max(verified, row.get("verifiedAt", 0))
        # Duplicated sidecar facts cannot grant success by file order. Keep explicit failures.
        if len(matches) != 1 or type(matches[0].get("failed", False)) is not bool:
            continue
        for name in ("uploadedAt", "presentAt", "verifiedAt", "drillAt"):
            value = matches[0].get(name)
            if number(value, True) and at <= value <= checked:
                row[name] = max(value, row.get(name, 0))
    return out


def snapshot(entry, policies=None, ledger=(), maintenance=None, extra=None, drills=None):
    checked = timestamp(entry["checked"], CHECKED)
    hosts = entry["hosts"]
    if type(entry["scheduled"]) is not bool or not isinstance(hosts, dict) or not isinstance(entry.get("issues"), list):
        raise ValueError("invalid snapshot")
    if not set(HOSTS).intersection(hosts) and not entry["issues"]:
        raise ValueError("invalid fleet")
    extra = extra if isinstance(extra, dict) and extra.get("checked") == entry["checked"] else {}
    addons = extra.get("hosts") if isinstance(extra.get("hosts"), dict) else {}
    moved, source_codes = source_issues(hosts.get("nas"))
    raw_issues = set()
    out = dict(v=1, checked=checked, scheduled=entry["scheduled"], hosts=[], backups=[], issues=[])
    for sid in HOSTS:
        item = hosts.get(sid)
        if isinstance(item, dict):
            raw_issues.update(s for s in safe_list(item.get("issues")) if isinstance(s, str))
            addon = addons.get(sid)
            item = dict(item)
            if sid == "nas" and moved:
                item["issues"] = [s for i, s in enumerate(item["issues"]) if i not in moved]
            if item and isinstance(addon, dict):
                # A malformed or partial supplement cannot erase a directly observed outage.
                item["services"] = safe_list(item.get("services")) + safe_list(addon.get("services"))
                field(item, addon, "retained")
        row = host_row(sid, item, (maintenance or {}).get(sid), checked)
        # An absent source stays unreachable. Its backup fault is independent of its offline state.
        row["issues"] = sorted(source_codes[sid].union(row["issues"]))
        out["hosts"].append(row)
    # The old generator mirrors every per-host issue with a local display name.
    # Missing hosts already have reachable=false. Never send the display names.
    unknown = {code(text) for text in entry["issues"] if isinstance(text, str)
               and text.split("\u3000", 1)[-1] not in raw_issues and "未能完成检查" not in text}
    unknown.update(x for x in safe_list(extra.get("issues")) if isinstance(x, str) and x in ISSUES)
    out["issues"] = sorted(unknown)
    nas = hosts.get("nas")
    when = extra.get("backupAt")
    if not number(when, True) and isinstance(nas, dict):
        when = from_month(nas.get("updated"), checked)
    if number(when, True) and 0 < when <= checked + 300:
        out["backupAt"] = min(when, checked)
    if policies:
        out["backups"] = backup_rows(ledger, policies, checked, extra)
    for name in ("drillAt", "pgDrillAt"):
        when = (drills or {}).get(name)
        if number(when, True) and 0 < when <= checked:
            out[name] = when
    return out
