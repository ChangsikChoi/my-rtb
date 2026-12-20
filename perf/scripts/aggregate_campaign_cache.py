#!/usr/bin/env python3
"""Recompute the P1 tables from the two archived experiments, without running Docker."""
import argparse
import csv
import gzip
import hashlib
import json
import re
import zipfile
from datetime import datetime
from pathlib import Path
from statistics import mean, median

ARCHIVES = {
    "campaign-cache-100-evidence.zip": "6b99036d7e20b0371e0c8822738e72f2eca9e36218325a80d7f94498c3fa19c6",
    "campaign-cache-evidence.zip": "7c178882732c2cbc2b6728d2a92a17279291ddf6f83a7c645fc001bade536040",
}
ORDER = "before after after before before after".split()


def read(path):
    return json.loads(path.read_bytes())


def percentiles(values):
    ordered = sorted(values)
    result = []
    for p in (0.5, 0.95, 0.99):
        x = (len(ordered) - 1) * p
        i = int(x)
        upper = ordered[min(i + 1, len(ordered) - 1)]
        result.append(round(ordered[i] + (x - i) * (upper - ordered[i]), 4))
    return result


def samples(step):
    with (step / "docker-stats.csv").open("r") as f:
        return [(int(r["epoch"]), float(r["cpu_percent"].rstrip("%")),
                 float(r["mem_usage"].split("MiB")[0])) for r in csv.DictReader(f)]


