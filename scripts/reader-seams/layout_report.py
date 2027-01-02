"""Validate matched runs and report layouts separately from seam recognition and native frame cost."""
import argparse
from collections import defaultdict
import json
from pathlib import Path

from layout import DRIVERS, INPUTS
from report import load_corpus, performance, quality, ratio, read, write
from run import digest


def labels(layouts, audits):
    for layout in layouts:
        name = layout["id"]
        pages = layout["pageIds"].split(",")
        if pages[0] != "W" or "W" in pages[1:]:
            raise ValueError(f"Expected one initial wide boundary: {name}")
        positive, negative = [{int(i) for i in layout[key].split(",") if i != "-"}
                              for key in ("mustJoin", "mustSeparate")]
        if (positive & negative or not (positive | negative) <= set(range(1, len(pages))) or 1 not in negative
                or any(i + 1 in positive for i in positive)):
            raise ValueError(f"Invalid edge labels: {name}")
        for i in range(2, len(pages)):  # Exclude the wide anchor from accuracy.
            item = dict(id=name, split=layout["split"], source=layout["source"], edge=i,
                        first=pages[i - 1], second=pages[i],
                        expected="join" if i in positive else "separate" if i in negative else "NA")
            for build, audit in audits.items():
                a, b = audit[name, i], audit[name, i + 1]
                veto = a["hint"] == "LEFT" or b["hint"] == "RIGHT"
                joined = a["slots"] == b["slots"]
                if joined and a["slots"] != f"{i}-RIGHT+{i + 1}-LEFT":
                    raise ValueError(f"Incorrect physical slots: {a}")
                if item.setdefault("veto", veto) != veto:
                    raise ValueError("Margin classifications changed")
                item[build + "Joined"] = joined
                item[build + "Result"] = "NA" if item["expected"] == "NA" else (
                    ("T" if joined == (i in positive) else "F") + ("P" if joined else "N"))
            yield item


