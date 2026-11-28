#!/usr/bin/env python3
"""Receive a native CCC Windows login on an already booted, disposable API 36 emulator."""
from __future__ import annotations

import argparse
import base64
import json
import os
import re
import runpy
import subprocess
import time
from pathlib import Path


PACKAGE = "app.mihon.desktop.fork.dev"
TEST_PACKAGE = f"{PACKAGE}.test"
RUNNER = f"{TEST_PACKAGE}/androidx.test.runner.AndroidJUnitRunner"
SUITE = "eu.kanade.tachiyomi.data.sync.AndroidCreativeComicLiveSessionPairInstrumentationTest"
EXTENSION_NAME = "tachiyomi-zh.creativecomic-v1.6.4.apk"
EXTENSION_SHA = "5e37b7e20b846e561de47dc9e0aaefd49949b3a4aefb9e84d4d589e88ced636e"
PROOF_NAME = "ccc-account-proof.bin"
PROXY_PORT = 10808


def wait_for_port(exchange: Path) -> int:
    deadline = time.monotonic() + 960
    ready = exchange / "windows-ready.properties"
    while time.monotonic() < deadline:
        if (exchange / "windows-failed").exists():
            raise RuntimeError("Windows sender ended before publishing")
        if ready.is_file():
            match = re.fullmatch(r"gitPort=(\d{1,5})\s*", ready.read_text(encoding="utf-8"))
            if match:
                port = int(match[1])
                if 1024 <= port <= 65535 and port != PROXY_PORT:
                    return port
            raise RuntimeError("Invalid run-specific Windows sync port")
        time.sleep(0.25)
    raise RuntimeError("Timed out awaiting the Windows sender")


