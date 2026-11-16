"""Fetch only the immutable official SB07 inputs; no binary is redistributed in Git."""

from __future__ import annotations

import argparse
import hashlib
import json
from pathlib import Path
import urllib.request


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--output", type=Path, default=Path(".test-tmp/sb07-real-extensions"))
    parser.add_argument("--validate-only", action="store_true")
    parser.add_argument("--existing-legacy-directory", type=Path,
                        help="Explicit read-only installed JAR input; never infer a user profile")
    args = parser.parse_args()
    root = Path(__file__).resolve().parents[1]
    manifest = json.loads((root / "app-desktop/src/test/resources/extensions/real/"
                           "sb07-account-artifacts.provenance.json").read_text(encoding="utf-8"))
    output = args.output.resolve()
    output.mkdir(parents=True, exist_ok=True)
    for artifact in manifest["artifacts"]:
        target = output / artifact["name"]
        if not target.is_file() and not args.validate_only:
            temporary = target.with_suffix(target.suffix + ".part")
            try:
                with urllib.request.urlopen(artifact["url"], timeout=45) as source:
                    data = source.read(artifact["size"] + 1)
                if len(data) != artifact["size"] or hashlib.sha256(data).hexdigest() != artifact["sha256"]:
                    raise ValueError("Pinned SB07 artifact mismatch")
                temporary.write_bytes(data)
                temporary.replace(target)
            finally:
                temporary.unlink(missing_ok=True)
        if not target.is_file() or target.stat().st_size != artifact["size"]:
            raise ValueError("Missing or incorrectly sized pinned SB07 artifact")
        if hashlib.sha256(target.read_bytes()).hexdigest() != artifact["sha256"]:
            raise ValueError("Pinned SB07 artifact digest mismatch")
        print(target)
    if args.existing_legacy_directory is not None:
        for artifact in manifest["historicalLocalInputs"]:
            source = args.existing_legacy_directory / (
                "eu.kanade.tachiyomi.extension.zh." + artifact["slug"] + ".jar")
            if not source.is_file() or source.stat().st_size != artifact["size"]:
                raise ValueError("Missing or incorrectly sized local historical artifact")
            data = source.read_bytes()
            if len(data) != artifact["size"] or hashlib.sha256(data).hexdigest() != artifact["sha256"]:
                raise ValueError("Pinned local historical artifact mismatch")
            target = output / artifact["name"]
            if args.validate_only:
                if not target.is_file() or target.read_bytes() != data:
                    raise ValueError("Pinned local historical cache mismatch")
            else:
                target.write_bytes(data)
            print(target)


if __name__ == "__main__":
    main()
