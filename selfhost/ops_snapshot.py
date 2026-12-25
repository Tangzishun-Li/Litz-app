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
            if isinstance(srv, dict) and srv.get("id") in SERVICES and srv.get("state") in STATES:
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
    """Only ledger metadata. Rechecks update checked, so it is never an upload time."""
    grouped = defaultdict(list)
    for rec in rows:
        key = rec.get("sid"), rec.get("code")
        if key not in policies or rec.get("status") not in ("ok", "pending", "missing", "expired"):
            continue
        collected = timestamp(rec["stamp"])
        if 0 < collected <= checked and rec["status"] != "expired":
            grouped[key].append((collected, rec))
    evidence = {}
    for entry in safe_list(extra.get("groups")):
        if isinstance(entry, dict):
            evidence[entry.get("host"), entry.get("group")] = entry
    out = []
    for key, rule in sorted(policies.items()):
        records = sorted(grouped[key], key=lambda pair: pair[0], reverse=True)
        good = [(at, r) for at, r in records if r["status"] == "ok"]
        facts = evidence.get(key, {})
        latest = good[0][1] if good else None
        facts_match = latest is not None and facts.get("stamp") == latest["stamp"]
        row = dict(rule, versions=len(good), pending=sum(r["status"] == "pending" for _, r in records),
                   failed=(facts_match and facts.get("failed") is True) or
                          bool(records and records[0][1]["status"] == "missing"),
                   empty=not good)
        if records:
            row["collectedAt"] = records[0][0]
        if good:
            at, latest = good[0]
            if "checked" in latest:
                verified = timestamp(latest["checked"])
                if at <= verified <= checked:
                    row["verifiedAt"] = verified
            if facts_match:
                for name in ("uploadedAt", "presentAt", "drillAt"):
                    value = facts.get(name)
                    if number(value, True) and at <= value <= checked:
                        row[name] = value
        out.append(row)
    return out


def snapshot(entry, policies=None, ledger=(), maintenance=None, extra=None, drills=None):
    checked = timestamp(entry["checked"], CHECKED)
    hosts = entry["hosts"]
    if type(entry["scheduled"]) is not bool or not isinstance(hosts, dict) or not isinstance(entry.get("issues"), list):
        raise ValueError("invalid snapshot")
    if not set(HOSTS).intersection(hosts) and not entry["issues"]:
        raise ValueError("invalid fleet")
    extra = extra if extra and extra.get("checked") == entry["checked"] else {}
    raw_issues = set()
    out = dict(v=1, checked=checked, scheduled=entry["scheduled"], hosts=[], backups=[], issues=[])
    for sid in HOSTS:
        item = hosts.get(sid)
        if isinstance(item, dict):
            raw_issues.update(s for s in safe_list(item.get("issues")) if isinstance(s, str))
            addon = extra.get("hosts", {}).get(sid, {})
            item = dict(item)
            for name in ("services", "retained"):
                if name in addon:
                    item[name] = addon[name]
        out["hosts"].append(host_row(sid, item, (maintenance or {}).get(sid), checked))
    # The old generator mirrors every per-host issue with a local display name.
    # Missing hosts already have reachable=false. Never send the display names.
    unknown = {code(text) for text in entry["issues"] if isinstance(text, str)
               and text.split("\u3000", 1)[-1] not in raw_issues and "未能完成检查" not in text}
    unknown.update(x for x in safe_list(extra.get("issues")) if x in ISSUES)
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
