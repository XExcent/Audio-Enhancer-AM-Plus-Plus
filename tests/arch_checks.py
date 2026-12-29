#!/usr/bin/env python3
"""
Mechanical architecture & bytecode guardrail gate for AudioEnhancer.

Enforces:
1. Presence & budget of cross-agent guardrail docs (AGENTS.md < 24 KB, CLAUDE.md, docs/ARCHITECTURE.md).
2. Downward-only debt ratchet against git HEAD (prevents agents from raising limits in arch_baseline.json).
3. Frozen flat root package (src/com/excent/audioenhancer/) & official subpackage topology.
4. Hard line-count ceilings for new files (500 logic / 650 Compose UI) & 0-growth ratchet for legacy files.
5. Reflection quarantine outside com.excent.audioenhancer.host.**.
6. JVM .class constant-pool subpackage DAG (no peer imports across usb / selection / sing / ui; no upward back-refs to legacy God classes).
7. JVM .class field limits (<= 10 mutable instance fields on new classes, 0 new mutable static fields, downward-only ratchet on legacy classes).
8. JVM .class pure state-machine quarantine (coordinator/**, **/model/**, *StateMachine, *Reducer, *Arbitrator, *Policy must be free of AudioTrack/View/Handler/Thread/Reflection side effects).
9. Mandatory InvariantFuzzRunner test coverage for every non-legacy *StateMachine / *Reducer / *Arbitrator.
"""
from __future__ import annotations

import argparse
import json
import re
import struct
import subprocess
import sys
from collections import defaultdict
from pathlib import Path

PACKAGE_ROOT = "com/excent/audioenhancer"
PACKAGE_DOT = "com.excent.audioenhancer"
ALLOWED_SUBPACKAGES = {"core", "host", "coordinator", "usb", "selection", "sing", "ui"}
PEER_FEATURE_PACKAGES = {"usb", "selection", "sing", "ui"}

# Legacy root value/utility types that extracted subpackages may still read during migration.
# God classes (QualityPlugin, StreamSelection, UsbAudioDeviceController, UsbExclusiveOutput,
# SingController, SingPipelineHooks, PlayerBadgeBinder, MenuIntegration, etc.) are intentionally excluded!
ALLOWED_ROOT_VALUE_REFS = {
    "com/excent/audioenhancer/AudioFormatUtil",
    "com/excent/audioenhancer/Mode",
    "com/excent/audioenhancer/NoTrackException",
    "com/excent/audioenhancer/Settings",
    "com/excent/audioenhancer/SingConfig",
    "com/excent/audioenhancer/UsbExclusiveConfig",
    "com/excent/audioenhancer/UsbOutput",
    "com/excent/audioenhancer/UsbPcmConverter",
}

FORBIDDEN_PURE_PREFIXES = (
    "android/view/",
    "android/widget/",
    "android/app/",
    "android/media/AudioTrack",
    "android/media/AudioManager",
    "android/hardware/usb/",
    "android/os/Handler",
    "android/os/Looper",
    "java/lang/Thread",
    "java/util/concurrent/Executor",
    "java/util/concurrent/Scheduled",
    "java/lang/reflect/",
    "dev/amenhancer/plugin/api/PluginHooks",
    "dev/amenhancer/plugin/api/PluginContext",
)

REFLECTION_SOURCE_PATTERNS = (
    re.compile(r"\bjava\.lang\.reflect\b"),
    re.compile(r"\bClass\.forName\s*\("),
    re.compile(r"\.getDeclaredField\s*\("),
    re.compile(r"\.getDeclaredFields\s*\("),
    re.compile(r"\.getDeclaredMethod\s*\("),
    re.compile(r"\.getDeclaredMethods\s*\("),
    re.compile(r"\.getDeclaredConstructor\s*\("),
    re.compile(r"\.getDeclaredConstructors\s*\("),
    re.compile(r"\.setAccessible\s*\("),
)

COMPOSE_UI_SUFFIXES = (
    "Page.kt",
    "PageView.kt",
    "HostView.kt",
    "Screen.kt",
    "PopupContent.kt",
    "Components.kt",
    "Overlay.kt",
    "OverlayHost.kt",
)

ACC_STATIC = 0x0008
ACC_FINAL = 0x0010
ACC_SYNTHETIC = 0x1000
ACC_ENUM = 0x4000


