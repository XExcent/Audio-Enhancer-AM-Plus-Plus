#!/usr/bin/env python3
"""Builds the Atmos runtime of AM++ Audio Enhancer.

Shipped (arm64-v8a, loaded from app data at runtime):
  libopenjoc_jni.so  OpenJOC C ABI (static) + the JNI shim in openjoc-jni/jni/openjoc_jni.c
  libamdl_jni.so     Widevine license exchange + asset decryption (amdl-jni Rust crate)

Both are packaged into the deterministic archive that AtmosRuntimeManager
downloads (atmos-runtime-<version>-arm64-v8a.zip). With --host the same two
bridges are also built for the desktop JVM so tests/AtmosChecks.java can run
the native checks without a device.

Prerequisites: Rust stable (aarch64-linux-android target installed), a recent
Android NDK (r28+ for 16 KiB page support), and a checkout of chyinan/OpenJOC.

  python native/build_android.py --openjoc <OpenJOC checkout> --ndk <android-ndk> [--host]
  python native/build_android.py --openjoc ... --ndk ... --pin     # also pin the archive hash
  python native/build_android.py --package-only                    # repack existing outputs
"""
import argparse
import hashlib
import json
import os
import re
import shutil
import subprocess
import sys
import time
import zipfile
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
NATIVE = ROOT / "native"
OUT = ROOT / "build" / "native"
TARGET = "aarch64-linux-android"
API = 26
MIN_PAGE = 16384
LIB_OPENJOC = "libopenjoc_jni.so"
LIB_AMDL = "libamdl_jni.so"
MANAGER = ROOT / "src/com/excent/audioenhancer/AtmosRuntimeManager.kt"
AMDL_COMMIT = "01b373d"
ALLOWED_NEEDED = {"libc.so", "libm.so", "libdl.so", "liblog.so"}
REQUIRED_EXPORTS = {
    LIB_OPENJOC: "Java_com_excent_audioenhancer_atmos_OpenJocNative_",
    LIB_AMDL: "Java_com_excent_audioenhancer_atmos_AmdlNative_",
}


def log(message: str) -> None:
    print(f"==> {message}", flush=True)


def run(command, cwd=None, env=None) -> None:
    printable = " ".join(str(part) for part in command)
    print(f"    $ {printable}", flush=True)
    subprocess.run([str(part) for part in command], cwd=cwd, env=env, check=True)


def toolchain_dir(ndk: Path) -> Path:
    prebuilt = ndk / "toolchains" / "llvm" / "prebuilt"
    matches = sorted(path for path in prebuilt.iterdir() if (path / "bin" / "clang.exe").is_file()
                     or (path / "bin" / "clang").is_file())
    if not matches:
        raise SystemExit(f"no LLVM toolchain found under {prebuilt}")
    return matches[0] / "bin"


def cargo() -> str:
    cargo = os.environ.get("CARGO") or shutil.which("cargo")
    if not cargo:
        raise SystemExit("cargo not found on PATH (install Rust or set CARGO)")
    return cargo


def rust_env(ndk_tools: Path) -> dict:
    env = dict(os.environ)
    linker = ndk_tools / f"{TARGET}{API}-clang"
    if os.name == "nt":
        linker = linker.with_suffix(".cmd")
    env["CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER"] = str(linker)
    env.setdefault("CARGO_NET_RETRY", "3")
    return env


def build_openjoc(openjoc: Path, env: dict, host: bool) -> None:
    target_dir = OUT / "openjoc-target"
    log(f"building OpenJOC C ABI for {TARGET} (this takes several minutes the first time)")
    run([cargo(), "build", "--release", "--target", TARGET, "-p", "openjoc-capi"], cwd=openjoc,
        env={**env, "CARGO_TARGET_DIR": str(target_dir)})
    if host:
        log("building OpenJOC C ABI for the host JVM")
        run([cargo(), "build", "--release", "-p", "openjoc-capi"], cwd=openjoc,
            env={**env, "CARGO_TARGET_DIR": str(target_dir)})


def build_amdl(env: dict, host: bool) -> None:
    crate = NATIVE / "amdl-jni"
    target_dir = OUT / "amdl-target"
    log(f"building amdl-jni for {TARGET}")
    run([cargo(), "build", "--release", "--target", TARGET], cwd=crate,
        env={**env, "CARGO_TARGET_DIR": str(target_dir)})
    if host:
        log("building amdl-jni for the host JVM")
        run([cargo(), "build", "--release"], cwd=crate, env={**env, "CARGO_TARGET_DIR": str(target_dir)})