def layout_quality(edges, builds):
    groups = defaultdict(list)
    for e in edges:
        if e["expected"] == "NA":
            continue
        source = "ordinary" if e["id"].endswith("-alternating") else e["source"]
        for group in ("labelled", source, e["split"], "veto" if e["veto"] else "compatible"):
            groups[group].append(e)
    for group, rows in groups.items():
        for build in builds:
            tp, fp, tn, fn = [sum(r[build + "Result"] == k for r in rows) for k in ("TP", "FP", "TN", "FN")]
            yield dict(group=group, build=build, n=len(rows), tp=tp, fp=fp, tn=tn, fn=fn,
                       precision=ratio(tp, tp + fp), recall=ratio(tp, tp + fn), f1=ratio(2 * tp, 2 * tp + fp + fn),
                       fpr=ratio(fp, fp + tn), accuracy=ratio(tp + tn, len(rows)))


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("out", type=Path)
    parser.add_argument("runs", nargs="+", help="base=... candidate=... in collection order")
    args = parser.parse_args()
    layouts = read(INPUTS[2], "\t")
    cases, sizes, _, splits = load_corpus()
    for window in layouts:
        for page in window["pageIds"].split(",")[1:]:
            if page not in sizes or splits[page] != window["split"]:
                raise ValueError(f"Unknown or cross-split layout page: {page}")
    keys = [(r["id"], i) for r in layouts for i in range(2, 1 + len(r["pageIds"].split(",")))]
    if len(set(keys)) != len(keys):
        raise ValueError("Duplicate window targets")
    ops = dict(ordinary=12 * sum(r["id"].endswith(("-ordinary", "-alternating")) for r in layouts),
               conflict=12 * sum("veto" in r["id"] or r["id"] == "al-incident" for r in layouts),
               proof=12 * len(layouts), memo=12 * len(layouts), session=2 * len(layouts),
               turn=2 * len(layouts), publish=4 * len(cases))
    native = dict(jpegOpen=1, jpegNext=1, jpegBack=1)
    audits, scores, builds, manifests, times, frames = {}, {}, {}, [], [], []
    common = None
    for order, spec in enumerate(args.runs):
        build, path = spec.split("=", 1)
        folder = Path(path)
        info = json.loads((folder / "run.json").read_text(encoding="utf-8"))
        for file in [*INPUTS, *DRIVERS]:
            if info[file.name] != digest(file):
                raise ValueError(f"Input changed: {file}")
        config = {k: v for k, v in info.items() if k not in ("jar", "dex")}
        if (common is not None and common != config) or builds.setdefault(build, info["jar"]) != info["jar"]:
            raise ValueError("Unequal conditions or changed build")
        common = config
        manifests.append(dict(order=order, build=build, **info))
        for platform in ("jvm", "art") if "dex" in info else ("jvm",):
            rows = read(folder / f"{platform}-audit.csv")
            if [(r["id"], int(r["page"])) for r in rows] != keys:
                raise ValueError("Missing or reordered targets")
            audit = dict(zip(keys, rows, strict=True))
            result = read(folder / f"{platform}-score.csv")
            if [r["id"] for r in result] != [r["id"] for r in cases]:
                raise ValueError("Unexpected score ids")
            if audits.setdefault(build, audit) != audit or scores.setdefault(build, result) != result:
                raise ValueError(f"Inconsistent VM or repeated results: {spec} {platform}")
            for process in range(info["processes"]):
                meta = dict(order=order, build=build, platform=platform, process=process)
                stages = [(platform, ops)]
                if platform == "art" and "al-176" in info:
                    stages.append(("native", native))
                    raw = read(folder / f"frames-{process}.csv")
                    if [(int(r["round"]), r["kind"]) for r in raw] != [
                        (i, s + "-frame") for i in range(info["rounds"]) for s in native
                    ]:
                        raise ValueError("Missing native frame")
                    target = 176
                    for r in raw:
                        if int(r["target"]) != target:
                            raise ValueError(f"Unexpected navigation target: {r}")
                        page = audit["al-incident", int(r["target"]) - 174]
                        actual = "+".join(str(int(slot.split("-")[0]) - 174) + "-" + slot.split("-")[1]
                                          for slot in r["slots"].split("+"))
                        if actual != page["slots"] or page["blank"] != r["blank"]:
                            raise ValueError(f"Native and sparse frames differ: {r}")
                        drawn = [int(slot.split("-")[0]) for slot in r["slots"].split("+")]
                        target = {"jpegOpen-frame": max(drawn) + 1, "jpegNext-frame": min(drawn) - 1,
                                  "jpegBack-frame": 176}[r["kind"]]
                        frames.append(dict(**meta, **r))
                for prefix, counts in stages:
                    wanted = {(stage, i) for stage in counts for i in range(info["rounds"])}
                    for r in read(folder / f"{prefix}-{process}.csv"):
                        stage = r.pop("stage")
                        values = {k: int(v) for k, v in r.items()}
                        wanted.remove((stage, values["round"]))
                        if values["ops"] != counts[stage] or values["elapsedNs"] <= 0:
                            raise ValueError("Bad timing batch")
                        times.append(dict(**meta, stage=stage, **values))
                    if wanted:
                        raise ValueError("Missing timing batch")
    if set(builds) != {"base", "candidate"}:
        raise ValueError("Supply both builds")
    for i, case in enumerate(cases):
        for build, data in scores.items():
            row = data[i]
            for field in ("first", "second"):
                if case.setdefault(field + "Hint", row[field]) != row[field]:
                    raise ValueError("Page side changed")
            case[build + "Version"] = row["version"]
            case[build + "Score"] = row["score"]
            ok = row["score"] != "null"
            if ok and not 0 <= float(row["score"]) < 30:
                raise ValueError(f"Invalid distance: {case['id']}")
            case[build + "Result"] = ("T" if ok == (case["label"] == "1") else "F") + ("P" if ok else "N")
        first, second = case["first"], case["second"]
        case["sourceShape"] = "two-files"
        if first.split("-")[:2] == second.split("-")[:2]:
            width, height = sizes[first]
            case["sourceShape"] = "wide" if width + sizes[second][0] >= height else "portrait"
        if case["baseScore"] != case["candidateScore"]:
            raise ValueError(f"Unexpected change to seam score: {case['id']}")
    edges = list(labels(layouts, audits))
    for edge in edges:
        if edge["baseJoined"] != edge["candidateJoined"]:
            print(edge["id"], edge["edge"], edge["baseResult"], "->", edge["candidateResult"])
    out = args.out
    out.mkdir(parents=True, exist_ok=True)
    write(out / "targets.csv", [dict(build=k, **r) for k, audit in audits.items() for r in audit.values()])
    write(out / "edges.csv", edges)
    write(out / "layout-quality.csv", list(layout_quality(edges, builds)))
    write(out / "scores.csv", cases)
    write(out / "seam-quality.csv", list(quality(cases, builds)))
    write(out / "timings.csv", times)
    write(out / "performance.csv", list(performance(times)))
    if frames:
        write(out / "frames.csv", frames)
    (out / "runs.json").write_text(json.dumps(manifests, indent=2) + "\n", encoding="utf-8", newline="\n")
    print(len(keys), "targets,", len(times), "batches,", len(frames), "native frames")


if __name__ == "__main__":
    main()