def receive(args: argparse.Namespace, exchange: Path) -> dict:
    android = runpy.run_path(str(Path(__file__).with_name("build-android.py")))
    tools = android["AndroidTools"]()
    sha256 = android["sha256"]
    host = android["inspect_apk"](args.host_apk, tools)
    if host["applicationId"] != PACKAGE or host["abis"] != ["x86_64"]:
        raise RuntimeError("Expected the isolated x86_64 Debug host")
    manifest = android["run"]([
        tools.aapt, "dump", "xmltree", "--file", "AndroidManifest.xml", args.test_apk,
    ]).stdout
    entry = manifest.partition("E: instrumentation")[2].split("E:", 1)[0]
    if not (
        re.search(rf'^\s*A: package="{re.escape(TEST_PACKAGE)}"', manifest, re.M)
        and re.search(rf'android:targetPackage\(.*?\)="{re.escape(PACKAGE)}"', entry)
        and re.search(r'android:name\(.*?\)="androidx\.test\.runner\.AndroidJUnitRunner"', entry)
    ):
        raise RuntimeError("Unexpected test APK manifest or instrumentation target")
    signature = android["run"]([tools.signer, "verify", "--print-certs", args.test_apk]).stdout
    signers = re.findall(r"^Signer #\d+ certificate SHA-256 digest: ([a-f0-9]{64})$", signature, re.M)
    if signers != [host["certificateSha256"]]:
        raise RuntimeError("The test APK signer differs from the host signer")
    test_sha = sha256(args.test_apk)
    if sha256(args.ccc_apk) != EXTENSION_SHA:
        raise RuntimeError("Original CCC APK digest mismatch")

    def adb(*command: str | Path, timeout: int = 25, data: str | None = None, check: bool = True) -> str:
        result = subprocess.run(
            [str(tools.adb), "-s", args.serial, *map(str, command)],
            capture_output=True, encoding="utf-8", input=data, timeout=timeout,
            creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0),
        )
        if check and result.returncode:
            raise RuntimeError(f"ADB {command[0]} failed with exit {result.returncode}")
        return result.stdout

    def assert_device() -> None:
        if adb("emu", "avd", "name").splitlines()[:1] != [args.avd]:
            raise RuntimeError("AVD identity mismatch")
        if (adb("shell", "getprop", "ro.kernel.qemu").strip(),
            adb("shell", "getprop", "ro.build.version.sdk").strip(),
            adb("shell", "getprop", "ro.product.cpu.abi").strip()) != ("1", "36", "x86_64"):
            raise RuntimeError("Expected a disposable x86_64 API 36 emulator")

    assert_device()
    for package in (PACKAGE, TEST_PACKAGE):
        if adb("shell", "pm", "path", package, check=False).strip():
            raise RuntimeError("Use a fresh emulator without the Debug host or test APK")

    installed = []
    forwarded = []
    proof_file = f"files/{PROOF_NAME}"
    result = {"hostSha256": host["sha256"], "testSha256": test_sha,
              "extensionSha256": EXTENSION_SHA, "phases": {}}
    try:
        for package, digest, apk in ((PACKAGE, host["sha256"], args.host_apk), (TEST_PACKAGE, test_sha, args.test_apk)):
            assert_device()
            output = adb("install", "-t", apk, timeout=90)
            installed.append(package)
            if "Success" not in output.splitlines():
                raise RuntimeError("ADB did not report successful APK installation")
            path = adb("shell", "pm", "path", package).strip()
            if not path.startswith("package:") or "\n" in path:
                raise RuntimeError("Installed APK path is ambiguous")
            if adb("shell", "sha256sum", path.removeprefix("package:")).split()[0] != digest:
                raise RuntimeError("Installed APK digest mismatch")
        if f"instrumentation:{RUNNER} (target={PACKAGE})" not in adb("shell", "pm", "list", "instrumentation").splitlines():
            raise RuntimeError("Instrumentation runner/target mismatch")
        cache = f"/sdcard/Android/data/{PACKAGE}/cache"
        adb("shell", "mkdir", "-p", cache)
        target = f"{cache}/{EXTENSION_NAME}"
        adb("push", args.ccc_apk, target)
        if adb("shell", "sha256sum", target).split()[0] != EXTENSION_SHA:
            raise RuntimeError("Installed extension fixture digest mismatch")

        git_port = wait_for_port(exchange)
        proof = (exchange / "account-proof.bin").read_bytes()
        if len(proof) != 96:
            raise RuntimeError("Invalid HMAC proof for the account and captured material")
        assert_device()
        current_reverse = adb("reverse", "--list")
        for port in (PROXY_PORT, git_port):
            endpoint = f"tcp:{port}"
            if endpoint in current_reverse.split():
                raise RuntimeError("The fresh emulator already has a forwarding rule for a needed port")
            adb("reverse", "--no-rebind", endpoint, endpoint)
            forwarded.append(endpoint)
        for method, marker in (
            ("receiveWindowsAccessWithBlankAndroidStorage", "android-received"),
            ("reopenReceivedAccessBeforePublisherRefresh", "android-reopened"),
        ):
            assert_device()
            adb("shell", "am", "force-stop", PACKAGE)
            adb("shell", "run-as", PACKAGE, "mkdir", "-p", "files")
            adb("shell", f"run-as {PACKAGE} sh -c 'base64 -d > {proof_file}'",
                data=base64.b64encode(proof).decode("ascii"))
            output = adb("shell", "am", "instrument", "-w", "-r", "-e", "cccPair", "1",
                         "-e", "cccGitPort", str(git_port), "-e", "class", f"{SUITE}#{method}", RUNNER, timeout=150)
            if not re.search(r"^OK \(1 test\)\s*$", output, re.M) or "INSTRUMENTATION_STATUS_CODE: 0" not in output:
                raise RuntimeError(f"Android acceptance failed in {method}")
            result["phases"][method] = "PASSED"
            if marker == "android-received":
                (exchange / marker).touch(exist_ok=False)
    finally:
        assert_device()
        for endpoint in forwarded:
            adb("reverse", "--remove", endpoint)
        for package in reversed(installed):
            if adb("uninstall", package).strip() != "Success":
                raise RuntimeError(f"Could not clean up the isolated {package} package")
    return result


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--serial", required=True, help="Explicit emulator-NNNN serial")
    parser.add_argument("--avd", required=True, help="Exact name of the disposable AVD")
    parser.add_argument("--host-apk", required=True, type=Path)
    parser.add_argument("--test-apk", required=True, type=Path)
    parser.add_argument("--ccc-apk", required=True, type=Path)
    args = parser.parse_args()
    if not re.fullmatch(r"emulator-\d{4,5}", args.serial) or not re.fullmatch(r"[A-Za-z0-9_.-]+", args.avd):
        parser.error("An explicit emulator serial and AVD name are required")
    target = os.environ.get("MIHON_CCC_NATIVE_EXCHANGE_DIR")
    if not target:
        parser.error("Set MIHON_CCC_NATIVE_EXCHANGE_DIR to the same fresh user-private directory as Windows")
    exchange = Path(target).resolve(strict=True)
    if not exchange.is_dir() or any((exchange / name).exists() for name in ("android-failure", "android-reopened")):
        parser.error("Use a fresh native CCC exchange directory")
    try:
        result = receive(args, exchange)
        (exchange / "android-receiver.json").write_text(json.dumps(result, indent=2) + "\n", encoding="utf-8")
        (exchange / "android-reopened").touch(exist_ok=False)
    except Exception as failure:
        (exchange / "android-failure").touch(exist_ok=True)
        if isinstance(failure, RuntimeError):
            parser.exit(1, f"{failure}\n")
        parser.exit(1, f"Android receiver failed ({failure.__class__.__name__})\n")


if __name__ == "__main__":
    main()
