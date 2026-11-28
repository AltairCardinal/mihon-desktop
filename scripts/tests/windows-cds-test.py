from __future__ import annotations

import os
import shutil
import subprocess
import sys
import tempfile
import unittest
import zipfile
from pathlib import Path

REPO = Path(__file__).resolve().parents[2]


@unittest.skipUnless(sys.platform == "win32", "Windows CDS installer")
class WindowsCdsTest(unittest.TestCase):
    def test_dump_and_verify_with_classpath_longer_than_windows_command_line(self) -> None:
        jdk_home = os.environ.get("JAVA_HOME")
        self.assertTrue(jdk_home, "JAVA_HOME must point to the Desktop build JDK")
        jlink = Path(jdk_home) / "bin/jlink.exe"
        with tempfile.TemporaryDirectory(prefix="mihon-cds-") as temporary:
            root = Path(temporary).resolve()
            directory = "preview path # "
            for name in ("preview 路径 # ", "preview café # "):
                try:
                    name.encode("mbcs")
                except UnicodeEncodeError:
                    continue
                directory = name
                break
            dist = root / (directory + "x" * 55) / ("Mihon Desktop " + "y" * 42)
            app = dist / "app"
            app.mkdir(parents=True)
            runtime = dist / "runtime"
            subprocess.run(
                [str(jlink), "--add-modules", "java.base", "--output", str(runtime)],
                check=True, capture_output=True, text=True, encoding="utf-8",
                creationflags=subprocess.CREATE_NO_WINDOW, timeout=60,
            )

            jar = app / "000.jar"
            with zipfile.ZipFile(jar, "w") as archive:
                archive.writestr("META-INF/MANIFEST.MF", "Manifest-Version: 1.0\r\n\r\n")
            jars = [jar]
            for index in range(1, 280):
                jars.append(app / f"{index:03d}.jar")
                shutil.copyfile(jar, jars[-1])
            self.assertGreater(len(";".join(map(str, jars))), 32767)
            config = "[Application]\n" + "".join(f"app.classpath=$APPDIR\\{path.name}\n" for path in jars)
            (app / "Mihon Desktop.cfg").write_text(config, encoding="utf-8")
            class_list = root / "classes to share.txt"
            class_list.write_text("java/lang/Object\n", encoding="utf-8")

            argument_directory = root / "temporary arguments"
            argument_directory.mkdir()
            result = subprocess.run(
                [
                    "powershell.exe", "-NoProfile", "-ExecutionPolicy", "Bypass", "-Command",
                    "[Console]::OutputEncoding = [Text.UTF8Encoding]::new($false); "
                    "& $env:MIHON_CDS_SCRIPT -DistPath $env:MIHON_CDS_DIST "
                    "-ClassList $env:MIHON_CDS_CLASSES -Verify; exit $LASTEXITCODE",
                ],
                env=dict(os.environ, TEMP=str(argument_directory), TMP=str(argument_directory),
                         MIHON_CDS_SCRIPT=str(REPO / "scripts/install-desktop-cds-archive.ps1"),
                         MIHON_CDS_DIST=str(dist), MIHON_CDS_CLASSES=str(class_list)),
                capture_output=True, text=True, encoding="utf-8",
                creationflags=subprocess.CREATE_NO_WINDOW, timeout=90,
            )
            self.assertEqual(0, result.returncode, result.stdout + result.stderr)
            self.assertGreater((runtime / "bin/server/classes.jsa").stat().st_size, 0)
            self.assertFalse(list(argument_directory.glob("mihon-cds-*.args")))


if __name__ == "__main__":
    unittest.main()
