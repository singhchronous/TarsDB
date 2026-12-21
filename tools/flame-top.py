#!/usr/bin/env python3
"""The heaviest frames of an async-profiler HTML flame graph, as text (design 15.6, ADR 0057).

    tools/flame-top.py docs/tuning/flames/1-encoded-once-alloc.html [--top 12] [--match tarsdb]

Prints each frame's share of all samples by itself ("self") and with what it calls ("total"). Reads the
tree the page embeds, so it needs no browser.
"""
import argparse, re
from collections import defaultdict


def frames(html):
    pool = re.search(r"cpool = \[\n(.*?)\n\];", html, re.S).group(1)
    names = [eval(line.rstrip(",")) for line in pool.split("\n")]  # quoted JS string literals
    for i in range(1, len(names)):
        names[i] = names[i - 1][: ord(names[i][0]) - 32] + names[i][1:]
    calls = re.findall(r"^([fun])\(([^)]*)\)$", html.split("unpack(cpool);", 1)[1], re.M)
    out, level0, left0, width0 = [], 0, 0, 0
    for fn, args in calls:
        a = [int(x) for x in args.split(",")]
        key = a[0]
        if fn == "f":
            level, left, width = a[1], a[2], (a[3] if len(a) > 3 else 0)
        elif fn == "u":
            level, left, width = level0 + 1, 0, (a[1] if len(a) > 1 else 0)
        else:
            level, left, width = level0, width0, (a[1] if len(a) > 1 else 0)
        level0 = level
        left0 = left0 + left if fn != "u" or True else left0
        width0 = width or width0
        out.append((level, left0, width0, names[key >> 3]))
    return out


def main():
    p = argparse.ArgumentParser()
    p.add_argument("file")
    p.add_argument("--top", type=int, default=12)
    p.add_argument("--match", default="")
    a = p.parse_args()
    fs = frames(open(a.file).read())
    total = fs[0][2]
    children = defaultdict(int)
    by_level = defaultdict(list)
    for f in fs:
        by_level[f[0]].append(f)
    for level, lst in by_level.items():
        for (lv, left, width, _) in lst:
            pass
    self_ = defaultdict(int)
    incl = defaultdict(int)
    for lv, left, width, name in fs:
        kids = sum(w for (l2, x2, w, _) in by_level.get(lv + 1, []) if left <= x2 < left + width)
        self_[name] += width - kids
    # total: count each frame once per stack (skip a frame nested under the same name)
    for lv, left, width, name in fs:
        nested = any(n2 == name and x2 <= left < x2 + w2 for l2 in range(lv) for (_, x2, w2, n2) in by_level[l2])
        if not nested:
            incl[name] += width
    print(f"{a.file}: {total:,} samples")
    print("self:")
    for name, w in sorted(self_.items(), key=lambda kv: -kv[1])[: a.top]:
        print(f"  {100 * w / total:5.1f}%  {name}")
    print("total" + (f" (frames matching {a.match})" if a.match else "") + ":")
    picked = [(n, w) for n, w in incl.items() if a.match in n and n != "all"]
    for name, w in sorted(picked, key=lambda kv: -kv[1])[: a.top]:
        print(f"  {100 * w / total:5.1f}%  {name}")


if __name__ == "__main__":
    main()
