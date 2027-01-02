"""Replay labelled layouts against one frozen jar. Native JPEG mode is optional and uses local originals."""
import argparse
import json
import os
from pathlib import Path
import uuid
import zipfile

from run import DATA, HERE, TYPES, dex, digest, run
from report import read

LAYOUT_TYPES = TYPES + (
    "ReaderPairing", "ReaderCanonical", "ReaderDualPage", "ReaderChapterOpening", "ReaderPortrait",
    "ReaderCertified", "ReaderPresentation", "ReaderBounded", "ReaderOriginal", "SharedDualPage",
    "ChapterPairing", "FactBudgetWindow", "progress/ReaderProgress",
)
DRIVERS = [HERE / name for name in ("SeamBench.java", "LayoutBench.java", "NativeLayoutBench.java")]
INPUTS = [DATA / name for name in ("pages.tsv", "cases.tsv", "layouts.tsv")]


def save(args, platform, execute):
    for mode, driver, expected in [
        ("audit", "LayoutBench", sum(len(r["pageIds"].split(",")) - 1 for r in read(INPUTS[2], "\t"))),
        ("score", "SeamBench", len(read(INPUTS[1], "\t"))),
    ]:
        result = execute(driver, mode)
        if len(result.splitlines()) != expected + 1:
            raise ValueError(result[:300])
        (args.out / f"{platform}-{mode}.csv").write_text(result, encoding="utf-8", newline="\n")
    for process in range(args.processes):
        result = execute("LayoutBench", "bench", args.warmup, args.rounds)
        if len(result.splitlines()) != 7 * args.rounds + 1:
            raise ValueError(result[:300])
        (args.out / f"{platform}-{process}.csv").write_text(result, encoding="utf-8", newline="\n")
        if platform == "art" and args.originals:
            raw = execute("LayoutBench", "native", args.warmup, args.rounds)
            frames = ["kind,round,target,slots,blank,bytes,opens,regions"]
            times = []
            for line in raw.splitlines():
                (frames if "-frame," in line else times).append(line)
            for name, lines in [("frames", frames), ("native", times)]:
                if len(lines) != 3 * args.rounds + 1:
                    raise ValueError(raw[:300])
                (args.out / f"{name}-{process}.csv").write_text("\n".join(lines) + "\n", encoding="utf-8")
        print(platform, process, "complete", flush=True)


def android(args, info, decoder):
    adb = Path(os.environ["ANDROID_HOME"]) / "platform-tools" / ("adb.exe" if os.name == "nt" else "adb")

    def device(*cmd):
        return run(adb, "-s", args.serial, *cmd)

    model = device("shell", "getprop", "ro.product.model").strip()
    api = int(device("shell", "getprop", "ro.build.version.sdk").strip())
    abi = device("shell", "getprop", "ro.product.cpu.abi").strip()
    if model != args.model or api < 31 or device("shell", "am", "get-current-user").strip() != "0":
        raise ValueError("Check device model, API and user")
    archive = dex(args, LAYOUT_TYPES, [decoder])
    info.update(model=model, api=api, abi=abi, dex=digest(archive))
    files = {f.name: f for f in [archive, *INPUTS]}
    if args.originals:
        lib = args.out / "libimagedecoder.so"
        with zipfile.ZipFile(args.aar) as aar:
            lib.write_bytes(aar.read(f"jni/{abi}/{lib.name}"))
        files[lib.name] = lib
        hashes = {row["id"]: row["sourceSha256"] for row in read(INPUTS[0], "\t")}
        for index in range(1, 4):
            name = f"al-{175 + index}"
            path = args.originals / f"{name}.jpg"
            if digest(path) != hashes[name + "-full-clean"]:
                raise ValueError(f"Original differs: {name}")
            files[f"p{index}"] = path
            info[name] = digest(path)
    folder = "/data/local/tmp/reader-seams-" + uuid.uuid4().hex
    device("shell", "mkdir", "-m", "700", folder)
    try:
        for name, file in files.items():
            device("push", file, folder + "/" + name)
        device("shell", "chmod", "444", folder + "/bench.zip")
        save(args, "art", lambda driver, mode, *extra: device(
            "shell", f"LD_LIBRARY_PATH={folder}", f"CLASSPATH={folder}/bench.zip",
            "app_process", "/", driver, mode, folder, *extra))
    finally:
        device("shell", "rm", "-f", *(folder + "/" + name for name in files))
        device("shell", "rmdir", folder)


def main():
    parser = argparse.ArgumentParser()
    for name in ("jar", "stdlib", "aar", "out"):
        parser.add_argument(name, type=Path)
    parser.add_argument("--serial")
    parser.add_argument("--model")
    parser.add_argument("--originals", type=Path)
    parser.add_argument("--processes", type=int, default=2)
    parser.add_argument("--warmup", type=int, default=8)
    parser.add_argument("--rounds", type=int, default=21)
    args = parser.parse_args()
    if min(args.processes, args.rounds) < 1 or args.warmup < 0 or (args.originals and not args.serial):
        parser.error("Invalid dimensions or missing native device")
    classes = args.out / "classes"
    classes.mkdir(parents=True, exist_ok=False)
    decoder = args.out / "decoder.jar"
    with zipfile.ZipFile(args.aar) as aar:
        decoder.write_bytes(aar.read("classes.jar"))
    android_jar = Path(os.environ["ANDROID_HOME"]) / "platforms/android-36/android.jar"
    cp = os.pathsep.join(map(str, [classes, args.jar, args.stdlib, decoder, android_jar]))
    run("javac", "-encoding", "UTF-8", "--release", "11", "-cp", cp, "-d", classes, *DRIVERS)
    info = {p.name: digest(p) for p in [args.stdlib, args.aar, *DRIVERS, *INPUTS]}
    info.update(jar=digest(args.jar), processes=args.processes, warmup=args.warmup, rounds=args.rounds)
    save(args, "jvm", lambda driver, mode, *extra: run(
        "java", "-Xms128m", "-Xmx512m", "-cp", cp, driver, mode, DATA, *extra))
    if args.serial:
        android(args, info, decoder)
    (args.out / "run.json").write_text(json.dumps(info, indent=2) + "\n", encoding="utf-8")


if __name__ == "__main__":
    main()
