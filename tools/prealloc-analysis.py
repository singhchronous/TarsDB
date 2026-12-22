#!/usr/bin/env python3
"""Summarises the `prealloc` suite of deploy/azure/node.sh (ADR 0060).

For each rate and setting of raft.preallocateBytes (0 = off, 65536 = on), and each round: the client's write
latencies, and on the leader the log's fsyncs a second, the disk writes each fsync cost (from /proc/diskstats),
and the share of fsyncs over 10 ms.

    tools/prealloc-analysis.py docs/results/2026-12-22-azure
"""
import re
import sys
from collections import defaultdict
from pathlib import Path


def latencies(report):
    """(achieved, p50, p99, p99.9, max, timed out) of the one row in a cluster report, in ms."""
    for line in report.read_text().splitlines():
        cells = [c.strip() for c in line.strip().strip("|").split("|")]
        if len(cells) == 7 and cells[0].replace(",", "").isdigit():
            writes = [int(v.replace(",", "")) / 1000 for v in cells[2].split(" / ")]
            return int(cells[1].replace(",", "")), *writes, int(cells[5].replace(",", ""))
    raise ValueError(f"no result row in {report}")


def leader(report):
    match = re.search(r"leader node (\d)", report.read_text())
    return int(match[1])


def metrics(path):
    """Every sample of a Prometheus text file: {metric name with labels: value}."""
    out = {}
    for line in path.read_text().splitlines():
        if line and not line.startswith("#"):
            name, value = line.rsplit(" ", 1)
            out[name] = float(value)
    return out


def flush_stats(before, after):
    """(fsyncs, share over 10 ms) between two scrapes of one node."""
    def get(m, suffix):
        return next((v for k, v in m.items() if k.startswith("tars_log_flush_seconds" + suffix)), 0.0)

    count = get(after, "_count") - get(before, "_count")
    slow = 0.0
    for key, value in after.items():
        if key.startswith("tars_log_flush_seconds_bucket") and 'le="0.01"' in key:
            slow = count - (value - before.get(key, 0.0))
    return count, (slow / count if count else 0.0)


def disk_writes(before, after):
    """Writes completed (field 8 of /proc/diskstats) between two readings: the log's, and also the engine's
    flushes and compactions, which are few next to them."""
    def writes(path):
        fields = path.read_text().split()
        return int(fields[7]) if len(fields) > 7 else 0

    return writes(after) - writes(before)


def main(folder):
    folder = Path(folder)
    rows = defaultdict(list)
    for report in sorted(folder.glob("prealloc-*-r*-*.md")):
        setting, rnd, rate = re.match(r"prealloc-(\d+)-r(\d+)-(\d+)\.md", report.name).groups()
        stem = report.with_suffix("").name
        node = leader(report)
        command = report.read_text()
        # the warm-up and the measurement both fall between the scrapes
        duration = sum(float(re.search(rf"--{flag} (\d+)", command)[1]) for flag in ("warmup", "duration"))
        before = metrics(folder / f"{stem}-before-node{node}.prom")
        after = metrics(folder / f"{stem}-after-node{node}.prom")
        fsyncs, slow = flush_stats(before, after)
        writes = disk_writes(folder / f"{stem}-before-node{node}.disk", folder / f"{stem}-after-node{node}.disk")
        rows[(int(rate), int(setting))].append(
            (int(rnd), *latencies(report), fsyncs / duration, writes / fsyncs if fsyncs else 0.0, slow * 100))

    print("| writes/s | zeros ahead | round | achieved/s | p50 / p99 / p99.9 / max ms | timed out "
          "| leader fsyncs/s | disk writes per fsync | fsyncs over 10 ms |")
    print("|---:|---|---:|---:|---|---:|---:|---:|---:|")
    for (rate, setting), runs in sorted(rows.items()):
        for rnd, achieved, p50, p99, p999, top, timed_out, per_second, per_fsync, slow in sorted(runs):
            print(f"| {rate:,} | {'64 KiB' if setting else 'off'} | {rnd} | {achieved:,} "
                  f"| {p50:.1f} / {p99:.1f} / {p999:.1f} / {top:.0f} | {timed_out:,} "
                  f"| {per_second:,.0f} | {per_fsync:.2f} | {slow:.2f}% |")


if __name__ == "__main__":
    main(sys.argv[1] if len(sys.argv) > 1 else "docs/results")
