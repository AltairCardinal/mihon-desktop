"""Run the same production scorer and stage benchmarks on JVM or a verified Android serial."""
import argparse
import hashlib
import json
import os
from pathlib import Path
import subprocess
import uuid
import zipfile

HERE = Path(__file__).resolve().parent
DATA = HERE.parents[1] / "domain/src/commonTest/resources/reader/seams/v1"
# Only classes used by the scorer, page model and immutable content owner. No APK or data store.
TYPES = (
    "ReaderDirection", "ReaderPageFact", "ReaderPageSide", "ReaderSpread", "ReaderSeam",
    "SharedSpread", "ReaderOriginalPage", "ReaderImageOrientation", "ReaderPageSize",
    "ReaderDualPageIdentity", "ReaderDualPageContentIdentity", "ReaderAnalysisFailure",
    "ReaderPageAnalysisEvidence", "ReaderEdgeAnalysisEvidence", "ReaderPairingCertificationKt",
    "PageRotation", "PageLayout", "PageTransformKt", "PixelBounds", "PageSplitHalf",
    "session/ReaderChapterId", "session/ReaderPageId",
)


def run(*args, timeout=120, stderr=None):
    return subprocess.run(
        list(map(str, args)), encoding="utf-8", check=True, timeout=timeout,
        stdout=subprocess.PIPE, stderr=stderr,
        creationflags=subprocess.CREATE_NO_WINDOW if os.name == "nt" else 0,
    ).stdout


def digest(path):
    with path.open("rb") as file:
        return hashlib.file_digest(file, "sha256").hexdigest()


def dex(args, types=TYPES, libraries=()):
    sdk = Path(os.environ["ANDROID_HOME"])
    subset = args.out / "reader.jar"
    out = args.out / "bench.zip"
    with zipfile.ZipFile(subset, "w") as jar, zipfile.ZipFile(args.jar) as domain:
        for name in domain.namelist():
            if name.endswith(".class") and name.startswith("mihon/domain/reader/") and \
                    name.removeprefix("mihon/domain/reader/").startswith(types):
                jar.writestr(name, domain.read(name))
        for cls in (args.out / "classes").glob("*Bench*.class"):
            jar.write(cls, cls.name)
    with (args.out / "d8.log").open("wb") as log:
        run("java", "-Xmx1024m", "-cp", sdk / "build-tools/37.0.0/lib/d8.jar",
            "com.android.tools.r8.D8", "--release", "--min-api", "31", "--lib",
            sdk / "platforms/android-36/android.jar", "--output", out, subset, args.stdlib, *libraries, stderr=log)
    if (args.out / "d8.log").stat().st_size:
        print("Review D8 output:", args.out / "d8.log", flush=True)
    return out


def save(args, execute, platform):
    scores = execute("score")
    if not scores.startswith("id,score,") or len(scores.splitlines()) != len(
        (DATA / "cases.tsv").read_text(encoding="utf-8").splitlines()
    ):
        raise ValueError(f"Unexpected scoring output: {scores[:120]}")
    (args.out / f"{platform}-scores.csv").write_text(scores, encoding="utf-8", newline="\n")
    for index in range(args.processes):
        raw = execute("bench", *map(str, [args.warmup, args.rounds, args.repeats]))
        if not raw.startswith("stage,round,") or len(raw.splitlines()) != args.rounds * 5 + 1:
            raise ValueError(f"Incomplete run: {raw[:120]}")
        (args.out / f"{platform}-{index}.csv").write_text(raw, encoding="utf-8", newline="\n")
        print(platform, index, "complete", flush=True)


def android(args):
    adb = Path(os.environ["ANDROID_HOME"]) / "platform-tools" / ("adb.exe" if os.name == "nt" else "adb")

    def device(*cmd):
        return run(adb, "-s", args.serial, *cmd)

    model = device("shell", "getprop", "ro.product.model").strip()
    api = int(device("shell", "getprop", "ro.build.version.sdk").strip())
    if model != args.model or api < 31:
        raise ValueError("Verify the model and API of the target first")
    archive = dex(args)
    folder = "/data/local/tmp/reader-seams-" + uuid.uuid4().hex
    files = [archive, DATA / "cases.tsv", DATA / "pages.tsv"]
    device("shell", "mkdir", folder)
    try:
        for file in files:
            device("push", file, folder + "/" + file.name)
        device("shell", "chmod", "444", folder + "/bench.zip")
        save(args, lambda mode, *extra: device(
            "shell", f"CLASSPATH={folder}/bench.zip", "app_process", "/", "SeamBench", mode, folder, *extra,
        ), "art")
    finally:
        device("shell", "rm", "-f", *(folder + "/" + f.name for f in files))
        device("shell", "rmdir", folder)
    return {"model": model, "api": api, "dex": digest(archive)}


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("jar", type=Path)
    parser.add_argument("stdlib", type=Path)
    parser.add_argument("out", type=Path)
    parser.add_argument("--serial")
    parser.add_argument("--model")
    parser.add_argument("--processes", type=int, default=2)
    parser.add_argument("--warmup", type=int, default=8)
    parser.add_argument("--rounds", type=int, default=21)
    parser.add_argument("--repeats", type=int, default=2)
    args = parser.parse_args()
    if min(args.processes, args.rounds, args.repeats) <= 0 or args.warmup < 0:
        parser.error("Nonpositive benchmark dimensions")
    classes = args.out / "classes"
    classes.mkdir(parents=True, exist_ok=False)
    cp = os.pathsep.join(map(str, [classes, args.jar, args.stdlib]))
    run("javac", "-encoding", "UTF-8", "--release", "11", "-cp", cp, "-d", classes, HERE / "SeamBench.java")
    info = {p.name: digest(p) for p in [args.jar, args.stdlib, HERE / "SeamBench.java",
                                        DATA / "cases.tsv", DATA / "pages.tsv"]}
    info.update({k: v for k, v in vars(args).items() if isinstance(v, int)})
    save(args, lambda mode, *extra: run(
        "java", "-Xms256m", "-Xmx512m", "-cp", cp, "SeamBench", mode, DATA, *extra,
    ), "jvm")
    if args.serial:
        info.update(android(args))
    (args.out / "run.json").write_text(json.dumps(info, indent=2) + "\n", encoding="utf-8")


if __name__ == "__main__":
    main()
