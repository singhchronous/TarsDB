#!/usr/bin/env python3
"""Latency against offered load, one chart per workload mix, from a results folder (design 15.7).

    tools/results-charts.py docs/results/2026-12-22-azure

Reads tars-<mix>.md and etcd-<mix>.md (the tables `tars-bench cluster` writes) and writes <mix>.svg beside them:
p50 and p99 of each system against offered operations per second, both axes logarithmic. Writes are plotted
for the write mix, reads for the read mix, and all operations' slower half (writes) for the mixed ones. Plain
SVG, no plotting library, so the charts can be rebuilt anywhere and render on GitHub.
"""
import math
import pathlib
import sys

W, H = 640, 400
LEFT, RIGHT, TOP, BOTTOM = 70, 150, 40, 50
SYSTEMS = {"tars": ("TarsDB", "#1f6feb"), "etcd": ("etcd", "#d1242f")}


def table(path):
    """Rows of (offered, achieved, writes [p50, p99, p99.9, max] µs, reads [...] µs)."""
    rows = []
    for line in path.read_text().splitlines():
        cells = [c.strip() for c in line.strip().strip("|").split("|")]
        if len(cells) != 7 or not cells[0].replace(",", "").isdigit():
            continue
        def pct(cell):
            return [int(v.replace(",", "")) for v in cell.split("/")] if cell else None
        rows.append((int(cells[0].replace(",", "")), float(cells[1].replace(",", "")), pct(cells[2]), pct(cells[3])))
    return rows


def chart(mix, series, out):
    xs = [x for points in series.values() for x, _, _ in points]
    ys = [y for points in series.values() for _, p50, p99 in points for y in (p50, p99)]
    x0, x1 = math.log10(min(xs)), math.log10(max(xs))
    y0, y1 = math.floor(math.log10(min(ys))), math.ceil(math.log10(max(ys)))

    def px(x):
        return LEFT + (math.log10(x) - x0) / (x1 - x0) * (W - LEFT - RIGHT)

    def py(y):
        return H - BOTTOM - (math.log10(y) - y0) / (y1 - y0) * (H - TOP - BOTTOM)

    what = {"write": "writes", "read": "reads"}.get(mix, "writes")
    s = [f'<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 {W} {H}" font-family="sans-serif" font-size="12">',
         f'<rect width="{W}" height="{H}" fill="white"/>',
         f'<text x="{LEFT}" y="22" font-size="14" font-weight="bold">{mix}: latency of {what} against offered load</text>']
    for e in range(y0, y1 + 1):
        y = py(10 ** e)
        label = f"{10 ** e // 1000:,} ms" if e >= 3 else f"{10 ** e} µs"
        s.append(f'<line x1="{LEFT}" x2="{W - RIGHT}" y1="{y:.1f}" y2="{y:.1f}" stroke="#ddd"/>')
        s.append(f'<text x="{LEFT - 6}" y="{y + 4:.1f}" text-anchor="end" fill="#555">{label}</text>')
    for x in sorted(set(xs)):
        s.append(f'<line x1="{px(x):.1f}" x2="{px(x):.1f}" y1="{TOP}" y2="{H - BOTTOM}" stroke="#eee"/>')
        s.append(f'<text x="{px(x):.1f}" y="{H - BOTTOM + 16}" text-anchor="middle" fill="#555">{x:,}</text>')
    s.append(f'<text x="{(LEFT + W - RIGHT) / 2}" y="{H - 10}" text-anchor="middle">offered operations per second</text>')
    legend = TOP + 10
    for key, points in series.items():
        name, colour = SYSTEMS[key]
        for i, (dash, label) in enumerate((("", "p50"), ("6,4", "p99"))):
            path = " ".join(f"{'M' if j == 0 else 'L'}{px(p[0]):.1f},{py(p[i + 1]):.1f}" for j, p in enumerate(points))
            s.append(f'<path d="{path}" fill="none" stroke="{colour}" stroke-width="2" stroke-dasharray="{dash}"/>')
            for x, p50, p99 in points:
                s.append(f'<circle cx="{px(x):.1f}" cy="{py((p50, p99)[i]):.1f}" r="3" fill="{colour}"/>')
            s.append(f'<line x1="{W - RIGHT + 12}" x2="{W - RIGHT + 40}" y1="{legend}" y2="{legend}" '
                     f'stroke="{colour}" stroke-width="2" stroke-dasharray="{dash}"/>')
            s.append(f'<text x="{W - RIGHT + 46}" y="{legend + 4}">{name} {label}</text>')
            legend += 20
    s.append("</svg>")
    out.write_text("\n".join(s) + "\n")


def main(folder):
    folder = pathlib.Path(folder)
    for mix in ("write", "read", "ycsb-a", "ycsb-b"):
        series = {}
        for key in SYSTEMS:
            path = folder / f"{key}-{mix}.md"
            if path.exists():
                column = 3 if mix == "read" else 2
                series[key] = [(r[0], r[column][0], r[column][1]) for r in table(path) if r[column]]
        if series:
            chart(mix, series, folder / f"{mix}.svg")
            print(folder / f"{mix}.svg")


if __name__ == "__main__":
    main(sys.argv[1] if len(sys.argv) > 1 else ".")
