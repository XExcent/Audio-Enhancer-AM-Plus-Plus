#!/usr/bin/env python3
"""Run pinned upstream C++ host cases and the port-specific deterministic matrix."""
import argparse
from concurrent.futures import ThreadPoolExecutor
import os
from pathlib import Path
import re
import shlex
import subprocess
import tempfile

here = Path(__file__).resolve().parent
parser = argparse.ArgumentParser(description=__doc__)
parser.add_argument("--src", type=Path, default=here.parent.parent / "vendor/neriplayer")
parser.add_argument("--jobs", type=int, default=min(4, os.cpu_count() or 1))
parser.add_argument("--sanitizers", action="store_true", help="ASan+UBSan instrumentation")
parser.add_argument("--lab", action="store_true", help="also run five upstream shell harness self-checks (requires jps on PATH)")
args = parser.parse_args()
if args.jobs < 1:
    parser.error("--jobs must be positive")
root = args.src.resolve()
cpp = root / "modules/native/src/main/cpp"
test = cpp / "tests/usb"
cases = re.findall(r"^add_neri_usb_host_test\(\s+(\w+)\s+([\w/.-]+\.cpp)\s*\)", (test / "CMakeLists.txt").read_text(), re.M)
if len(cases) != 33 or len(set(cases)) != 33:
    raise SystemExit("Review upstream CMake list after a version change (expected 33 named cases)")
sources = re.findall(r"^\s+([\w/.-]+\.cpp)\s*$", (cpp / "usb/CMakeLists.txt").read_text(), re.M)
extra = re.findall(r'\$\{NERI_CPP_ROOT\}/usb/([\w/.-]+\.cpp)"', (test / "CMakeLists.txt").read_text())
if len(sources) != 22 or len(extra) != 5 or len(set(sources + extra)) != 27:
    raise SystemExit("Review upstream core/test-only sources (expected 22 + 5)")
cxx = shlex.split(os.environ.get("CXX", "c++"))
flags = ["-std=c++17", "-O2", "-g", "-UNDEBUG", "-pthread", "-I", str(cpp), "-isystem", str(cpp/"third_party")]
if args.sanitizers:
    flags += ["-fsanitize=address,undefined", "-fno-sanitize-recover=all", "-fno-omit-frame-pointer", "-no-pie"]
env = {**os.environ, "NERI_USB_TEST_SEED": "324508639"}

def call(argv, **kwargs):
    subprocess.run(argv, check=True, **kwargs)

with tempfile.TemporaryDirectory(prefix="neri-host-tests-") as tmp:
    build = Path(tmp)
    core = build / "libneri_usb_host.a"
    with ThreadPoolExecutor(args.jobs) as pool:
        def compile_core(pair):
            index, name = pair
            obj = build / f"core-{index}.o"
            call(cxx + flags + ["-c", str(cpp / "usb" / name), "-o", str(obj)])
            return str(obj)
        objects = list(pool.map(compile_core, enumerate(sources + extra)))
        archiver = os.environ.get("AR", "ar")
        call(([archiver] if Path(archiver).is_file() else shlex.split(archiver)) + ["rcs", str(core), *objects])
        def run_case(pair):
            target, source = pair
            binary = str(build / (target + (".exe" if os.name == "nt" else "")))
            call(cxx + flags + [str((test / source).resolve()), str(core), "-o", binary])
            call([binary], cwd=build, env=env, timeout=60)
            return target
        for name in pool.map(run_case, cases + [("usb_port_matrix", str(here / "usb_port_matrix.cpp"))]):
            print(f"PASS {name}", flush=True)
print("PASS 33 upstream C++ tests + 1 port-specific matrix")
if args.lab:
    import shutil
    if not shutil.which("jps"):
        raise SystemExit("jps from a JDK is required for --lab")
    argv = ["bash", str(root / "tools_pub/usb-async-lab"), "self-check", "--manifest",
            str(test / "config/run-manifest.example.yaml")]
    injections = {
        "WARNING": "warning classifier execution failed",
        "FINGERPRINT": "source fingerprint execution failed",
        "PORT": "listening port audit is unavailable",
        "DAEMON": "build daemon audit is unavailable",
    }
    lab_env = {key: value for key, value in env.items() if not key.startswith("NERI_USB_SELF_CHECK_FORCE_")}
    call(argv, cwd=root, env=lab_env, timeout=60)
    for kind, reason in injections.items():
        result = subprocess.run(argv, cwd=root, text=True, capture_output=True, timeout=60,
                                env={**lab_env, f"NERI_USB_SELF_CHECK_FORCE_{kind}_FAILURE": "1"})
        if result.returncode != 2 or f"usb-async-lab: {reason}" not in result.stderr:
            raise SystemExit(f"Lab forced {kind} failed unexpectedly: {result.returncode} {result.stdout} {result.stderr}")
        print(f"PASS upstream async-lab fails closed for {kind}: {reason}")
    print("PASS 5 additional upstream async-lab shell checks")
else:
    print("Upstream async-lab runner self-checks not requested; see --lab")
print("Not covered by this runner: Android/JNI, USB hardware")