def host_exe(name: str) -> str:
    return name + (".exe" if os.name == "nt" else "")


def build_openjoc_jni(openjoc: Path, ndk_tools: Path, host: bool) -> None:
    source = NATIVE / "openjoc-jni" / "jni" / "openjoc_jni.c"
    include = openjoc / "crates" / "openjoc-capi" / "include"
    static = OUT / "openjoc-target" / TARGET / "release" / "libopenjoc_capi.a"
    sysroot = ndk_tools.parent / "sysroot"
    arm64_out = OUT / "out" / "arm64-v8a"
    arm64_out.mkdir(parents=True, exist_ok=True)
    unstripped = arm64_out / "libopenjoc_jni.unstripped.so"
    log("linking libopenjoc_jni.so (arm64-v8a)")
    run([ndk_tools / host_exe("clang"), f"--target={TARGET}{API}", f"--sysroot={sysroot}",
         "-O2", "-fPIC", "-fvisibility=hidden", "-shared", "-Wall", "-Wextra", "-Wno-unused-parameter",
         f"-I{include}", "-o", unstripped, source, static,
         "-llog", "-ldl", "-lm", "-Wl,--no-undefined", "-Wl,--exclude-libs,ALL",
         f"-Wl,-z,max-page-size={MIN_PAGE}"])
    # The archive holds the stripped copy; the unstripped one stays for crash symbolisation.
    run([ndk_tools / host_exe("llvm-strip"), "--strip-unneeded", "-o", arm64_out / LIB_OPENJOC, unstripped])
    if not host:
        return
    is_windows = os.name == "nt"
    release = OUT / "openjoc-target" / "release"
    host_out = OUT / "host"
    host_out.mkdir(parents=True, exist_ok=True)
    library = release / ("openjoc_capi.dll" if is_windows else "libopenjoc_capi.so")
    shutil.copy2(library, host_out / library.name)
    output = host_out / ("openjoc_jni.dll" if is_windows else "libopenjoc_jni.so")
    compiler = os.environ.get("HOST_CC") or os.environ.get("W64_GCC") or shutil.which("gcc")
    if not compiler:
        raise SystemExit("no host C compiler: set HOST_CC (or W64_GCC) or build without --host")
    jdk = os.environ.get("JDK_HOME") or os.environ.get("JAVA_HOME")
    if not jdk:
        raise SystemExit("no JDK for jni.h: pass --jdk-home or set JDK_HOME")
    jdk_home = Path(jdk)
    log(f"linking {output.name} (host)")
    run([compiler, "-O2", "-fPIC", "-shared", "-Wall", "-Wextra", "-Wno-unused-parameter",
         "-Wl,--exclude-libs,ALL", f"-I{include}", f"-I{jdk_home / 'include'}",
         f"-I{jdk_home / 'include' / ('win32' if is_windows else 'linux')}",
         "-o", output, source, f"-L{release}", "-lopenjoc_capi"])


def stage_amdl(host: bool) -> None:
    arm64_out = OUT / "out" / "arm64-v8a"
    built = OUT / "amdl-target" / TARGET / "release" / LIB_AMDL
    if not built.is_file():
        raise SystemExit(f"{built} missing; run without --package-only first")
    shutil.copy2(built, arm64_out / LIB_AMDL)
    if host:
        library = OUT / "amdl-target" / "release" / ("amdl_jni.dll" if os.name == "nt" else "libamdl_jni.so")
        host_out = OUT / "host"
        host_out.mkdir(parents=True, exist_ok=True)
        shutil.copy2(library, host_out / library.name)


def read_elf(path: Path) -> dict:
    """Minimal ELF64 little-endian reader for the load rules the plugin enforces."""
    data = path.read_bytes()
    if data[:4] != b"\x7fELF" or data[4] != 2 or data[5] != 1:
        raise SystemExit(f"{path.name}: not a little-endian 64-bit ELF")
    e_machine = int.from_bytes(data[18:20], "little")
    e_type = int.from_bytes(data[16:18], "little")
    e_phoff = int.from_bytes(data[32:40], "little")
    e_phentsize = int.from_bytes(data[54:56], "little")
    e_phnum = int.from_bytes(data[56:58], "little")
    loads = []
    for index in range(e_phnum):
        base = e_phoff + index * e_phentsize
        kind = int.from_bytes(data[base:base + 4], "little")
        if kind == 1:
            loads.append(int.from_bytes(data[base + 48:base + 56], "little"))
    return {"machine": e_machine, "type": e_type, "loads": loads}