def parse_class_file(data: bytes) -> dict:
    """Parse JVM .class constant pool, fields, and referenced internal class names."""
    magic, _minor, _major, cp_count = struct.unpack_from(">IHHH", data, 0)
    if magic != 0xCAFEBABE:
        raise ValueError("Invalid JVM .class magic")
    pos = 10
    utf8_pool: dict[int, str] = {}
    class_entry_to_name_idx: dict[int, int] = {}
    class_name_indices: list[int] = []
    descriptor_indices: list[int] = []
    i = 1
    while i < cp_count:
        tag = data[pos]
        pos += 1
        if tag == 1:  # Utf8
            (length,) = struct.unpack_from(">H", data, pos)
            pos += 2
            utf8_pool[i] = data[pos : pos + length].decode("utf-8", "replace")
            pos += length
        elif tag in (3, 4):  # Integer, Float
            pos += 4
        elif tag in (5, 6):  # Long, Double (takes 2 slots)
            pos += 8
            i += 1
        elif tag == 7:  # Class
            (name_idx,) = struct.unpack_from(">H", data, pos)
            pos += 2
            class_entry_to_name_idx[i] = name_idx
            class_name_indices.append(name_idx)
        elif tag in (8, 16, 19, 20):  # String, MethodType, Module, Package
            pos += 2
        elif tag in (9, 10, 11, 17, 18):  # Fieldref, Methodref, InterfaceMethodref, Dynamic, InvokeDynamic
            pos += 4
        elif tag == 12:  # NameAndType
            _name_idx, desc_idx = struct.unpack_from(">HH", data, pos)
            pos += 4
            descriptor_indices.append(desc_idx)
        elif tag == 15:  # MethodHandle
            pos += 3
        else:
            raise ValueError(f"Unknown constant pool tag {tag} at index {i}")
        i += 1

    access_flags, this_idx, _super_idx, iface_count = struct.unpack_from(">HHHH", data, pos)
    pos += 8 + 2 * iface_count
    this_name = utf8_pool.get(class_entry_to_name_idx.get(this_idx, -1), "")

    (fields_count,) = struct.unpack_from(">H", data, pos)
    pos += 2
    mutable_instance_fields: list[str] = []
    mutable_static_fields: list[str] = []
    for _ in range(fields_count):
        f_flags, f_name_idx, f_desc_idx, attr_count = struct.unpack_from(">HHHH", data, pos)
        pos += 8
        descriptor_indices.append(f_desc_idx)
        for _ in range(attr_count):
            _a_name, a_len = struct.unpack_from(">HI", data, pos)
            pos += 6 + a_len
        f_name = utf8_pool.get(f_name_idx, "")
        is_synthetic = bool(f_flags & ACC_SYNTHETIC) or "$" in f_name
        is_final = bool(f_flags & ACC_FINAL)
        is_static = bool(f_flags & ACC_STATIC)
        is_enum_const = bool(f_flags & ACC_ENUM)
        if is_synthetic or is_final or is_enum_const:
            continue
        if is_static:
            mutable_static_fields.append(f_name)
        else:
            mutable_instance_fields.append(f_name)

    (methods_count,) = struct.unpack_from(">H", data, pos)
    pos += 2
    for _ in range(methods_count):
        _m_flags, _m_name_idx, m_desc_idx, attr_count = struct.unpack_from(">HHHH", data, pos)
        pos += 8
        descriptor_indices.append(m_desc_idx)
        for _ in range(attr_count):
            _a_name, a_len = struct.unpack_from(">HI", data, pos)
            pos += 6 + a_len

    referenced: set[str] = set()
    desc_type_re = re.compile(r"L([A-Za-z0-9_/$]+);")
    for idx in class_name_indices:
        raw = utf8_pool.get(idx, "")
        if not raw:
            continue
        if raw.startswith("["):
            for m in desc_type_re.finditer(raw):
                referenced.add(m.group(1))
        else:
            referenced.add(raw)
    for idx in descriptor_indices:
        raw = utf8_pool.get(idx, "")
        for m in desc_type_re.finditer(raw):
            referenced.add(m.group(1))
    referenced.discard(this_name)

    return {
        "name": this_name,
        "access_flags": access_flags,
        "mutable_instance_fields": mutable_instance_fields,
        "mutable_static_fields": mutable_static_fields,
        "referenced": referenced,
    }


def count_lines(path: Path) -> int:
    text = path.read_text(encoding="utf-8")
    if not text:
        return 0
    return len(text.splitlines())


def count_reflection_sites(path: Path) -> int:
    total = 0
    for line in path.read_text(encoding="utf-8").splitlines():
        stripped = line.strip()
        if stripped.startswith("//") or stripped.startswith("*") or stripped.startswith("/*"):
            continue
        for pat in REFLECTION_SOURCE_PATTERNS:
            total += len(pat.findall(stripped))
    return total


def is_compose_ui_file(rel_posix: str) -> bool:
    if rel_posix.startswith(f"src/{PACKAGE_ROOT}/ui/") and "/chrome/" not in rel_posix and "/model/" not in rel_posix:
        return rel_posix.endswith(".kt")
    return any(rel_posix.endswith(suffix) for suffix in COMPOSE_UI_SUFFIXES)


def subpackage_of_internal(internal_name: str) -> str | None:
    prefix = PACKAGE_ROOT + "/"
    if not internal_name.startswith(prefix):
        return None
    rest = internal_name[len(prefix) :]
    if "/" not in rest:
        return ""  # legacy root package
    return rest.split("/", 1)[0]


