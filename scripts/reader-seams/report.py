"""Compare two production builds and retain every observation, including misses and slow batches."""
import argparse
import base64
from collections import defaultdict
import csv
import json
import math
from pathlib import Path
import statistics

from run import DATA, HERE, digest

STAGES = ("samples", "score", "publish", "lookup", "pipeline")


def read(path, delimiter=","):
    with path.open(encoding="utf-8", newline="") as stream:
        return list(csv.DictReader(stream, delimiter=delimiter))


def write(path, rows):
    with path.open("w", encoding="utf-8", newline="") as stream:
        writer = csv.DictWriter(stream, list(rows[0]), lineterminator="\n")
        writer.writeheader()
        writer.writerows(rows)


def ratio(a, b):
    return round(a / b, 6) if b else "NA"


def raw_distance(pages, row):
    # A diagnostic for the opaque v1 fixture, independent of early termination and all guards.
    # Only the production runner decides whether a match exists.
    def spine(key, side):
        pixels = pages[row[key]]
        end = (side + 1) * 194 * 3
        return pixels[end - 50 * 3:end]

    side = 0 if row["direction"] == "RTL" else 1
    return sum(abs(a - b) for a, b in zip(spine("first", side), spine("second", 1 - side), strict=True)) / 50


def quality(cases, builds):
    groups = defaultdict(list)
    for row in cases:
        kind = row["kind"]
        groups["all"].append(row)
        groups["kind/" + kind].append(row)
        groups["split/" + row["split"]].append(row)
        groups["group/" + row["group"]].append(row)
        if kind in ("join", "cut", "separate", "mismatch"):
            groups["primary"].append(row)
            groups["primary/group/" + row["group"]].append(row)
            groups["primary/work/" + row["first"][:2]].append(row)
            groups["primary/split/" + row["split"]].append(row)
        if kind in ("join", "separate"):
            groups["adjacent"].append(row)
        if kind == "cut":
            groups["cut/" + row["sourceShape"]].append(row)
        if kind in ("shift", "skew", "trim", "fade", "jpeg"):
            groups["stress"].append(row)
            groups["stress/" + row["group"]].append(row)
    for group, rows in groups.items():
        for build in builds:
            tp, fp, tn, fn = [sum(r[build + "Result"] == k for r in rows) for k in ("TP", "FP", "TN", "FN")]
            yield dict(group=group, build=build, n=len(rows), tp=tp, fp=fp, tn=tn, fn=fn,
                       precision=ratio(tp, tp + fp), recall=ratio(tp, tp + fn), f1=ratio(2 * tp, 2 * tp + fp + fn),
                       fpr=ratio(fp, fp + tn), accuracy=ratio(tp + tn, len(rows)))


def performance(timings):
    groups = defaultdict(list)
    for row in timings:
        groups[row["platform"], row["stage"], row["build"]].append(row)
    for (platform, stage, build), rows in sorted(groups.items()):
        times = sorted(r["elapsedNs"] / r["ops"] for r in rows)
        ops = sum(r["ops"] for r in rows)

        def aggregate(key):
            return ratio(sum(r[key] for r in rows), ops) if min(r[key] for r in rows) >= 0 else "NA"

        def percentile(p):
            return round(times[math.ceil(p * len(times)) - 1], 3)

        yield dict(platform=platform, stage=stage, build=build, batches=len(rows), ops=ops,
                   minNs=round(times[0], 3), medianNs=round(statistics.median(times), 3),
                   p90Ns=percentile(.9), p95Ns=percentile(.95), p99Ns=percentile(.99),
                   maxNs=round(times[-1], 3), meanNs=aggregate("elapsedNs"),
                   sdNs=round(statistics.pstdev(times), 3),
                   opsPerSec=ratio(ops * 10**9, sum(r["elapsedNs"] for r in rows)),
                   cpuNsPerOp=aggregate("cpuNs"), bytesPerOp=aggregate("bytes"))


