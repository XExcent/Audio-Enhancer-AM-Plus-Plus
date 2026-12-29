#!/usr/bin/env python3
"""
Negative self-tests for tests/arch_checks.py.

Proves mechanically that the architecture & bytecode guardrail gate actively blocks all 8
classes of agent regressions:
1. Flat root package file dumping (FLAT-PACKAGE FREEZE VIOLATION)
2. Legacy God-class line-count inflation (FILE SIZE LIMIT EXCEEDED)
3. Reflection added outside host/** subpackage (REFLECTION QUARANTINE VIOLATION)
4. Bloated class mutable instance field inflation in bytecode (STATE COMPLEXITY VIOLATION)
5. New global mutable static field in bytecode (GLOBAL MUTABLE STATE VIOLATION)
6. Cross-domain subpackage coupling in bytecode, e.g. usb -> sing (CROSS-DOMAIN COUPLING VIOLATION)
7. Upward dependency from subpackage back to legacy God class (UPWARD COUPLING VIOLATION)
8. Side-effect API (Handler/AudioTrack/View) or missing InvariantFuzzRunner in a pure StateMachine
   (IMPURE STATE MACHINE VIOLATION & MISSING INVARIANT FUZZ TEST)
"""
from __future__ import annotations

import json
import shutil
import struct
import tempfile
from pathlib import Path
import sys

sys.path.insert(0, str(Path(__file__).resolve().parent))
import arch_checks  # noqa: E402


def make_synthetic_class(
    this_internal: str,
    referenced_internals: list[str] = (),
    mutable_instance_fields: int = 0,
    mutable_static_fields: int = 0,
) -> bytes:
    """Build a minimal valid JVM .class binary (Java 21, major 65) for negative bytecode tests."""
    utf8_items: list[str] = []
    cp_entries: list[bytes] = []

    def add_utf8(s: str) -> int:
        raw = s.encode("utf-8")
        cp_entries.append(b"\x01" + struct.pack(">H", len(raw)) + raw)
        utf8_items.append(s)
        return len(cp_entries)

    def add_class(internal_name: str) -> int:
        name_idx = add_utf8(internal_name)
        cp_entries.append(b"\x07" + struct.pack(">H", name_idx))
        return len(cp_entries)

    this_cls_idx = add_class(this_internal)
    super_cls_idx = add_class("java/lang/Object")
    for ref in referenced_internals:
        add_class(ref)

    field_records: list[bytes] = []
    int_desc_idx = add_utf8("I")
    for idx in range(mutable_instance_fields):
        f_name_idx = add_utf8(f"mutableField{idx}")
        # flags=0x0002 (private, non-static, non-final), 0 attributes
        field_records.append(struct.pack(">HHHH", 0x0002, f_name_idx, int_desc_idx, 0))
    for idx in range(mutable_static_fields):
        f_name_idx = add_utf8(f"mutableStatic{idx}")
        # flags=0x000A (private static, non-final), 0 attributes
        field_records.append(struct.pack(">HHHH", 0x000A, f_name_idx, int_desc_idx, 0))

    cp_count = len(cp_entries) + 1
    header = struct.pack(">IHHH", 0xCAFEBABE, 0, 65, cp_count) + b"".join(cp_entries)
    class_hdr = struct.pack(">HHHH", 0x0021, this_cls_idx, super_cls_idx, 0)
    fields_bin = struct.pack(">H", len(field_records)) + b"".join(field_records)
    methods_attrs_bin = struct.pack(">HH", 0, 0)
    return header + class_hdr + fields_bin + methods_attrs_bin


def assert_violation(label: str, errors: list[str], expected_substring: str) -> None:
    if not any(expected_substring in e for e in errors):
        raise AssertionError(f"[{label}] Expected error containing '{expected_substring}', got: {errors}")