def top_level_internal_name(internal_name: str) -> str:
    return internal_name.split("$", 1)[0]


def is_pure_domain_class(internal_name: str, legacy_impure: set[str]) -> bool:
    if not internal_name.startswith(PACKAGE_ROOT + "/"):
        return False
    top = top_level_internal_name(internal_name)
    if top in legacy_impure:
        return False
    sub = subpackage_of_internal(top)
    if sub == "coordinator":
        return True
    parts = top[len(PACKAGE_ROOT) + 1 :].split("/")
    if "model" in parts[:-1]:
        return True
    simple = parts[-1]
    return simple.endswith(("StateMachine", "Reducer", "Arbitrator", "Policy"))


def check_guardrail_docs(repo: Path, errors: list[str]) -> int:
    checks = 0
    agents_md = repo / "AGENTS.md"
    claude_md = repo / "CLAUDE.md"
    arch_md = repo / "docs/ARCHITECTURE.md"
    skill_md = repo / ".agents/skills/arch-refactor/SKILL.md"
    hook_file = repo / ".githooks/pre-commit"
    run_py = repo / "tests/run.py"

    for required in (agents_md, claude_md, arch_md, skill_md, hook_file, run_py):
        checks += 1
        if not required.is_file() or required.stat().st_size == 0:
            errors.append(f"Missing or empty architectural guardrail file: {required.relative_to(repo).as_posix()}")

    if agents_md.is_file():
        checks += 1
        size = len(agents_md.read_bytes())
        if size > 24_000:
            errors.append(
                f"AGENTS.md is {size} bytes (> 24,000 byte always-on rule budget); keep it concise so agents never truncate rules."
            )
    if claude_md.is_file():
        checks += 1
        if "@AGENTS.md" not in claude_md.read_text(encoding="utf-8"):
            errors.append("CLAUDE.md must include '@AGENTS.md' so Claude Code shares the exact same guardrail source of truth.")
    if run_py.is_file():
        checks += 1
        run_text = run_py.read_text(encoding="utf-8")
        if "arch_checks.py" not in run_text or "--classes" not in run_text or "--fuzz-report" not in run_text:
            errors.append(
                "tests/run.py must invoke tests/arch_checks.py with both --classes and --fuzz-report "
                "so bytecode guardrails and >=2,000-sequence runtime fuzz coverage cannot be skipped."
            )
    return checks


def compare_ratchet_baselines(head: dict, current: dict, errors: list[str]) -> int:
    checks = 0
    for scalar_key in ("default_max_lines", "compose_ui_max_lines", "default_max_mutable_fields"):
        checks += 1
        if current.get(scalar_key, 0) > head.get(scalar_key, 0):
            errors.append(
                f"RATCHET TAMPERING: '{scalar_key}' increased from {head.get(scalar_key)} to {current.get(scalar_key)}."
            )

    for set_key in ("legacy_root_files", "legacy_impure_policy_classes"):
        checks += 1
        added = sorted(set(current.get(set_key, [])) - set(head.get(set_key, [])))
        if added:
            errors.append(
                f"RATCHET TAMPERING: New exemptions added to '{set_key}': {added}. Place new code in clean subpackages instead."
            )

    for map_key in (
        "legacy_file_max_lines",
        "legacy_class_max_mutable_fields",
        "legacy_mutable_static_fields",
        "legacy_reflection_files",
    ):
        cur_map = current.get(map_key, {})
        head_map = head.get(map_key, {})
        checks += 1
        added_keys = sorted(set(cur_map) - set(head_map))
        if added_keys:
            errors.append(
                f"RATCHET TAMPERING: New debt entries added to '{map_key}': {added_keys}. Extract focused components instead."
            )
        for k, cur_val in cur_map.items():
            if k in head_map:
                checks += 1
                if cur_val > head_map[k]:
                    errors.append(
                        f"RATCHET TAMPERING: '{map_key}[{k}]' raised from {head_map[k]} to {cur_val}. Debt ceilings may only decrease!"
                    )
    return checks


def check_ratchet_monotonicity(repo: Path, current: dict, errors: list[str]) -> int:
    """Verify arch_baseline.json never raises ceilings or adds new legacy exemptions vs git HEAD."""
    try:
        proc = subprocess.run(
            ["git", "show", "HEAD:tests/arch_baseline.json"],
            cwd=str(repo),
            capture_output=True,
            text=True,
            encoding="utf-8",
            timeout=5,
        )
    except (OSError, subprocess.SubprocessError):
        return 0
    if proc.returncode != 0 or not proc.stdout.strip():
        return 0  # Not yet committed in HEAD or running inside sandbox without external gitdir access.

    head = json.loads(proc.stdout)
    return compare_ratchet_baselines(head, current, errors)


