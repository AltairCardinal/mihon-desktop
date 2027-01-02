"""Freeze sparse observations using production sample coordinates. Never export pages."""
import argparse
import base64
import csv
import hashlib
import io
import os
from pathlib import Path
import subprocess

from PIL import Image


def numbers(value):
    return [] if value == "-" else [int(x) for x in value.split(",")]


def load_plans(classpath, sizes):
    args = ["java", "-cp", classpath, "SeamBench", "coords", *sorted(sizes)]
    result = subprocess.run(
        args, check=True, capture_output=True, encoding="utf-8",
        creationflags=subprocess.CREATE_NO_WINDOW if os.name == "nt" else 0,
    )
    plans = {}
    for line in result.stdout.splitlines():
        size, *pairs = line.split()
        plans[size] = [tuple(map(int, xy.split(","))) for xy in pairs]
        if len(pairs) != 388:
            raise ValueError(f"Unexpected v1 sampling plan for {size}")
    return plans


def sample(im, points, start, width, variant):
    # Map sample addresses only. No rotated, recropped or recompressed book is saved.
    height = im.height
    result = bytearray()
    for x, y in points:
        if variant == "shift":
            y += round(height * .01)
        if variant == "skew":
            x -= round(.009 * y)
            y += round(.005 * height)
        if variant == "trim":
            x -= round(width * .008)
            y = round(height * .012 + .978 * y)
        rgb = im.getpixel((start + min(width - 1, max(0, x)), min(height - 1, max(0, y))))
        if variant == "fade":
            rgb = tuple(32 + c * 3 // 4 for c in rgb)
        result.extend(rgb)
    return base64.b64encode(result).decode("ascii")


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("classpath", help="SeamBench classes, domain jar and Kotlin stdlib")
    parser.add_argument("inputs", type=Path)
    parser.add_argument("out", type=Path)
    args = parser.parse_args()
    with Path(__file__).with_name("catalog.tsv").open(encoding="utf-8") as stream:
        catalog = list(csv.DictReader(stream, delimiter="\t"))
    pages, cases, files = {}, [], {}
    for row in catalog:
        work = row["work"]

        def use(i, part="full", variant="clean"):
            key = f"{work}-{i:03}"
            name = f"{key}-{part}-{variant}"
            if key not in files:
                path, = args.inputs.glob(key + ".*")
                with Image.open(path) as im:
                    if im.getexif().get(274, 1) != 1 or "A" in im.getbands():
                        raise ValueError("v1 requires opaque upright inputs")
                    files[key] = (path, im.width, im.height, hashlib.sha256(path.read_bytes()).hexdigest())
            path, w, h, digest = files[key]
            offset = w // 2 if part == "R" else 0
            width = w // 2 if part == "L" else w - offset
            if width >= h or width < 64:
                raise ValueError(name)
            pages[name] = (path, offset, width, h, variant, digest)
            return name

        def case(kind, first, second, label, direction="RTL"):
            case_id = f"{first}__{second}__{direction}"
            cases.append((case_id, row["group"], row["split"], kind, label, direction, first, second))

        for source, entries in (("join", "joins"), ("cut", "cuts")):
            for index in numbers(row[entries]):
                first = use(index, "R" if source == "cut" else "full")
                second_id, part = (index, "L") if source == "cut" else (index + 1, "full")
                second = use(second_id, part)
                case(source, first, second, 1)
                case("mirror-order", second, first, 1, "LTR")
                for variant in ["shift", "skew", "trim", "fade", "jpeg"]:
                    case(variant, first, use(second_id, part, variant), 1)
        for index in numbers(row["separate"]):
            case("separate", use(index), use(index + 1), 0)
        # Include hard negatives from two different scenes in the same work.
        cuts = numbers(row["cuts"])
        for left, right in zip(cuts, cuts[1:]):
            case("mismatch", use(left, "R"), use(right, "L"), 0)
            case("mismatch", use(right, "R"), use(left, "L"), 0)
    if len({c[0] for c in cases}) != len(cases):
        raise ValueError("Duplicate or inconsistent labels")
    plans = load_plans(args.classpath, {f"{w}x{h}" for _, _, w, h, _, _ in pages.values()})
    args.out.mkdir(parents=True, exist_ok=True)
    with (args.out / "cases.tsv").open("w", encoding="utf-8", newline="") as stream:
        writer = csv.writer(stream, delimiter="\t", lineterminator="\n")
        writer.writerow("id group split kind label direction first second".split())
        writer.writerows(cases)
    with (args.out / "pages.tsv").open("w", encoding="utf-8", newline="") as stream:
        writer = csv.writer(stream, delimiter="\t", lineterminator="\n")
        writer.writerow("id width height rgb sourceSha256".split())
        for name, (path, offset, w, h, variant, digest) in sorted(pages.items()):
            with Image.open(path) as source:
                im = source.convert("RGB")
                if variant == "jpeg":
                    buffer = io.BytesIO()
                    im.save(buffer, format="JPEG", quality=28)
                    buffer.seek(0)
                    im = Image.open(buffer)
                rgb = sample(im, plans[f"{w}x{h}"], offset, w, variant)
                writer.writerow([name, w, h, rgb, digest])
    print(f"{len(files)} source pages, {len(pages)} observations, {len(cases)} comparisons")


if __name__ == "__main__":
    main()
