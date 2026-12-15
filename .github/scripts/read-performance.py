"""Validate full emulator samples and make a noisy slowdown visible in the run summary."""
from pathlib import Path
import json
import statistics
import sys

# First complete API 35 measurement from commit 95d361c. Different hosted runners
# can have different speeds. Only malformed runs or navigation errors block CI.
REFERENCE = "https://github.com/Tangzishun-Li/Litz-app/actions/runs/49454472492"
# For text we compare only the Canvas timestamps measured with the Android frame clock.
PAINT_REFERENCE = "https://github.com/Tangzishun-Li/Litz-app/actions/runs/49482142279"
SCENARIOS = {
    "shelf1000": ("千本书架跨位置跳转", 12, 359),
    "pages": ("长章连续翻页", 100, 33),
    "chapters": ("连续跨章", 20, 50),
}


def median(rows, field):
    return statistics.median(int(sample[field]) for sample in rows)


def read(path):
    rows = {name: [] for name in SCENARIOS}
    for line in path.read_text(encoding="utf-8").splitlines():
        if not line.startswith("reader52="):
            continue
        fields = dict(part.split("=", 1) for part in line.split())
        rows[fields["reader52"]].append(fields)
    for name, group in rows.items():
        if sorted(int(row["round"]) for row in group) != [1, 2, 3, 4, 5]:
            raise SystemExit(f"Missing round in {name}")
        for sample in group:
            if int(sample["events"]) != SCENARIOS[name][1]:
                raise SystemExit(f"Incomplete interaction count in {name}")
            if not 0 <= int(sample["interactionMedianMs"]) <= int(sample["interactionP95Ms"]):
                raise SystemExit(f"Invalid timing in {name}")
            if name in ("pages", "chapters") and (
                int(sample.get("paintEvents", 0)) != SCENARIOS[name][1]
                or not 0 < int(sample["paintMedianMs"]) <= int(sample["paintP95Ms"])
            ):
                raise SystemExit(f"Missing requested page draws in {name}")
            if int(sample["peakMiB"]) <= 0:
                raise SystemExit(f"No PSS data in {name}")
    return rows


def summary(path):
    groups = read(path)
    out = {}
    print("\n### 阅读交互测量\n")
    print("| 情景 | 轮次 × 操作 | 操作中位数 | 操作 p95 | 到绘制中位数 / p95 | 绘帧 p95 | 峰值 PSS | 同口径对比 |")
    print("|---|---:|---:|---:|---:|---:|---:|---:|")
    for name, (caption, n, baseline) in SCENARIOS.items():
        rows = groups[name]
        latency = median(rows, "interactionMedianMs")
        p95 = median(rows, "interactionP95Ms")
        valid = [row for row in rows if int(row["frames"]) > 0]
        frame = median(valid, "frameP95Ms") if valid else None
        peak = max(int(row["peakMiB"]) for row in rows)
        comparable = median(rows, "paintMedianMs") if "paintEvents" in rows[0] else latency
        delta = comparable / baseline - 1
        review = " · 复核" if delta > 0.10 else ""
        frames = f"{frame:g} ms" if frame is not None else "无硬件帧报告"
        painted = "—"
        if "paintEvents" in rows[0]:
            painted = f"{median(rows, 'paintMedianMs')} / {median(rows, 'paintP95Ms')} ms"
        print(f"| {caption} | 5 × {n} | {latency} ms | {p95} ms | {painted} | {frames} | {peak} MiB | {delta:+.1%}{review} |")
        out[name] = dict(interactionMedianMs=latency, interactionP95Ms=p95, frameP95Ms=frame,
                         peakMiB=peak, referenceMedianMs=baseline, referenceField="paintMedianMs" if "paintEvents" in rows[0] else "interactionMedianMs", review=bool(review))
        if "paintEvents" in rows[0]:
            out[name].update(paintMedianMs=median(rows, "paintMedianMs"), paintP95Ms=median(rows, "paintP95Ms"))
    print(f"\n同一台模拟器热身后测 5 轮，耗时列取各轮统计值的中位数，峰值取采样最大值。书架比较[定位]({REFERENCE})，翻页与跨章比较[真实时钟的到绘制耗时]({PAINT_REFERENCE})。")
    print("不同云端主机速度有波动。书架操作计至目标行出现，正文操作计至命令交给主线程。到绘制计至该页全部字形在 Canvas 提交，不含屏幕合成。绘帧来自 Android FrameMetrics。错页、未绘制、超时、崩溃或样本缺失会阻断检查。")
    path.with_name("reader-timings.json").write_text(json.dumps(out, indent=2) + "\n", encoding="utf-8")


if __name__ == "__main__":
    summary(Path(sys.argv[1]))
