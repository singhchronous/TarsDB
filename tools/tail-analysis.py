#!/usr/bin/env python3
"""What slow writes coincide with, from a results folder of the `tail` suite (ADR 0059).

    tools/tail-analysis.py docs/results/<date>-azure

For each offered rate: where the time of a write goes on the server (the leader's own request histogram,
against what the client saw), and for every slow write (10 ms or more, from tail-<rate>-slow.csv) whether
its time span overlaps a GC pause in any of the four JVMs (gc-*.log), or a half-second sample in which a
node flushed its memtable, compacted, stalled writes, or took long over its log fsyncs (tail-samples.txt).
"""
import collections
import datetime
import pathlib
import re
import sys

GC = re.compile(r"^\[(\S+)\]\[[\d.]+s\] GC\(\d+\) (Pause \S+(?: \([^)]*\))*).* ([\d.]+)ms$")
SAMPLE = re.compile(r'^(\d+) (node\d) (\w+)\{([^}]*)\} (\S+)$')


def gc_pauses(folder):
    """(jvm, start ms, end ms, what) for every pause; the log time is when the pause ended."""
    pauses = []
    for path in folder.glob("gc-*.log"):
        jvm = re.sub(r"-\d+$", "", path.stem[3:])
        for line in path.read_text().splitlines():
            m = GC.match(line)
            if m:
                end = datetime.datetime.strptime(m[1], "%Y-%m-%dT%H:%M:%S.%f%z").timestamp() * 1000
                pauses.append((jvm, end - float(m[3]), end, f"{m[2]} {float(m[3]):.1f} ms"))
    return pauses


def samples(folder):
    """{(node, metric, labels): [(ms, value)]} from the half-second samples."""
    series = collections.defaultdict(list)
    path = folder / "tail-samples.txt"
    for line in path.read_text().splitlines() if path.exists() else []:
        m = SAMPLE.match(line)
        if m:
            series[(m[2], m[3], m[4])].append((int(m[1]), float(m[5])))
    return series


def events(series):
    """(node, start ms, end ms, what) for each sample interval in which something happened on a node."""
    found = []
    by_node = collections.defaultdict(dict)
    for (node, metric, labels), points in series.items():
        by_node[node][(metric, labels)] = points
    for node, metrics in by_node.items():
        for (metric, labels), points in metrics.items():
            for (t0, v0), (t1, v1) in zip(points, points[1:]):
                if metric in ("tars_engine_flushes_total", "tars_engine_compactions_total") and v1 > v0:
                    found.append((node, t0, t1, metric.split("_")[2] + f" +{v1 - v0:.0f}"))
                if metric == "tars_engine_write_stall" and 'state="none"' not in labels and v1 > 0:
                    found.append((node, t0, t1, "write stall " + labels.split("state=")[1]))
        sums = metrics.get(("tars_log_flush_seconds_sum", f'node="{node[4:]}"'), [])
        counts = metrics.get(("tars_log_flush_seconds_count", f'node="{node[4:]}"'), [])
        for (t0, s0), (t1, s1), (_, c0), (_, c1) in zip(sums, sums[1:], counts, counts[1:]):
            if c1 > c0 and (s1 - s0) / (c1 - c0) > 0.005:
                found.append((node, t0, t1, f"log fsync averaging {(s1 - s0) / (c1 - c0) * 1000:.1f} ms"))
    return found


def server_side(folder, rate):
    """The leader's put latency from its own histogram: count, and the fraction at 25 ms or more."""
    rows = []
    for node in (1, 2, 3):
        before, after = (folder / f"tail-{rate}-{w}-node{node}.prom" for w in ("before", "after"))
        if not before.exists() or not after.exists():
            continue

        def buckets(path):
            out = {}
            for line in path.read_text().splitlines():
                m = re.match(r'tars_request_seconds_bucket\{node="\d",op="put",le="([^"]+)"\} (\d+)', line)
                if m:
                    out[m[1]] = int(m[2])
            return out
        b, a = buckets(before), buckets(after)
        total = a.get("+Inf", 0) - b.get("+Inf", 0)
        if total > 0:
            fast = a.get("0.025", 0) - b.get("0.025", 0)
            rows.append(f"node {node}: {total} writes served, {100 * (total - fast) / total:.2f}% over 25 ms")
    return rows


def main(folder):
    folder = pathlib.Path(folder)
    pauses = gc_pauses(folder)
    happenings = events(samples(folder))
    for slow_file in sorted(folder.glob("tail-*-slow.csv"), key=lambda p: int(p.name.split("-")[1])):
        rate = slow_file.name.split("-")[1]
        slow = [line.split(",") for line in slow_file.read_text().splitlines() if line.endswith(",w")]
        report = folder / f"tail-{rate}.md"
        print(f"## {rate} writes a second")
        for line in report.read_text().splitlines() if report.exists() else []:
            if line.startswith("| ") and line[2].isdigit():
                print("client saw:", line)
        for row in server_side(folder, rate):
            print("server:", row)
        print(f"slow writes (10 ms or more): {len(slow)}")
        if not slow:
            print()
            continue
        causes = collections.Counter()
        explained = 0
        for _, due, micros, _ in slow:
            start, end = int(due), int(due) + int(micros) / 1000
            hits = {f"GC {jvm}" for jvm, s, e, _ in pauses if s < end and e > start}
            hits |= {f"{what.split(' +')[0].split(' averaging')[0]} {node}" for node, s, e, what in happenings
                     if s < end and e > start}
            explained += bool(hits)
            causes.update(hits)
        print(f"overlapping something: {explained} ({100 * explained / len(slow):.0f}%)")
        for cause, n in causes.most_common(12):
            print(f"  {n:6d}  {cause}")
        # The slow writes in time: one line per second that had any, to see whether they come in bursts.
        per_second = collections.Counter(int(due) // 1000 for _, due, _, _ in slow)
        worst = max(int(m) for _, _, m, _ in slow) / 1000
        print(f"seconds with slow writes: {len(per_second)}; worst {worst:.0f} ms; busiest seconds:",
              ", ".join(f"{n}" for _, n in per_second.most_common(8)))
        print()
    print("## GC pauses over 10 ms")
    for jvm, s, e, what in sorted(pauses, key=lambda p: p[1]):
        if e - s >= 10:
            print(f"  {datetime.datetime.fromtimestamp(s / 1000).time()}  {jvm:10s} {what}")


if __name__ == "__main__":
    main(sys.argv[1] if len(sys.argv) > 1 else ".")