def scan_sources(repo: Path) -> dict:
    ae_root = repo / "src" / PACKAGE_ROOT
    files = sorted([*ae_root.rglob("*.java"), *ae_root.rglob("*.kt")])
    root_files: list[str] = []
    line_counts: dict[str, int] = {}
    reflection_counts: dict[str, int] = {}
    package_mismatches: list[str] = []
    invalid_subpackages: list[str] = []

    pkg_re = re.compile(r"^\s*package\s+([A-Za-z0-9_.]+)\s*;?\s*$", re.MULTILINE)
    for f in files:
        rel = f.relative_to(repo).as_posix()
        rel_inside = f.relative_to(ae_root).as_posix()
        line_counts[rel] = count_lines(f)

        text = f.read_text(encoding="utf-8")
        m = pkg_re.search(text)
        expected_pkg = PACKAGE_DOT
        if "/" in rel_inside:
            sub_dir = rel_inside.rsplit("/", 1)[0]
            expected_pkg = PACKAGE_DOT + "." + sub_dir.replace("/", ".")
            top_sub = sub_dir.split("/", 1)[0]
            if top_sub not in ALLOWED_SUBPACKAGES:
                invalid_subpackages.append(f"{rel} (subpackage '{top_sub}' not in {sorted(ALLOWED_SUBPACKAGES)})")
        else:
            root_files.append(rel)

        actual_pkg = m.group(1) if m else "<missing>"
        if actual_pkg != expected_pkg:
            package_mismatches.append(f"{rel}: declared package '{actual_pkg}' != directory '{expected_pkg}'")

        if not rel_inside.startswith("host/"):
            rc = count_reflection_sites(f)
            if rc > 0:
                reflection_counts[rel] = rc

    return {
        "files": files,
        "root_files": sorted(root_files),
        "line_counts": line_counts,
        "reflection_counts": reflection_counts,
        "package_mismatches": package_mismatches,
        "invalid_subpackages": invalid_subpackages,
    }


def scan_bytecode(classes_dir: Path) -> dict:
    ae_class_dir = classes_dir / PACKAGE_ROOT
    parsed: dict[str, dict] = {}
    if not ae_class_dir.is_dir():
        raise RuntimeError(f"Missing compiled package directory: {ae_class_dir}")
    for cf in sorted(ae_class_dir.rglob("*.class")):
        info = parse_class_file(cf.read_bytes())
        parsed[info["name"]] = info
    return parsed


def check_sources(repo: Path, baseline: dict, src_scan: dict, errors: list[str]) -> int:
    checks = 0
    default_max = int(baseline["default_max_lines"])
    ui_max = int(baseline["compose_ui_max_lines"])
    legacy_roots = set(baseline["legacy_root_files"])
    legacy_lines: dict[str, int] = baseline["legacy_file_max_lines"]
    legacy_refl: dict[str, int] = baseline["legacy_reflection_files"]

    for mismatch in src_scan["package_mismatches"]:
        errors.append(f"PACKAGE MISMATCH: {mismatch}")
    for bad_sub in src_scan["invalid_subpackages"]:
        errors.append(f"INVALID SUBPACKAGE: {bad_sub}")
    checks += 2

    for rf in src_scan["root_files"]:
        checks += 1
        if rf not in legacy_roots:
            errors.append(
                f"FLAT-PACKAGE FREEZE VIOLATION: '{rf}' was added directly to src/{PACKAGE_ROOT}/. "
                f"Move it into one of {sorted(ALLOWED_SUBPACKAGES)}."
            )

    for rel, lines in src_scan["line_counts"].items():
        checks += 1
        limit = legacy_lines.get(rel, ui_max if is_compose_ui_file(rel) else default_max)
        if lines > limit:
            hint = (
                "Extract a focused <300-line component into a subpackage instead of inflating a legacy class."
                if rel in legacy_lines
                else "Split responsibilities into smaller single-purpose files."
            )
            errors.append(f"FILE SIZE LIMIT EXCEEDED: {rel} has {lines} lines (limit {limit}). {hint}")

    for rel, rc in src_scan["reflection_counts"].items():
        checks += 1
        allowed = legacy_refl.get(rel, 0)
        if rc > allowed:
            errors.append(
                f"REFLECTION QUARANTINE VIOLATION: {rel} has {rc} reflection sites (allowed {allowed}). "
                f"Move Apple Music / ExoPlayer reflection into src/{PACKAGE_ROOT}/host/."
            )
    return checks


MIN_FUZZ_SEQUENCES = 2000


