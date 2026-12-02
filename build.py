"""Build against the plugin-api sources from the AM++ v1.7.1 release."""
import argparse
from pathlib import Path
import os
import subprocess
import zipfile
import tempfile
import shutil

root = Path(__file__).resolve().parent
p = argparse.ArgumentParser()
p.add_argument("--ampp", required=True, type=Path, help="AM++ v1.7.1 checkout")
p.add_argument("--sdk", required=True, type=Path, help="Android SDK with platform 37 and Build Tools 37.0.0")
p.add_argument("--out", type=Path, default=root / "StreamQuality-0.2.0.zip")
args = p.parse_args()
android = next(x for x in (args.sdk / "platforms").glob("android-37*/android.jar") if x.is_file())
jdk = Path(shutil.which("javac")).parent
suffix = ".exe" if os.name == "nt" else ""
def run(tool, *arguments):
    subprocess.run([str(jdk / (tool + suffix)), *map(str, arguments)], check=True)

def jar_tree(destination, directory):
    with zipfile.ZipFile(destination, "w", zipfile.ZIP_DEFLATED) as z:
        for file in sorted(directory.rglob("*.class")):
            z.write(file, file.relative_to(directory).as_posix())

with tempfile.TemporaryDirectory() as tmp:
    tmp = Path(tmp)
    sdk_classes, plugin_classes = tmp/"sdk", tmp/"plugin"
    sdk_classes.mkdir()
    plugin_classes.mkdir()
    sdk_src = args.ampp / "plugin-api/src/main/java"
    run("javac", "--release", "8", "-encoding", "UTF-8", "-cp", android, "-d", sdk_classes, *sorted(sdk_src.rglob("*.java")))
    jar_tree(tmp/"sdk.jar", sdk_classes)
    run("javac", "--release", "8", "-encoding", "UTF-8", "-cp", os.pathsep.join(map(str,[android,tmp/"sdk.jar"])),
        "-d", plugin_classes, *sorted((root/"src").rglob("*.java")))
    jar_tree(tmp/"plugin.jar", plugin_classes)
    run("java", "-cp", args.sdk/"build-tools/37.0.0/lib/d8.jar", "com.android.tools.r8.D8",
        "--release", "--min-api", 26, "--lib", android, "--classpath", tmp/"sdk.jar",
        "--output", tmp/"code.jar", tmp/"plugin.jar")
    with zipfile.ZipFile(args.out, "w", zipfile.ZIP_DEFLATED) as z:
        z.write(root/"plugin.json", "plugin.json")
        z.write(tmp/"code.jar", "code.jar")
print(args.out.resolve())
