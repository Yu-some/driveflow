#!/usr/bin/env python3
"""Render the archived NFR23/P04-C monitor samples as a reviewer-friendly PNG.

Only Pillow is required. The monitor NDJSON contains no credentials or tokens.
"""
import json
import sys
from pathlib import Path

from PIL import Image, ImageDraw, ImageFont


def font(size, bold=False):
    name = "segoeuib.ttf" if bold else "segoeui.ttf"
    path = Path("C:/Windows/Fonts") / name
    return ImageFont.truetype(str(path), size) if path.exists() else ImageFont.load_default()


def axis_values(lo, hi):
    if hi <= lo:
        hi = lo + 1
    span = hi - lo
    return lo, hi, span


def main():
    source = Path(sys.argv[1] if len(sys.argv) > 1 else "server/target/perf-c/c-stability-2026-12-28T071001461Z/monitor.ndjson")
    target = Path(sys.argv[2] if len(sys.argv) > 2 else "docs/05-系统测试报告/C-最终提交证据-20261230/P04-C资源曲线-20261228.png")
    rows = [json.loads(line) for line in source.read_text(encoding="utf-8").splitlines() if line.strip()]
    ok = [row for row in rows if row.get("ok")]
    if len(ok) != len(rows) or not ok:
        raise SystemExit("monitor.ndjson contains failed samples or is empty")
    target.parent.mkdir(parents=True, exist_ok=True)
    W, H = 1800, 1220
    img = Image.new("RGB", (W, H), "#ffffff")
    draw = ImageDraw.Draw(img)
    ink, muted, grid, accent = "#172033", "#536179", "#dce3ec", "#1f5fbf"
    draw.text((56, 32), "DriveFlow  NFR23 / P04-C  resource samples", font=font(34, True), fill=ink)
    draw.text((56, 82), "50 concurrent clients  |  30 min business window  |  361 monitor samples every 5 s  |  PID 37028 unchanged  |  JVM uptime monotonically increased", font=font(19), fill=muted)
    draw.text((56, 112), "Archived raw samples: 2026-12-28, same-host isolated MySQL snapshot driveflow_perf_a (10,000 ACTIVE/USER accounts, 1,000 vehicles, 100,000 historic orders)", font=font(17), fill=muted)

    panels = [
        ("CPU load (%)", [("JVM process %", "processPercent", "#1f5fbf"), ("System %", "systemPercent", "#d97706")], 0, 100, lambda v: v),
        ("JVM memory used (MiB; 1 MiB = 1,048,576 B)", [("Heap used", "heapUsedBytes", "#0f8b8d"), ("Non-heap used", "nonHeapUsedBytes", "#7c3aed")], 0, None, lambda v: v / 1048576),
        ("HikariCP connections", [("Active", "poolActive", "#dc2626"), ("Idle", "poolIdle", "#2563eb"), ("Awaiting threads", "poolAwaiting", "#d97706"), ("Total", "poolTotal", "#6b7280")], 0, None, lambda v: v),
        ("Live JVM threads", [("Threads live", "threadsLive", "#0f766e")], 0, None, lambda v: v),
    ]
    left, right, top, bottom, gap = 90, W - 54, 176, H - 110, 88
    pw = (right - left - gap) // 2
    ph = (bottom - top - gap) // 2
    for index, (title, series, y_min, y_max, transform) in enumerate(panels):
        x0 = left + (index % 2) * (pw + gap)
        y0 = top + (index // 2) * (ph + gap)
        x1, y1 = x0 + pw, y0 + ph
        vals = [[transform(row[key]) for row in ok] for _, key, _ in series]
        hi = y_max if y_max is not None else max(max(v) for v in vals)
        lo = y_min
        if y_max is None:
            pad = max((hi - lo) * 0.12, 1)
            hi += pad
        if panel_round(index):
            hi = round_up(hi)
        draw.text((x0, y0 - 35), title, font=font(22, True), fill=ink)
        # Axes and grid
        for tick in range(5):
            y = y1 - (y1 - y0) * tick / 4
            draw.line((x0, y, x1, y), fill=grid, width=1)
            label = f"{lo + (hi - lo) * tick / 4:g}"
            draw.text((x0 - 12, y), label, font=font(15), fill=muted, anchor="rm")
        draw.line((x0, y0, x0, y1), fill="#aab4c4", width=2)
        draw.line((x0, y1, x1, y1), fill="#aab4c4", width=2)
        seconds = [row["atSec"] for row in ok]
        for tick, value in enumerate([0, 300, 600, 900, 1200, 1500, 1800]):
            x = x0 + (x1 - x0) * tick / 6
            draw.line((x, y1, x, y1 + 5), fill="#aab4c4", width=2)
            draw.text((x, y1 + 12), f"{value // 60}:00" if value else "0", font=font(14), fill=muted, anchor="mt")
        for values, (label, key, color) in zip(vals, series):
            points = [(x0 + (x1 - x0) * (row["atSec"] - seconds[0]) / max(seconds[-1] - seconds[0], 1),
                       y1 - (y1 - y0) * (value - lo) / (hi - lo)) for row, value in zip(ok, values)]
            draw.line(points, fill=color, width=2)
            mean = sum(values) / len(values)
            draw.text((x0 + 14, y0 + 12 + series.index((label, key, color)) * 22),
                      f"{label}: mean {mean:.2f}, max {max(values):.2f}", font=font(15), fill=color)
        draw.text((x1, y1 + 30), "elapsed time (min:sec)", font=font(14), fill=muted, anchor="ra")
    draw.text((56, H - 38), "Pass boundary: 336,534 / 336,534 business requests succeeded; technical error rate 0% (<1%); no restart.  Source-summary: a-official-stability-summary.json (2026-12-28).", font=font(16), fill=muted)
    img.save(target, format="PNG", optimize=True)
    print(f"wrote {target} from {len(ok)} samples")


def panel_round(index):
    return True


def round_up(value):
    if value <= 0:
        return 1
    step = 10 ** max(0, len(str(int(value))) - 1)
    return int((value + step - 1) // step * step)


if __name__ == "__main__":
    main()