def load_corpus():
    cases = read(DATA / "cases.tsv", "\t")
    inputs = read(DATA / "pages.tsv", "\t")
    sizes = {p["id"]: (int(p["width"]), int(p["height"])) for p in inputs}
    pages = {p["id"]: base64.b64decode(p["rgb"], validate=True) for p in inputs}
    if len(pages) != len(inputs) or any(len(rgb) != 388 * 3 for rgb in pages.values()):
        raise ValueError("Expected unique v1 input ids with 388 opaque pixels")
    splits = {}
    for case in cases:
        for side in ("first", "second"):
            page = case[side]
            if splits.setdefault(page.split("-")[0], case["split"]) != case["split"]:
                raise ValueError("A work is used in multiple splits")
            if splits.setdefault(page, case["split"]) != case["split"]:
                raise ValueError("An observation is used in multiple splits")
    for p in inputs:
        split = splits[p["id"]]
        if splits.setdefault(p["sourceSha256"], split) != split:
            raise ValueError("A source file is used in multiple splits")
    ids = [r["id"] for r in cases]
    if len(set(ids)) != len(ids) or any(r["label"] not in ("0", "1") for r in cases):
        raise ValueError("Duplicate id or unresolved label")
    return cases, sizes, pages, splits


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("out", type=Path)
    parser.add_argument("runs", nargs="+", help="Ordered base=path or candidate=path entries")
    parser.add_argument("--baseline-only", action="store_true", help="Archive a baseline without claiming a comparison")
    args = parser.parse_args()
    cases, sizes, pages, _ = load_corpus()
    ids = [r["id"] for r in cases]
    manifests, timings, builds, scores = [], [], {}, {}
    common = None
    for index, entry in enumerate(args.runs):
        build, directory = entry.split("=", 1)
        path = Path(directory)
        info = json.loads((path / "run.json").read_text(encoding="utf-8"))
        for file in (DATA / "cases.tsv", DATA / "pages.tsv", HERE / "SeamBench.java"):
            if digest(file) != info[file.name]:
                raise ValueError(f"Input changed: {file}")
        jar, = [k for k in info if k.endswith(".jar") and not k.startswith("kotlin-stdlib")]
        if builds.setdefault(build, info[jar]) != info[jar]:
            raise ValueError("Different binaries within a build")
        config = {k: v for k, v in info.items() if k not in (jar, "dex")}
        if common is not None and common != config:
            raise ValueError("Unequal benchmark conditions")
        common = config
        manifests.append(dict(order=index, build=build, **info))
        for platform in ("jvm", "art") if "dex" in info else ("jvm",):
            result = read(path / f"{platform}-scores.csv")
            if [r["id"] for r in result] != ids or scores.setdefault(build, result) != result:
                raise ValueError(f"Missing or divergent results: {entry} {platform}")
            for process in range(info["processes"]):
                raw = read(path / f"{platform}-{process}.csv")
                expected = {(stage, i) for stage in STAGES for i in range(info["rounds"])}
                for row in raw:
                    stage = row.pop("stage")
                    fields = {k: int(v) for k, v in row.items()}
                    expected.remove((stage, fields["round"]))
                    required = len(cases) * info["repeats"] * (1 if stage == "pipeline" else 4)
                    if fields["ops"] != required or fields["elapsedNs"] <= 0:
                        raise ValueError("Incomplete batch")
                    timings.append(dict(order=index, build=build, platform=platform, process=process,
                                        stage=stage, **fields))
                if expected:
                    raise ValueError("Missing batches")
    if set(builds) != ({"base"} if args.baseline_only else {"base", "candidate"}):
        raise ValueError("Need both builds for comparison or only base for --baseline-only")
    for i, row in enumerate(cases):
        first, second = row["first"], row["second"]
        width, height = sizes[first]
        if first.split("-")[:2] == second.split("-")[:2]:
            width += sizes[second][0]
            row["sourceShape"] = "wide" if width >= height else "portrait"
        else:
            row["sourceShape"] = "two-files"
        row["rawRgbMean"] = raw_distance(pages, row)
        for build, data in scores.items():
            score = data[i]["score"]
            for side in ("first", "second"):
                if row.setdefault(side + "Hint", data[i][side]) != data[i][side]:
                    raise ValueError("Page-side classification changed")
            if score != "null" and not 0 <= float(score) < 30:
                raise ValueError("Invalid distance")
            row[build + "Version"] = data[i]["version"]
            row[build + "Score"] = score
            if data[i]["version"] in ("2", "3"):
                row[build + "Agreement"] = (
                    round((30 - float(score)) * 100, 6)
                    if score != "null" and row["rawRgbMean"] >= 30 else "NA"
                )
            positive = score != "null"
            row[build + "Result"] = ("T" if positive == (row["label"] == "1") else "F") + ("P" if positive else "N")
    args.out.mkdir(exist_ok=True, parents=True)
    write(args.out / "scores.csv", cases)
    write(args.out / "quality.csv", list(quality(cases, builds)))
    write(args.out / "timings.csv", timings)
    write(args.out / "performance.csv", list(performance(timings)))
    (args.out / "runs.json").write_text(json.dumps(manifests, indent=2) + "\n", encoding="utf-8")
    print(f"{len(cases)} cases, {len(timings)} timed batches, {len(manifests)} runs")
    if not args.baseline_only:
        for row in cases:
            if row["baseResult"].startswith("T") and row["candidateResult"].startswith("F"):
                print("Regression:", row["id"], row["candidateResult"])


if __name__ == "__main__":
    main()