def windows(step, log, seconds):
    start = int(re.search(r"start_ms=(\d+)", log.read_text())[1]) / 1000
    buckets = [dict(lat=[], vus=[], cpu=[], mem=[], drop=0, errors=0, no_bid=0)
               for _ in range(seconds // 10)]

    def bucket(epoch):
        # Keep responses at the end boundary in the last window.
        return buckets[max(0, min(len(buckets) - 1, int((epoch - start) // 10)))]

    with (step / "points.json.gz").open("rb") as src, gzip.GzipFile(fileobj=src) as stream:
        for line in stream:
            if not any(key in line for key in (b'http_req_duration', b'"vus"', b'dropped_iterations')):
                continue
            record = json.loads(line)
            if record["type"] != "Point":
                continue
            point = record["data"]
            group = bucket(datetime.fromisoformat(point["time"]).timestamp())
            if record["metric"] == "http_req_duration":
                group["lat"].append(point["value"])
                status = point["tags"]["status"]
                group["no_bid"] += status == "204"
                group["errors"] += status not in ("200", "204")
            elif record["metric"] == "vus":
                group["vus"].append(point["value"])
            elif record["metric"] == "dropped_iterations":
                group["drop"] += point["value"]

    if seconds == 180:
        # The sampler starts before k6. Drop its first row for both window metrics.
        for epoch, cpu, memory in samples(step)[1:]:
            group = bucket(epoch)
            group["cpu"].append(cpu)
            group["mem"].append(memory)
    k = read(step / "k6-summary.json")
    totals = [sum(len(b["lat"]) for b in buckets)]
    totals.extend(sum(b[key] for b in buckets) for key in ("drop", "errors", "no_bid"))
    c = k["counts"]
    if totals != [k["bidRequests"], c["droppedIterations"], c["bidError"], c["bidNoBid"]]:
        raise ValueError(f"k6 totals differ: {step}")
    return buckets


def costs(step, n):
    def ticks(stage):
        lines = (step / f"{stage}.threads").read_text().splitlines()
        return {(tid, name): int(t) for tid, name, t in (s.split("|") for s in lines)}

    def usage(stage):
        return int(re.search(r"usage_usec (\d+)", (step / f"{stage}.cpu").read_text())[1])

    before, after = ticks("before"), ticks("after")
    hz = int((step / "hz").read_text())
    yield round((usage("after") - usage("before")) / 1000 / n, 5)
    for prefix in ("lettuce", "GC Thread", "G1"):
        delta = sum(after[k] - before[k] for k in before.keys() & after.keys()
                    if k[1].startswith(prefix))
        yield round(delta * 1000 / hz / n, 5)


def metrics(step):
    k = read(step / "k6-summary.json")
    elapsed = read(step / "k6-raw-summary.json")["state"]["testRunDurationMs"] / 1000
    summary = read(step / "step-summary.json")
    commands = dict(re.findall(r"cmdstat_([^:]+):calls=(\d+)", (step / "redis-commandstats.txt").read_text()))
    redis = summary["redis"]
    if int(commands["smembers"]) != k["bidRequests"] or sum(map(int, commands.values())) != redis["totalCalls"]:
        raise ValueError(f"Redis counts differ: {step}")
    return k, elapsed, summary, int(commands["hgetall"]), redis


def steady(root):
    rows, intervals = [], []
    tail = {"before": [], "after": []}
    for seq, version in enumerate(ORDER, 1):
        run = root / f"p1-steady-{seq}-{version}-run1"
        warm = windows(run / "warmup", run / "warmup-output.txt", 120)
        last = warm[-3:]
        warm_lat = [t for b in last for t in b["lat"]]
        step = run / "step-r100"
        groups = windows(step, step / "k6-output.txt", 180)
        for i, b in enumerate(groups):
            intervals.append([seq, version, 10*i, len(b["lat"]), b["drop"], b["errors"], b["no_bid"],
                              *percentiles(b["lat"]), max(b["vus"]), round(mean(b["cpu"]), 2),
                              round(mean(b["mem"]), 1)])
        lat = [t for b in groups for t in b["lat"]]
        tail[version].append(percentiles([t for b in groups[6:] for t in b["lat"]])[-1])
        k, elapsed, _, hgetall, redis = metrics(step)
        n, c = len(lat), k["counts"]
        rows.append([seq, version, sum(b["drop"] for b in warm), len(warm_lat),
                     sum(b["drop"] for b in last), sum(b["errors"] + b["no_bid"] for b in last),
                     percentiles(warm_lat)[-1], round(elapsed, 3), n, round(n/elapsed, 3),
                     c["bidOk"], c["bidError"], c["bidNoBid"], c["droppedIterations"],
                     *percentiles(lat), *costs(step, n), hgetall, round(hgetall/n, 6),
                     round(redis["totalCalls"]/n, 4), redis["cpuCoresUsed"], redis["usedMemoryMiB"],
                     round(mean(m for _, _, m in samples(step)), 1)])
    for version, values in tail.items():
        print(f"{version} last 120s p99 (ms): {values}, median {median(values)}")
    return rows, intervals


def saturation(root):
    for version in ("before", "after"):
        for seq in range(1, 4):
            run = root / f"p1-ac-{version}-c100-r{seq}-run1"
            for rate in (200, 225):
                step = run / f"step-r{rate}"
                k, elapsed, summary, hgetall, redis = metrics(step)
                c, n, latency = k["counts"], k["bidRequests"], k["bidLatencyMs"]
                drop = c["droppedIterations"] / k["expectedRequests"]
                bidder = summary["bidder"]
                lettuce = [t for t in bidder["threadGroups"] if t["group"].startswith("lettuce")]
                memory = [m for _, _, m in samples(step)]
                yield [run.name, rate, round(elapsed, 3), n, round(n/elapsed, 2),
                       *(latency[p] for p in ("p(50)", "p(95)", "p(99)")), c["droppedIterations"],
                       round(drop*100, 3), c["bidError"], c["bidNoBid"], round(c["bidOk"]/n*100, 3),
                       hgetall, round(hgetall/n, 5), round(redis["totalCalls"]/n, 3),
                       redis["cpuCoresUsed"], redis["usedMemoryMiB"],
                       round(sum(t["cores"] for t in lettuce), 3),
                       max(t["busiestThreadCores"] for t in lettuce), bidder["cpu"]["avgPercent"],
                       round(mean(memory), 1), max(memory),
                       drop < 0.01 and latency["p(99)"] <= 100 and not c["bidError"]]


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("archives", type=Path, help="directory containing both original ZIPs")
    parser.add_argument("output", type=Path, help="new directory for the three TSVs")
    args = parser.parse_args()
    if args.output.exists():
        parser.error("output directory already exists")
    for name, digest in ARCHIVES.items():
        with (args.archives / name).open("rb") as f:
            if hashlib.file_digest(f, "sha256").hexdigest() != digest:
                parser.error(f"SHA-256 mismatch: {name}")
    with zipfile.ZipFile(args.archives / "campaign-cache-100-evidence.zip") as z:
        rows, intervals = steady(zipfile.Path(z, "perf/.state/steady/"))
    with zipfile.ZipFile(args.archives / "campaign-cache-evidence.zip") as z:
        high = list(saturation(zipfile.Path(z, "perf/results/")))
    args.output.mkdir()
    for suffix, data in (("-100", rows), ("-100-windows", intervals), ("", high)):
        filename = f"CAMPAIGN-CACHE{suffix}.tsv"
        # Preserve the archived column names and order.
        archive = "campaign-cache-100-evidence.zip" if suffix else "campaign-cache-evidence.zip"
        with zipfile.ZipFile(args.archives / archive) as z:
            header = z.read("perf/results/" + filename).decode().splitlines()[0]
        with (args.output / filename).open("x", encoding="utf-8", newline="") as f:
            f.write(header + "\n")
            csv.writer(f, delimiter="\t", lineterminator="\n").writerows(data)


if __name__ == "__main__":
    main()
