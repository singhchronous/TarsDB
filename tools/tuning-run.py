#!/usr/bin/env python3
"""One measured run of a tuning experiment (design 15.5, ADR 0057).

Starts the native cluster with the given JVM flags, warms it up, snapshots every node's /metrics, offers a
fixed open-loop load, snapshots again, and prints what the run cost per request served:

    tools/tuning-run.py --label g1 --rate 1500 --seconds 25 -- -XX:+UseG1GC

With --flame PREFIX it then profiles the leader in a separate pass, under the same load, writing
PREFIX-cpu.html and PREFIX-alloc.html (async-profiler; set ASPROF to its asprof binary). Profiling pauses the
node, so those minutes never count towards the latency figures.

Needs the jars built (mvn package) and the Docker cluster stopped (same ports).
"""
import argparse, json, os, re, subprocess, sys, time, urllib.request

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
JAVA = os.path.join(os.environ["JAVA_HOME"], "bin", "java") if "JAVA_HOME" in os.environ else "java"
SAMPLE = re.compile(r'^([a-z_]+)(\{[^}]*\})? (\S+)$')


def scrape(port):
    text = urllib.request.urlopen(f"http://localhost:{port}/metrics", timeout=5).read().decode()
    out = {}
    for line in text.splitlines():
        m = SAMPLE.match(line)
        if m:
            out[m.group(1) + (m.group(2) or "")] = float(m.group(3))
    return out


def total(sample, name, where=""):
    return sum(v for k, v in sample.items() if k.split("{")[0] == name and where in k)


def bench(rate, seconds, mix, warmup):
    cmd = [JAVA, "-jar", "tars-bench/target/tars-bench.jar", "cluster", "--rates", str(rate), "--mix", mix,
           "--warmup", str(warmup), "--duration", str(seconds), "--keys", "5000"]
    out = subprocess.run(cmd, cwd=ROOT, capture_output=True, text=True, check=True).stdout
    return [l for l in out.splitlines() if l.startswith("| ") and l[2].isdigit()][-1]


def flame(a, after):
    asprof = os.environ.get("ASPROF", os.path.expanduser("~/tools/async-profiler-4.6-macos/bin/asprof"))
    native = os.environ.get("TARS_NATIVE_DIR", os.path.join(os.environ.get("TMPDIR", "/tmp"), "tarsdb-native"))
    leader = max(after, key=lambda n: total(after[n], "tars_requests_total"))
    pid = open(os.path.join(native, f"node{leader}.pid")).read().strip()
    cmd = [JAVA, "-jar", "tars-bench/target/tars-bench.jar", "cluster", "--rates", str(a.rate), "--mix", a.mix,
           "--warmup", "0", "--duration", "30", "--keys", "5000"]
    load = subprocess.Popen(cmd, cwd=ROOT, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
    try:
        time.sleep(5)
        for event in ("cpu", "alloc"):
            subprocess.run([asprof, "-e", event, "-d", "10", "--title", f"{a.label} {event}",
                            "-f", os.path.abspath(f"{a.flame}-{event}.html"), pid],
                           check=True, stdout=subprocess.DEVNULL)
    finally:
        load.wait()


def gc_by_collector(d):
    """Collections and their total and largest-bucket time, summed over nodes, by collector name."""
    out = {}
    for n in d:
        for k, v in d[n].items():
            m = re.match(r'tars_jvm_gc_seconds_(count|sum)\{.*collector="([^"]*)"', k)
            if m:
                entry = out.setdefault(m.group(2), {"count": 0, "seconds": 0.0})
                entry["count" if m.group(1) == "count" else "seconds"] += v
    return out


def main():
    p = argparse.ArgumentParser()
    p.add_argument("--label", required=True)
    p.add_argument("--rate", type=int, default=1500)
    p.add_argument("--seconds", type=int, default=25)
    p.add_argument("--mix", default="ycsb-a")
    p.add_argument("--flame", help="also write PREFIX-cpu.html and PREFIX-alloc.html")
    p.add_argument("jvm", nargs="*")
    a = p.parse_args()
    subprocess.run([os.path.join(ROOT, "deploy/native-cluster.sh"), "start", *a.jvm], check=True,
                   stdout=subprocess.DEVNULL)
    try:
        bench(a.rate, 10, a.mix, 0)  # warm-up run: the JIT compiles, the keys get written
        before = {n: scrape(7200 + n) for n in (1, 2, 3)}
        row = bench(a.rate, a.seconds, a.mix, 2)
        after = {n: scrape(7200 + n) for n in (1, 2, 3)}
        if a.flame:
            flame(a, after)
    finally:
        subprocess.run([os.path.join(ROOT, "deploy/native-cluster.sh"), "stop"], check=False)
    d = {n: {k: after[n].get(k, 0) - before[n].get(k, 0) for k in after[n]} for n in after}
    leader = max(d, key=lambda n: total(d[n], "tars_requests_total"))
    served = total(d[leader], "tars_requests_total")
    result = {
        "label": a.label, "jvm": " ".join(a.jvm), "rate": a.rate, "mix": a.mix, "bench_row": row,
        "served": served, "leader": leader,
        "leader_alloc_bytes_per_req": total(d[leader], "tars_jvm_allocated_bytes_total") / served,
        "all_alloc_bytes_per_req": sum(total(d[n], "tars_jvm_allocated_bytes_total") for n in d) / served,
        "leader_cpu_us_per_req": 1e6 * total(d[leader], "tars_process_cpu_seconds_total") / served,
        "all_cpu_us_per_req": 1e6 * sum(total(d[n], "tars_process_cpu_seconds_total") for n in d) / served,
        "gc_count_all": sum(total(d[n], "tars_jvm_gc_seconds_count") for n in d),
        "gc_seconds_all": sum(total(d[n], "tars_jvm_gc_seconds_sum") for n in d),
        "leader_flushes": total(d[leader], "tars_log_flush_seconds_count"),
        "flush_ms_avg": {n: 1000 * total(d[n], "tars_log_flush_seconds_sum")
                         / max(1, total(d[n], "tars_log_flush_seconds_count")) for n in d},
        "flushes": {n: total(d[n], "tars_log_flush_seconds_count") for n in d},
        "records_per_flush": {n: total(d[n], "tars_log_records_per_flush_sum")
                              / max(1, total(d[n], "tars_log_records_per_flush_count")) for n in d},
        "put_ms_avg_at_leader": 1000 * total(d[leader], "tars_request_seconds_sum", 'op="put"')
                                / max(1, total(d[leader], "tars_request_seconds_count", 'op="put"')),
        "gc_by_collector": gc_by_collector(d),
        "heap_used_mb_end": {n: after[n].get(f'tars_jvm_memory_used_bytes{{node="{n}",area="heap"}}', 0) / 2**20
                             for n in after},
        "leader_sent_bytes_per_req": total(d[leader], "tars_net_sent_bytes_total") / served,
        "leader_frames_per_req": total(d[leader], "tars_net_sent_total") / served,
    }
    print(json.dumps(result))


if __name__ == "__main__":
    sys.exit(main())