def check_bytecode(
    repo: Path,
    baseline: dict,
    parsed: dict[str, dict],
    errors: list[str],
    fuzz_report: dict | None = None,
) -> int:
    checks = 0
    default_max_fields = int(baseline["default_max_mutable_fields"])
    legacy_fields: dict[str, int] = baseline["legacy_class_max_mutable_fields"]
    legacy_statics: dict[str, int] = baseline["legacy_mutable_static_fields"]
    legacy_impure = set(baseline["legacy_impure_policy_classes"])
    legacy_refl_classes = {
        f"com/excent/audioenhancer/{Path(p).stem}"
        for p in baseline["legacy_reflection_files"]
        if p.count("/") == 4  # src/com/excent/audioenhancer/<File>
    }

    pure_top_classes_requiring_fuzz: set[str] = set()

    for cname, info in parsed.items():
        sub = subpackage_of_internal(cname)
        top = top_level_internal_name(cname)

        # 1. Mutable static fields check (zero global mutable static state on new classes)
        checks += 1
        m_statics = info["mutable_static_fields"]
        allowed_statics = legacy_statics.get(cname, 0)
        if len(m_statics) > allowed_statics:
            errors.append(
                f"GLOBAL MUTABLE STATE VIOLATION: {cname} has {len(m_statics)} mutable static field(s) {m_statics} "
                f"(allowed {allowed_statics}). Inject state via explicit instances or immutable snapshots."
            )

        # 2. Mutable instance fields check
        checks += 1
        m_fields = info["mutable_instance_fields"]
        allowed_fields = legacy_fields.get(cname, default_max_fields)
        if len(m_fields) > allowed_fields:
            errors.append(
                f"STATE COMPLEXITY VIOLATION: {cname} has {len(m_fields)} mutable instance fields {m_fields} "
                f"(limit {allowed_fields}). Do not add boolean/state flags to bloated classes; extract a dedicated state machine."
            )

        # 3. Subpackage DAG check (applies to every class placed inside a subpackage)
        if sub:  # non-empty means inside core/host/coordinator/usb/selection/sing/ui
            for ref in info["referenced"]:
                ref_sub = subpackage_of_internal(ref)
                if ref_sub is None:
                    # External reference: check reflection quarantine in bytecode too
                    if sub != "host" and top not in legacy_refl_classes and ref.startswith("java/lang/reflect/"):
                        errors.append(
                            f"BYTECODE REFLECTION VIOLATION: {cname} references {ref} outside host/** subpackage."
                        )
                    continue

                checks += 1
                ref_top = top_level_internal_name(ref)
                if ref_sub == "":
                    # Subpackage referencing legacy flat root package: only stable value types allowed!
                    if ref_top not in ALLOWED_ROOT_VALUE_REFS:
                        errors.append(
                            f"UPWARD COUPLING VIOLATION: Subpackage class '{cname}' references legacy root class '{ref}'. "
                            f"Subpackages must not depend back on legacy root controllers."
                        )
                elif sub == "core" and ref_sub != "core":
                    errors.append(f"LAYER VIOLATION: core class '{cname}' must not depend on '{ref_sub}' ({ref}).")
                elif sub == "host" and ref_sub not in ("core", "host"):
                    errors.append(f"LAYER VIOLATION: host class '{cname}' must not depend on '{ref_sub}' ({ref}).")
                elif sub in PEER_FEATURE_PACKAGES and ref_sub not in ("core", "host", sub):
                    errors.append(
                        f"CROSS-DOMAIN COUPLING VIOLATION: '{sub}' class '{cname}' directly references '{ref_sub}' ({ref}). "
                        f"Coordinate cross-domain policies via coordinator/** snapshots."
                    )
                elif sub == "coordinator" and ref_sub == "host":
                    errors.append(
                        f"LAYER VIOLATION: coordinator class '{cname}' must not reference host reflection layer ({ref})."
                    )

        # 4. Pure state-machine / reducer / arbitrator zero-side-effect check
        if is_pure_domain_class(cname, legacy_impure):
            checks += 1
            for ref in info["referenced"]:
                if any(ref.startswith(prefix) for prefix in FORBIDDEN_PURE_PREFIXES):
                    errors.append(
                        f"IMPURE STATE MACHINE VIOLATION: Pure domain class '{cname}' references side-effect API '{ref}'. "
                        f"Keep Reducers/StateMachines/Arbitrators 100% deterministic JVM logic."
                    )
            simple_top = top.rsplit("/", 1)[-1]
            if sub and simple_top.endswith(("StateMachine", "Reducer", "Arbitrator")):
                pure_top_classes_requiring_fuzz.add(top)

    # 5. Mandatory InvariantFuzzRunner coverage for new subpackage StateMachines / Reducers / Arbitrators
    fuzz_runner = repo / "tests/InvariantFuzzRunner.java"
    checks += 1
    if not fuzz_runner.is_file():
        errors.append("Missing tests/InvariantFuzzRunner.java randomized state-machine invariant harness.")
    else:
        fuzz_suites: list[str] = []
        for tf in sorted((repo / "tests").rglob("*.java")):
            if tf.name == "InvariantFuzzRunner.java":
                continue
            txt = tf.read_text(encoding="utf-8")
            if "InvariantFuzzRunner" in txt:
                fuzz_suites.append(txt)
        for req_internal in sorted(pure_top_classes_requiring_fuzz):
            req_cls = req_internal.rsplit("/", 1)[-1]
            checks += 1
            if not any(req_cls in suite_txt for suite_txt in fuzz_suites):
                errors.append(
                    f"MISSING INVARIANT FUZZ TEST: Pure state machine '{req_cls}' must be verified by an "
                    f"InvariantFuzzRunner randomized property test suite under tests/."
                )

    if fuzz_report is not None:
        executed = fuzz_report.get("executed_sequences", {})
        if not isinstance(executed, dict):
            errors.append("INSUFFICIENT INVARIANT FUZZ COVERAGE: malformed fuzz report (missing executed_sequences map).")
        else:
            for req_internal in sorted(pure_top_classes_requiring_fuzz):
                checks += 1
                count = executed.get(req_internal, 0)
                if not isinstance(count, int) or count < MIN_FUZZ_SEQUENCES:
                    errors.append(
                        f"INSUFFICIENT INVARIANT FUZZ COVERAGE: Pure state machine '{req_internal}' executed "
                        f"{count} verified InvariantFuzzRunner sequence(s) (minimum required: {MIN_FUZZ_SEQUENCES})."
                    )

    return checks