def verify_arm64(ndk_tools: Path, libraries: tuple) -> dict:
    """Every rule the plugin relies on when it loads the library from app data."""
    result = {}
    for name in libraries:
        prefix = REQUIRED_EXPORTS[name]
        path = OUT / "out" / "arm64-v8a" / name
        elf = read_elf(path)
        if elf["machine"] != 183 or elf["type"] != 3:
            raise SystemExit(f"{name}: expected an AArch64 shared object")
        if not elf["loads"] or min(elf["loads"]) < MIN_PAGE:
            raise SystemExit(f"{name}: PT_LOAD alignment below 16 KiB: {elf['loads']}")
        listing = subprocess.run([str(ndk_tools / host_exe("llvm-readelf")), "-d", "--dyn-syms", str(path)],
                                 capture_output=True, text=True, check=True).stdout
        needed = set(re.findall(r"\(NEEDED\)\s+Shared library: \[(.+?)\]", listing))
        if not needed <= ALLOWED_NEEDED:
            raise SystemExit(f"{name}: unexpected NEEDED entries {sorted(needed)}")
        java_lines = [line.split()[-1] for line in listing.splitlines() if "Java_" in line]
        defined = {line.split()[-1] for line in listing.splitlines() if "Java_" in line and " UND " not in line}
        undefined = sorted(symbol for symbol in java_lines if symbol not in defined)
        if undefined:
            raise SystemExit(f"{name}: unresolved JNI symbols {undefined}")
        foreign = sorted(symbol for symbol in defined if not symbol.startswith(prefix))
        if foreign:
            raise SystemExit(f"{name}: JNI exports outside this plugin's package: {foreign}")
        missing = sorted(jni_exports_for(name) - defined)
        if missing:
            raise SystemExit(f"{name}: JNI methods declared in Kotlin but not exported: {missing}")
        log(f"verified {name}: {path.stat().st_size} bytes, NEEDED {sorted(needed)}, {len(defined)} JNI exports")
        result[name] = {"bytes": path.stat().st_size, "needed": sorted(needed), "jniExports": len(defined)}
    return result


def jni_exports_for(name: str) -> set:
    """JNI method names the Kotlin bindings expect, read from the Kotlin sources."""
    source = (ROOT / "src/com/excent/audioenhancer/atmos" /
              ("OpenJocDecoder.kt" if name == LIB_OPENJOC else "AmdlBridge.kt")).read_text(encoding="utf8")
    holder = "OpenJocNative" if name == LIB_OPENJOC else "AmdlNative"
    body = re.search(rf"internal object {holder} \{{(.*?)\n\}}", source, re.S)
    if not body:
        raise SystemExit(f"could not find `internal object {holder}` in the Kotlin sources")
    prefix = "com_excent_audioenhancer_atmos_" + holder
    return {f"Java_{prefix}_{method}" for method in re.findall(r"external fun (\w+)\(", body.group(1))}


def sha256(path: Path) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as handle:
        for block in iter(lambda: handle.read(1024 * 1024), b""):
            digest.update(block)
    return digest.hexdigest()


def runtime_version() -> int:
    match = re.search(r'const val RUNTIME_VERSION = "(\d+)"', MANAGER.read_text(encoding="utf8"))
    if not match:
        raise SystemExit("RUNTIME_VERSION not found in AtmosRuntimeManager.kt")
    return int(match.group(1))


def openjoc_commit(openjoc: Path | None) -> str:
    if not openjoc:
        return "unknown"
    done = subprocess.run(["git", "-C", str(openjoc), "rev-parse", "HEAD"], capture_output=True, text=True)
    return done.stdout.strip() if done.returncode == 0 else "unknown"