def main() -> int:
    repo = Path(__file__).resolve().parents[1]
    baseline_path = repo / "tests/arch_baseline.json"
    baseline = json.loads(baseline_path.read_text(encoding="utf-8"))
    checks = 0

    with tempfile.TemporaryDirectory(prefix="ae-arch-selftest-") as tmp:
        root = Path(tmp)
        # Create minimal workspace skeleton mirroring src/com/excent/audioenhancer
        shutil.copytree(repo / "src/com/excent/audioenhancer", root / "src/com/excent/audioenhancer")
        (root / "tests").mkdir()
        shutil.copy2(repo / "tests/InvariantFuzzRunner.java", root / "tests/InvariantFuzzRunner.java")

        # 0. Clean baseline passes source scan
        clean_scan = arch_checks.scan_sources(root)
        clean_errs: list[str] = []
        arch_checks.check_sources(root, baseline, clean_scan, clean_errs)
        if clean_errs:
            raise AssertionError(f"Clean mirror unexpectedly failed source checks: {clean_errs}")
        checks += 1

        # 1. Flat-package freeze violation
        rogue_flat = root / "src/com/excent/audioenhancer/RoguePatchHelper.java"
        rogue_flat.write_text("package com.excent.audioenhancer;\nfinal class RoguePatchHelper {}\n", encoding="utf-8")
        errs: list[str] = []
        arch_checks.check_sources(root, baseline, arch_checks.scan_sources(root), errs)
        assert_violation("flat-package-freeze", errs, "FLAT-PACKAGE FREEZE VIOLATION")
        rogue_flat.unlink()
        checks += 1

        # 2. Legacy God-class line inflation violation
        usb_ctrl = root / "src/com/excent/audioenhancer/UsbAudioDeviceController.java"
        orig_usb_text = usb_ctrl.read_text(encoding="utf-8")
        usb_ctrl.write_text(orig_usb_text + "\n// +1 extra patch line\n", encoding="utf-8")
        errs = []
        arch_checks.check_sources(root, baseline, arch_checks.scan_sources(root), errs)
        assert_violation("legacy-line-ratchet", errs, "FILE SIZE LIMIT EXCEEDED")
        usb_ctrl.write_text(orig_usb_text, encoding="utf-8")
        checks += 1

        # 3. Reflection quarantine violation outside host/**
        usb_sub = root / "src/com/excent/audioenhancer/usb"
        usb_sub.mkdir(parents=True, exist_ok=True)
        bad_refl = usb_sub / "LeakyUsbReflection.java"
        bad_refl.write_text(
            "package com.excent.audioenhancer.usb;\n"
            "final class LeakyUsbReflection { Object f() throws Exception { return Class.forName(\"x\"); } }\n",
            encoding="utf-8",
        )
        errs = []
        arch_checks.check_sources(root, baseline, arch_checks.scan_sources(root), errs)
        assert_violation("reflection-quarantine", errs, "REFLECTION QUARANTINE VIOLATION")
        bad_refl.unlink()
        checks += 1

        # 4. Bytecode mutable instance field ceiling (>10 on new class & >ratchet on legacy class)
        classes_dir = root / "classes"
        too_many_fields_cls = classes_dir / "com/excent/audioenhancer/usb/BloatedUsbTracker.class"
        too_many_fields_cls.parent.mkdir(parents=True, exist_ok=True)
        too_many_fields_cls.write_bytes(
            make_synthetic_class("com/excent/audioenhancer/usb/BloatedUsbTracker", mutable_instance_fields=11)
        )
        errs = []
        arch_checks.check_bytecode(root, baseline, arch_checks.scan_bytecode(classes_dir), errs)
        assert_violation("mutable-instance-fields", errs, "STATE COMPLEXITY VIOLATION")
        too_many_fields_cls.unlink()
        checks += 1

        # 5. Bytecode global mutable static field violation
        static_flag_cls = classes_dir / "com/excent/audioenhancer/ui/GlobalBadgeFlag.class"
        static_flag_cls.parent.mkdir(parents=True, exist_ok=True)
        static_flag_cls.write_bytes(
            make_synthetic_class("com/excent/audioenhancer/ui/GlobalBadgeFlag", mutable_static_fields=1)
        )
        errs = []
        arch_checks.check_bytecode(root, baseline, arch_checks.scan_bytecode(classes_dir), errs)
        assert_violation("mutable-static-fields", errs, "GLOBAL MUTABLE STATE VIOLATION")
        static_flag_cls.unlink()
        checks += 1

        # 6. Cross-domain peer subpackage coupling violation (usb -> sing)
        cross_cls = classes_dir / "com/excent/audioenhancer/usb/CrossCoupledUsb.class"
        cross_cls.write_bytes(
            make_synthetic_class(
                "com/excent/audioenhancer/usb/CrossCoupledUsb",
                referenced_internals=["com/excent/audioenhancer/sing/SomeSingEngine"],
            )
        )
        errs = []
        arch_checks.check_bytecode(root, baseline, arch_checks.scan_bytecode(classes_dir), errs)
        assert_violation("cross-domain-coupling", errs, "CROSS-DOMAIN COUPLING VIOLATION")
        cross_cls.unlink()
        checks += 1

        # 7. Upward dependency from subpackage back to legacy God class (usb -> QualityPlugin)
        upward_cls = classes_dir / "com/excent/audioenhancer/usb/UpwardCoupledUsb.class"
        upward_cls.write_bytes(
            make_synthetic_class(
                "com/excent/audioenhancer/usb/UpwardCoupledUsb",
                referenced_internals=["com/excent/audioenhancer/QualityPlugin"],
            )
        )
        errs = []
        arch_checks.check_bytecode(root, baseline, arch_checks.scan_bytecode(classes_dir), errs)
        assert_violation("upward-god-class-coupling", errs, "UPWARD COUPLING VIOLATION")
        upward_cls.unlink()
        checks += 1

        # 8. Impure StateMachine referencing android/os/Handler AND missing InvariantFuzzRunner suite
        impure_sm = classes_dir / "com/excent/audioenhancer/usb/model/BadRouteStateMachine.class"
        impure_sm.parent.mkdir(parents=True, exist_ok=True)
        impure_sm.write_bytes(
            make_synthetic_class(
                "com/excent/audioenhancer/usb/model/BadRouteStateMachine",
                referenced_internals=["android/os/Handler", "android/media/AudioTrack"],
            )
        )
        errs = []
        arch_checks.check_bytecode(root, baseline, arch_checks.scan_bytecode(classes_dir), errs)
        assert_violation("impure-state-machine", errs, "IMPURE STATE MACHINE VIOLATION")
        assert_violation("missing-fuzz-test", errs, "MISSING INVARIANT FUZZ TEST")
        impure_sm.unlink()
        checks += 2

        # 9. Ratchet tampering check (bumping baseline ceiling or adding rogue legacy exemption)
        tampered = json.loads(json.dumps(baseline))
        tampered["legacy_file_max_lines"]["src/com/excent/audioenhancer/UsbAudioDeviceController.java"] += 1
        tampered["legacy_root_files"].append("src/com/excent/audioenhancer/SneakyNewRootFile.java")
        errs = []
        arch_checks.compare_ratchet_baselines(baseline, tampered, errs)
        assert_violation("ratchet-tamper-lines", errs, "RATCHET TAMPERING")
        if len(errs) < 2:
            raise AssertionError(f"Expected both tampering violations to be caught, got: {errs}")
        checks += 1

        # 10. Runtime fuzz-coverage report check (missing or <2,000 sequences must fail even if source mentions name)
        valid_sm = classes_dir / "com/excent/audioenhancer/usb/model/GoodSampleStateMachine.class"
        valid_sm.parent.mkdir(parents=True, exist_ok=True)
        valid_sm.write_bytes(make_synthetic_class("com/excent/audioenhancer/usb/model/GoodSampleStateMachine"))
        fake_suite = root / "tests/FakeFuzzSuite.java"
        fake_suite.write_text("// InvariantFuzzRunner GoodSampleStateMachine\n", encoding="utf-8")
        errs = []
        arch_checks.check_bytecode(
            root,
            baseline,
            arch_checks.scan_bytecode(classes_dir),
            errs,
            fuzz_report={"executed_sequences": {"com/excent/audioenhancer/usb/model/GoodSampleStateMachine": 1999}},
        )
        assert_violation("insufficient-fuzz-count", errs, "INSUFFICIENT INVARIANT FUZZ COVERAGE")
        errs = []
        arch_checks.check_bytecode(
            root,
            baseline,
            arch_checks.scan_bytecode(classes_dir),
            errs,
            fuzz_report={"executed_sequences": {"com/excent/audioenhancer/usb/model/GoodSampleStateMachine": 2000}},
        )
        if errs:
            raise AssertionError(f"Expected >=2000 verified fuzz sequences to pass, got: {errs}")
        valid_sm.unlink()
        fake_suite.unlink()
        checks += 2

    print(f"{checks} architecture gate negative self-test checks passed.")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
