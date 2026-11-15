#!/usr/bin/env python3
"""Build the x64 WebView2 C ABI; SDK fetching is an explicit, pinned action."""
from __future__ import annotations

import argparse
import ctypes
import hashlib
import json
import os
from pathlib import Path
import shutil
import subprocess
import urllib.request
import zipfile

ROOT = Path(__file__).resolve().parents[1]
VERSION = "1.0.3537.50"
SDK_SHA256 = "5ea526bbd728adda0da4d31219267e96460494a427e4894c4e09d9f320f4b9aa"
SDK_URL = f"https://api.nuget.org/v3-flatcontainer/microsoft.web.webview2/{VERSION}/microsoft.web.webview2.{VERSION}.nupkg"


def digest(path: Path) -> str:
    with path.open("rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()


def run(args: list[str | Path], cwd: Path, env: dict[str, str]) -> str:
    result = subprocess.run([str(arg) for arg in args], cwd=cwd, env=env, capture_output=True,
                            creationflags=subprocess.CREATE_NO_WINDOW, check=False)
    # MSVC emits the system ANSI code page even with /utf-8 (which controls source encoding).
    encoding = "utf-8" if "-utf8" in args else f"cp{ctypes.windll.kernel32.GetACP()}"
    if result.stdout:
        print(result.stdout.decode(encoding), end="", flush=True)
    if result.stderr:
        print(result.stderr.decode(encoding), end="", flush=True)
    result.check_returncode()
    return result.stdout.decode(encoding)


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--output", type=Path, required=True)
    parser.add_argument("--fetch-sdk", action="store_true")
    parser.add_argument("--test-fixtures-dir", type=Path)
    args = parser.parse_args()
    if os.name != "nt":
        parser.error("Windows x64/MSVC and Windows SDK are required")
    build = ROOT / "app-desktop/build/windows-source-browser"
    build.mkdir(parents=True, exist_ok=True)
    cache = ROOT / "app-desktop/build/webview2-sdk"
    archive = cache / "sdk.zip"
    if not archive.is_file() and args.fetch_sdk:
        cache.mkdir(parents=True, exist_ok=True)
        with urllib.request.urlopen(SDK_URL, timeout=60) as response, archive.open("wb") as target:
            shutil.copyfileobj(response, target, 1024 * 1024)
    if not archive.is_file() or digest(archive) != SDK_SHA256:
        raise RuntimeError("Pinned WebView2 SDK missing or hash mismatch; run with --fetch-sdk after configuring the network")
    extracted = cache / "verified"
    with zipfile.ZipFile(archive) as package:
        package.extractall(extracted)
    native = extracted / "build/native"
    program_files = Path(os.environ.get("ProgramFiles(x86)", "C:/Program Files (x86)"))
    env = dict(os.environ)
    env["VSLANG"] = "1033"
    installation = run([program_files / "Microsoft Visual Studio/Installer/vswhere.exe", "-latest", "-products", "*",
                        "-requires", "Microsoft.VisualStudio.Component.VC.Tools.x86.x64", "-property", "installationPath", "-utf8"], build, env).strip()
    if not installation:
        raise RuntimeError("MSVC x64 tools are required")
    vc = sorted((Path(installation) / "VC/Tools/MSVC").iterdir())[-1]
    sdk = program_files / "Windows Kits/10"
    sdk_version = sorted(p.name for p in (sdk / "Include").iterdir()
                         if (p / "um/windows.h").is_file() and (sdk / "Lib" / p.name / "um/x64").is_dir())[-1]
    compiler = vc / "bin/Hostx64/x64/cl.exe"
    env["PATH"] = str(compiler.parent) + os.pathsep + env.get("PATH", "")
    env["INCLUDE"] = os.pathsep.join(str(p) for p in [vc / "include", native / "include"] +
                                   [sdk / "Include" / sdk_version / part for part in ("ucrt", "shared", "um", "winrt")])
    env["LIB"] = os.pathsep.join(str(p) for p in [vc / "lib/x64", native / "x64"] +
                               [sdk / "Lib" / sdk_version / part for part in ("ucrt/x64", "um/x64")])
    source = ROOT / "app-desktop/native/windows-source-browser/source_browser.cpp"
    output = args.output.resolve()
    output.parent.mkdir(parents=True, exist_ok=True)
    run([compiler, "/nologo", "/LD", "/MT", "/EHsc", "/std:c++17", "/utf-8", "/O2", "/Brepro", source,
         "/link", "/MACHINE:X64", "/INCREMENTAL:NO", "/OUT:" + str(output), "WebView2LoaderStatic.lib",
         "user32.lib", "ole32.lib", "version.lib", "advapi32.lib", "shell32.lib", "shlwapi.lib"], build, env)
    manifest = {"abi": 8, "architecture": "x64", "sdkVersion": VERSION, "sdkUrl": SDK_URL,
                "sdkSha256": SDK_SHA256, "compiler": str(compiler), "windowsSdk": sdk_version,
                "runtime": "Evergreen; static WebView2 loader and MSVC CRT", "dllSha256": digest(output),
                "sourceSha256": digest(source), "buildScriptSha256": digest(Path(__file__))}
    if args.test_fixtures_dir:
        fixtures = args.test_fixtures_dir.resolve()
        fixtures.mkdir(parents=True, exist_ok=True)
        fixture_source = source.parent / "test/abi_fixture.cpp"
        fixture_hashes = {}
        for name, defines in (("abi1", []), ("missing-abi", ["/DMISSING_ABI"]),
                              ("abi2", ["/DOLD_ABI"]), ("abi3", ["/DABI3"]),
                              ("abi4", ["/DABI4"]), ("abi5", ["/DABI5"]),
                              ("abi6", ["/DABI6"]),
                              ("abi7", ["/DABI7"]),
                              ("abi8-incomplete", ["/DCURRENT_ABI"]),
                              ("runtime-missing/mihon-source-browser", ["/DMISSING_RUNTIME"])):
            target = fixtures / f"{name}.dll"
            target.parent.mkdir(parents=True, exist_ok=True)
            object_name = name.replace("/", "-")
            run([compiler, "/nologo", "/LD", "/MT", "/O2", "/Brepro", *defines,
                 "/Fo" + str(build / f"{object_name}.obj"), fixture_source, "/link", "/MACHINE:X64", "/INCREMENTAL:NO",
                 "/OUT:" + str(target), "/IMPLIB:" + str(build / f"{object_name}.lib")], build, env)
            fixture_hashes[name] = digest(target)
        browser_fixture = source.parent / "test/browser_fixture.cpp"
        browser_output = fixtures / "browser/mihon-source-browser.dll"
        browser_output.parent.mkdir(parents=True, exist_ok=True)
        run([compiler, "/nologo", "/LD", "/MT", "/EHsc", "/std:c++17", "/utf-8", "/O2", "/Brepro",
             "/Fo" + str(build / "browser-fixture.obj"), browser_fixture,
             "/link", "/MACHINE:X64", "/INCREMENTAL:NO", "/OUT:" + str(browser_output),
             "/IMPLIB:" + str(build / "browser-fixture.lib"), "WebView2LoaderStatic.lib",
             "user32.lib", "ole32.lib", "version.lib", "advapi32.lib", "shell32.lib", "shlwapi.lib"], build, env)
        fixture_hashes["browser/mihon-source-browser.dll"] = digest(browser_output)
        initialization_fixture = source.parent / "test/initialization_fixture.cpp"
        initialization_output = fixtures / "initialization-error/mihon-source-browser.dll"
        initialization_output.parent.mkdir(parents=True, exist_ok=True)
        run([compiler, "/nologo", "/LD", "/MT", "/EHsc", "/std:c++17", "/utf-8", "/O2", "/Brepro",
             "/Fo" + str(build / "initialization-fixture.obj"), initialization_fixture,
             "/link", "/MACHINE:X64", "/INCREMENTAL:NO", "/OUT:" + str(initialization_output),
             "/IMPLIB:" + str(build / "initialization-fixture.lib"), "WebView2LoaderStatic.lib",
             "user32.lib", "ole32.lib", "version.lib", "advapi32.lib", "shell32.lib", "shlwapi.lib"], build, env)
        fixture_hashes["initialization-error/mihon-source-browser.dll"] = digest(initialization_output)
        network_fixture = source.parent / "test/network_fault_fixture.cpp"
        network_output = fixtures / "network-fault/mihon-source-browser.dll"
        network_output.parent.mkdir(parents=True, exist_ok=True)
        run([compiler, "/nologo", "/LD", "/MT", "/EHsc", "/std:c++17", "/utf-8", "/O2", "/Brepro",
             "/Fo" + str(build / "network-fault-fixture.obj"), network_fixture,
             "/link", "/MACHINE:X64", "/INCREMENTAL:NO", "/OUT:" + str(network_output),
             "/IMPLIB:" + str(build / "network-fault-fixture.lib"), "WebView2LoaderStatic.lib",
             "user32.lib", "ole32.lib", "version.lib", "advapi32.lib", "shell32.lib", "shlwapi.lib"], build, env)
        fixture_hashes["network-fault/mihon-source-browser.dll"] = digest(network_output)
        keytool = shutil.which("keytool")
        if not keytool:
            raise RuntimeError("JDK keytool is required for the isolated HTTPS test fixture")
        certificate = fixtures / "tls-fixture.p12"
        if not certificate.resolve().is_relative_to((ROOT / "app-desktop/build").resolve()):
            raise RuntimeError("Test certificates must remain inside app-desktop/build")
        certificate.unlink(missing_ok=True)
        run([keytool, "-genkeypair", "-noprompt", "-alias", "fixture", "-keyalg", "RSA", "-keysize", "2048",
             "-sigalg", "SHA256withRSA", "-dname", "CN=sb01.localhost", "-validity", "2",
             "-ext", "SAN=dns:sb01.localhost,dns:api.sb01.localhost", "-storetype", "PKCS12",
             "-keystore", certificate, "-storepass", "local-test-fixture"], build, env)
        manifest["testFixtures"] = {"sourceSha256": digest(fixture_source), "dllSha256": fixture_hashes}
        manifest["testFixtures"]["browserSourceSha256"] = digest(browser_fixture)
        manifest["testFixtures"]["presentationSourceSha256"] = digest(source.parent / "test/presentation_fixture.cpp")
        manifest["testFixtures"]["hostShapeSourceSha256"] = digest(source.parent / "test/host_shape_fixture.cpp")
        manifest["testFixtures"]["focusSourceSha256"] = digest(source.parent / "test/focus_fixture.cpp")
        manifest["testFixtures"]["focusIntentSourceSha256"] = digest(source.parent / "test/focus_intent_fixture.cpp")
        manifest["testFixtures"]["attachmentSourceSha256"] = digest(source.parent / "test/attachment_fixture.cpp")
        manifest["testFixtures"]["initializationSourceSha256"] = digest(initialization_fixture)
        manifest["testFixtures"]["networkFaultSourceSha256"] = digest(network_fixture)
        manifest["testFixtures"]["dialogSourceSha256"] = digest(source.parent / "test/dialog_fixture.cpp")
        manifest["testFixtures"]["historySourceSha256"] = digest(source.parent / "test/history_fixture.cpp")
    output.with_suffix(".build.json").write_text(json.dumps(manifest, indent=2) + "\n", encoding="utf-8")
    shutil.copyfile(extracted / "LICENSE.txt", output.parent / "WebView2-LICENSE.txt")
    print(f"Source browser DLL: {output}", flush=True)


if __name__ == "__main__":
    main()