def build_or_tighten_baseline(
    repo: Path, existing: dict | None, src_scan: dict, parsed: dict[str, dict] | None
) -> dict:
    default_max = existing.get("default_max_lines", 500) if existing else 500
    ui_max = existing.get("compose_ui_max_lines", 650) if existing else 650
    default_fields = existing.get("default_max_mutable_fields", 10) if existing else 10

    legacy_lines: dict[str, int] = {}
    for rel, lines in sorted(src_scan["line_counts"].items()):
        cap = ui_max if is_compose_ui_file(rel) else default_max
        if lines > cap:
            prev = existing["legacy_file_max_lines"].get(rel, lines) if existing else lines
            legacy_lines[rel] = min(prev, lines)

    legacy_refl: dict[str, int] = {}
    for rel, rc in sorted(src_scan["reflection_counts"].items()):
        if rc > 0:
            prev = existing["legacy_reflection_files"].get(rel, rc) if existing else rc
            legacy_refl[rel] = min(prev, rc)

    if parsed is not None:
        legacy_fields: dict[str, int] = {}
        legacy_statics: dict[str, int] = {}
        legacy_impure: list[str] = []
        existing_impure = set(existing.get("legacy_impure_policy_classes", [])) if existing else None
        for cname, info in sorted(parsed.items()):
            nf = len(info["mutable_instance_fields"])
            if nf > default_fields:
                prev = existing["legacy_class_max_mutable_fields"].get(cname, nf) if existing else nf
                legacy_fields[cname] = min(prev, nf)
            ns = len(info["mutable_static_fields"])
            if ns > 0:
                prev = existing["legacy_mutable_static_fields"].get(cname, ns) if existing else ns
                legacy_statics[cname] = min(prev, ns)

            top = top_level_internal_name(cname)
            sub = subpackage_of_internal(top)
            if sub == "" and top.rsplit("/", 1)[-1].endswith(("StateMachine", "Reducer", "Arbitrator", "Policy")):
                has_forbidden = any(
                    any(ref.startswith(p) for p in FORBIDDEN_PURE_PREFIXES) for ref in info["referenced"]
                )
                if has_forbidden and (existing_impure is None or top in existing_impure):
                    if top not in legacy_impure:
                        legacy_impure.append(top)
    elif existing:
        legacy_fields = existing["legacy_class_max_mutable_fields"]
        legacy_statics = existing["legacy_mutable_static_fields"]
        legacy_impure = existing["legacy_impure_policy_classes"]
    else:
        raise RuntimeError("--generate-baseline requires --classes so bytecode field ratchets are captured.")

    roots = sorted(src_scan["root_files"])
    if existing:
        roots = sorted(set(roots) & set(existing["legacy_root_files"]))

    return {
        "schema_version": 1,
        "default_max_lines": default_max,
        "compose_ui_max_lines": ui_max,
        "default_max_mutable_fields": default_fields,
        "legacy_root_files": roots,
        "legacy_file_max_lines": legacy_lines,
        "legacy_reflection_files": legacy_refl,
        "legacy_class_max_mutable_fields": legacy_fields,
        "legacy_mutable_static_fields": legacy_statics,
        "legacy_impure_policy_classes": sorted(legacy_impure),
    }


