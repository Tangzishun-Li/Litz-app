"""Short, dependency-free summary for hosted runs."""
from pathlib import Path
import xml.etree.ElementTree as ET
import collections
import os

counts=collections.Counter()
for path in sorted(Path("app/build/test-results/testDebugUnitTest").glob("TEST-*.xml")):
    suite=ET.parse(path).getroot()
    counts.update({k:int(suite.get(k,"0")) for k in ("tests","skipped","errors","failures")})
print(f"\n\n## JVM 单元测试\n\n执行 {counts['tests']} 项，失败 {counts['failures']} 项，错误 {counts['errors']} 项，跳过 {counts['skipped']} 项。\n")
lint=Path("app/build/reports/lint-results-release.xml")
mode = os.environ.get("BUILD_KIND", "release")
if mode not in {"jvm", "debug", "release"}:
    raise SystemExit("Unknown Android build kind")
if mode != "release":
    print("本轮未选发布版 lint。")
elif lint.exists():
    issues=collections.Counter(t.get("severity") for t in ET.parse(lint).getroot().iter("issue"))
    print(f"Lint 报告含 {issues['Error']+issues['Fatal']} 个错误，{issues['Warning']} 条警告。")
if not counts["tests"] or counts["errors"] or counts["failures"] or counts["skipped"] or (mode == "release" and not lint.exists()):
    raise SystemExit("Missing or unsuccessful Android tests or lint report")