def package(openjoc: Path | None, libraries: tuple) -> Path:
    version = runtime_version()
    stamp = (1980, 1, 1, 0, 0, 0)
    entries = []
    for name in libraries:
        path = OUT / "out" / "arm64-v8a" / name
        entries.append((f"arm64-v8a/{name}", path.read_bytes(), 0o755))
    manifest = {
        "format": 1,
        "runtimeVersion": version,
        "abi": "arm64-v8a",
        "openjoc": {"version": "0.21.1", "abi": "1.7", "commit": openjoc_commit(openjoc)},
        "amdl": {"origin": "https://github.com/Kyant0/AMDL", "commit": AMDL_COMMIT, "license": "GPL-3.0"},
        "minApi": API,
        "libraries": {name: {"bytes": len(blob), "sha256": hashlib.sha256(blob).hexdigest()}
                      for name, blob, _ in entries},
    }
    entries.append(("manifest.json", (json.dumps(manifest, indent=2, sort_keys=True) + "\n").encode("utf8"), 0o644))
    # Both libraries travel with their licenses: OpenJOC is Apache-2.0, the AMDL bridge GPL-3.0.
    if not openjoc:
        raise SystemExit("--openjoc is required to include the OpenJOC license and notices")
    for name in ("LICENSE", "THIRD_PARTY_NOTICES.md"):
        entries.append((f"licenses/OpenJOC/{name}", (openjoc / name).read_bytes(), 0o644))
    entries.append(("licenses/AMDL/LICENSE", (NATIVE / "amdl-jni" / "LICENSE").read_bytes(), 0o644))
    archive = OUT / "out" / f"atmos-runtime-{version}-arm64-v8a.zip"
    with zipfile.ZipFile(archive, "w", compression=zipfile.ZIP_DEFLATED, compresslevel=9) as bundle:
        for name, blob, mode in entries:
            info = zipfile.ZipInfo(name, date_time=stamp)
            info.compress_type = zipfile.ZIP_DEFLATED
            info.external_attr = (0o100000 + mode) << 16
            info.create_system = 3
            bundle.writestr(info, blob)
    return archive


def pin(archive: Path) -> None:
    """Writes the digests of the staged libraries and of the archive into AtmosRuntimeManager.kt."""
    digest = sha256(archive)
    size = archive.stat().st_size
    # The manager keeps whatever line endings it already has.
    newline = "\r\n" if b"\r\n" in MANAGER.read_bytes() else "\n"
    source = MANAGER.read_text(encoding="utf8")
    for constant, library in (("OPENJOC_SHA256", LIB_OPENJOC), ("AMDL_SHA256", LIB_AMDL)):
        library_hash = sha256(OUT / "out" / "arm64-v8a" / library)
        source, count = re.subn(rf'const val {constant} = "[0-9a-f]*"', f'const val {constant} = "{library_hash}"', source)
        if count != 1:
            raise SystemExit(f"Missing {constant}")
    source, replaced_hash = re.subn(r'const val RUNTIME_SHA256 = "[0-9a-f]*"', f'const val RUNTIME_SHA256 = "{digest}"', source)
    source, replaced_size = re.subn(r"const val RUNTIME_SIZE_BYTES = \d+L", f"const val RUNTIME_SIZE_BYTES = {size}L", source)
    if replaced_hash != 1 or replaced_size != 1:
        raise SystemExit("could not find RUNTIME_SHA256 / RUNTIME_SIZE_BYTES in AtmosRuntimeManager.kt")
    MANAGER.write_text(source, encoding="utf8", newline=newline)
    log(f"pinned {archive.name}: sha256={digest} size={size}")


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--openjoc", type=Path, help="checkout of chyinan/OpenJOC (required unless --package-only)")
    parser.add_argument("--ndk", type=Path, help="Android NDK directory (required unless --package-only)")
    parser.add_argument("--host", action="store_true", help="also build the desktop bridges used by AtmosChecks")
    parser.add_argument("--package-only", action="store_true", help="skip compilation, verify + repack existing outputs")
    parser.add_argument("--pin", action="store_true", help="write the archive SHA-256/size into AtmosRuntimeManager.kt")
    args = parser.parse_args()

    if not args.package_only:
        if not args.openjoc or not args.ndk:
            parser.error("--openjoc and --ndk are required")
        ndk_tools = toolchain_dir(args.ndk)
        env = rust_env(ndk_tools)
        build_openjoc(args.openjoc, env, args.host)
        build_openjoc_jni(args.openjoc, ndk_tools, args.host)
        build_amdl(env, args.host)
        stage_amdl(args.host)
    else:
        ndk_tools = None
    if ndk_tools is None:
        ndk = args.ndk or os.environ.get("NDK_HOME")
        if not ndk:
            raise SystemExit("--ndk (or NDK_HOME) is needed to verify the libraries")
        ndk_tools = toolchain_dir(Path(ndk))
    libraries = tuple(REQUIRED_EXPORTS)
    verify_arm64(ndk_tools, libraries)
    archive = package(args.openjoc, libraries)
    log(f"archive {archive} ({archive.stat().st_size} bytes) sha256={sha256(archive)}")
    if args.pin:
        pin(archive)


if __name__ == "__main__":
    start = time.time()
    main()
    log(f"done in {time.time() - start:.0f}s")