def compile_workspace_to_temp(repo: Path, sdk: Path, gradle_cache: Path, jdk_bin: Path, tmp_dir: Path) -> Path:
    import os
    sys.path.insert(0, str(repo))
    from build_artifacts import resolve_build_artifacts

    refs, _, compiler, compose = resolve_build_artifacts(repo, gradle_cache, tmp_dir)
    android = sdk / "platforms/android-37.0/android.jar"
    sdkjar = repo / "lib/ampp-plugin-api-v2.jar"
    refs += [android, sdkjar]
    classes = tmp_dir / "classes"
    classes.mkdir(parents=True, exist_ok=True)
    cp = os.pathsep.join(map(str, refs))
    java_exe = str(jdk_bin / ("java.exe" if os.name == "nt" else "java"))
    javac_exe = str(jdk_bin / ("javac.exe" if os.name == "nt" else "javac"))
    kt_files = sorted((repo / "src").rglob("*.kt"))
    java_files = sorted((repo / "src").rglob("*.java"))

    k_args = tmp_dir / "kotlinc.args"
    k_args.write_text(
        "\n".join(
            '"' + str(a).replace("\\", "/").replace('"', '\\"') + '"'
            for a in [
                "-Xmx2g",
                "-cp",
                os.pathsep.join([str(compiler), cp]),
                "org.jetbrains.kotlin.cli.jvm.K2JVMCompiler",
                "-no-stdlib",
                "-no-reflect",
                "-jvm-target",
                "21",
                "-Xplugin=" + str(compose),
                "-classpath",
                cp,
                "-d",
                str(classes),
                *map(str, kt_files),
                *map(str, java_files),
            ]
        ),
        encoding="utf-8",
    )
    subprocess.run([java_exe, "@" + str(k_args)], check=True)

    j_args = tmp_dir / "javac.args"
    j_args.write_text(
        "\n".join(
            '"' + str(a).replace("\\", "/") + '"'
            for a in [
                "--release",
                "21",
                "-encoding",
                "UTF-8",
                "-cp",
                str(classes) + os.pathsep + cp,
                "-d",
                str(classes),
                *map(str, java_files),
            ]
        ),
        encoding="utf-8",
    )
    subprocess.run([javac_exe, "@" + str(j_args)], check=True)
    return classes


def discover_local_toolchain(
    sdk_arg: Path | None, gradle_arg: Path | None, jdk_arg: Path | None
) -> tuple[Path | None, Path | None, Path | None]:
    """Auto-discover local Android 37 SDK, Gradle files-2.1 cache, and JDK 21 bin for pre-commit bytecode checks."""
    import os
    import shutil

    home = Path.home()
    sdk_candidates: list[Path] = []
    if sdk_arg is not None:
        sdk_candidates.append(sdk_arg)
    for env_key in ("AE_ANDROID_SDK", "ANDROID_HOME", "ANDROID_SDK_ROOT"):
        if os.environ.get(env_key):
            sdk_candidates.append(Path(os.environ[env_key]))
    sdk_candidates.extend([
        home / ".local/share/audioenhancer-toolchain/sdk",
        home / "AppData/Local/Android/Sdk",
        home / "Android/Sdk",
    ])
    sdk = next((p for p in sdk_candidates if (p / "platforms/android-37.0/android.jar").is_file()), None)

    cache_candidates: list[Path] = []
    if gradle_arg is not None:
        cache_candidates.append(gradle_arg)
    if os.environ.get("AE_GRADLE_CACHE"):
        cache_candidates.append(Path(os.environ["AE_GRADLE_CACHE"]))
    cache_candidates.extend([
        home / ".local/share/audioenhancer-toolchain/gradle-cache/files-2.1",
        home / ".gradle/caches/modules-2/files-2.1",
    ])
    gradle_cache = next(
        (p for p in cache_candidates if (p / "org.jetbrains.kotlin/kotlin-compiler-embeddable").is_dir()),
        None,
    )

    javac_name = "javac.exe" if os.name == "nt" else "javac"
    jdk_candidates: list[Path] = []
    if jdk_arg is not None:
        jdk_candidates.append(jdk_arg)
    if os.environ.get("AE_JDK_BIN"):
        jdk_candidates.append(Path(os.environ["AE_JDK_BIN"]))
    if os.environ.get("JAVA_HOME"):
        jdk_candidates.append(Path(os.environ["JAVA_HOME"]) / "bin")
    rea_jdk = home / ".local/share/rea/jdk-21"
    if rea_jdk.is_dir():
        for child in sorted(rea_jdk.iterdir(), reverse=True):
            jdk_candidates.append(child / "bin")
    which_javac = shutil.which("javac")
    if which_javac:
        jdk_candidates.append(Path(which_javac).parent)
    jdk_bin = next((p for p in jdk_candidates if (p / javac_name).is_file()), None)
    return sdk, gradle_cache, jdk_bin


def main() -> int:
    import shutil
    import tempfile

    parser = argparse.ArgumentParser(description="AudioEnhancer architecture & bytecode ratchet gate")
    parser.add_argument("--repo", type=Path, default=Path(__file__).resolve().parents[1])
    parser.add_argument("--classes", type=Path, default=None, help="Compiled classes directory for bytecode checks")
    parser.add_argument("--compile", action="store_true", help="Compile src/ into a temporary directory for bytecode checks")
    parser.add_argument(
        "--compile-if-available",
        action="store_true",
        help="Auto-discover local SDK/JDK/Gradle cache and run full JVM bytecode checks when available",
    )
    parser.add_argument("--sdk", type=Path, default=None, help="Android SDK path (required with --compile)")
    parser.add_argument(
        "--gradle-cache",
        type=Path,
        default=None,
        help="Gradle modules-2 files-2.1 cache path",
    )
    parser.add_argument("--jdk-bin", type=Path, default=None, help="JDK 21 bin directory (for --compile)")
    parser.add_argument(
        "--fuzz-report",
        type=Path,
        default=None,
        help="Verified runtime JSON fuzz coverage report emitted by InvariantFuzzRunner",
    )
    parser.add_argument("--generate-baseline", action="store_true", help="Bootstrap initial arch_baseline.json")
    parser.add_argument("--tighten", action="store_true", help="Tighten arch_baseline.json downward after refactoring")
    parser.add_argument("--allow-ratchet-increase", action="store_true", help="Override HEAD monotonicity check")
    args = parser.parse_args()

    repo = args.repo.resolve()
    baseline_path = repo / "tests/arch_baseline.json"
    src_scan = scan_sources(repo)
    temp_compile_ctx = None
    try:
        classes_dir = args.classes.resolve() if args.classes else None
        if (args.compile or args.compile_if_available) and classes_dir is None:
            sdk, gradle_cache, jdk_bin = discover_local_toolchain(args.sdk, args.gradle_cache, args.jdk_bin)
            if sdk is None or gradle_cache is None or jdk_bin is None:
                if args.compile:
                    print(
                        "ERROR: --compile requires Android 37 SDK, Gradle files-2.1 cache, and JDK 21 "
                        "(pass --sdk, --gradle-cache, --jdk-bin).",
                        file=sys.stderr,
                    )
                    return 1
                print(
                    "WARNING: Local Android SDK / JDK 21 / Gradle cache not found; pre-commit ran source-only "
                    "checks. Run tests/run.py before merge for JVM bytecode & fuzz-coverage verification.",
                    file=sys.stderr,
                )
            else:
                temp_compile_ctx = tempfile.TemporaryDirectory(prefix="ae-arch-compile-")
                classes_dir = compile_workspace_to_temp(
                    repo, sdk.resolve(), gradle_cache.resolve(), jdk_bin.resolve(), Path(temp_compile_ctx.name)
                )
        parsed = scan_bytecode(classes_dir) if classes_dir else None
    finally:
        if temp_compile_ctx is not None:
            temp_compile_ctx.cleanup()

    if args.generate_baseline or args.tighten:
        existing = json.loads(baseline_path.read_text(encoding="utf-8")) if (args.tighten and baseline_path.is_file()) else None
        updated = build_or_tighten_baseline(repo, existing, src_scan, parsed)
        baseline_path.write_text(json.dumps(updated, indent=2, ensure_ascii=False) + "\n", encoding="utf-8")
        print(f"Wrote tightened architecture baseline to {baseline_path.relative_to(repo).as_posix()}")
        return 0

    if not baseline_path.is_file():
        print("ERROR: Missing tests/arch_baseline.json", file=sys.stderr)
        return 1

    baseline = json.loads(baseline_path.read_text(encoding="utf-8"))
    fuzz_report = None
    if args.fuzz_report is not None:
        if not args.fuzz_report.is_file():
            print(f"ERROR: Missing fuzz coverage report: {args.fuzz_report}", file=sys.stderr)
            return 1
        fuzz_report = json.loads(args.fuzz_report.read_text(encoding="utf-8"))

    errors: list[str] = []
    total_checks = 0
    total_checks += check_guardrail_docs(repo, errors)
    if not args.allow_ratchet_increase:
        total_checks += check_ratchet_monotonicity(repo, baseline, errors)
    total_checks += check_sources(repo, baseline, src_scan, errors)
    if parsed is not None:
        total_checks += check_bytecode(repo, baseline, parsed, errors, fuzz_report=fuzz_report)

    if errors:
        print(f"\nARCHITECTURE GATE FAILED ({len(errors)} violation(s)):", file=sys.stderr)
        for idx, err in enumerate(errors, 1):
            print(f"  [{idx}] {err}", file=sys.stderr)
        print(
            "\nRead AGENTS.md and docs/ARCHITECTURE.md. Do NOT bump tests/arch_baseline.json; "
            "extract focused pure components into subpackages instead.",
            file=sys.stderr,
        )
        return 1

    mode_label = (
        "source + JVM bytecode + verified fuzz coverage"
        if parsed is not None and fuzz_report is not None
        else "source + JVM bytecode"
        if parsed is not None
        else "source-only"
    )
    print(f"{total_checks} architecture guardrail checks passed ({mode_label}).")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
