"""Resolve the exact Maven artifacts used by an AE build, never arbitrary cache variants."""
from pathlib import Path
import hashlib
import json
import zipfile


def sha256_file(path: Path) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as fh:
        for chunk in iter(lambda: fh.read(1024 * 1024), b""):
            digest.update(chunk)
    return digest.hexdigest()


def verified_artifact(cache: Path, coordinate: str, entry: dict) -> Path | None:
    """A duplicate identical artifact is harmless; missing or changed bytes are not."""
    if entry.get("packaging") == "pom-only":
        # Metadata coordinates have no JVM binary to link.
        return None
    group, artifact = coordinate.split("/")
    filename = entry["file"]
    directory = cache / group / artifact / entry["version"]
    matches = sorted(p for p in directory.rglob(filename) if p.is_file())
    if not matches:
        raise RuntimeError(f"Missing pinned dependency {coordinate}:{entry['version']} ({filename})")
    for path in matches:
        if sha256_file(path) != entry["sha256"]:
            raise RuntimeError(f"Pinned dependency hash mismatch: {coordinate}:{entry['version']} ({filename})")
    return matches[0]


def resolve_build_artifacts(root: Path, cache: Path, out: Path):
    pinned = json.loads((root / "build-dependencies.json").read_text(encoding="utf8"))
    lock = json.loads((root / "build-artifacts-lock.json").read_text(encoding="utf8"))
    if lock.get("schemaVersion") != 1:
        raise RuntimeError("Unknown Maven artifact lock version")
    tools = lock["toolchain"]
    expected = {**pinned, **tools}
    entries = lock["artifacts"]
    if set(entries) != set(expected) or any(e["version"] != expected[k] for k, e in entries.items()):
        raise RuntimeError("Build dependencies and artifact SHA-256 lock disagree")
    refs, bundled = [], []
    resolved = {}
    for coord in sorted(expected):
        path = verified_artifact(cache, coord, entries[coord])
        if path is None:
            continue
        resolved[coord] = path
        if coord in tools:
            continue
        if path.suffix == ".jar":
            refs.append(path)
        elif path.suffix == ".aar":
            with zipfile.ZipFile(path) as z:
                if "classes.jar" not in z.namelist():
                    continue
                target = out / (coord.replace("/", "-") + ".jar")
                target.write_bytes(z.read("classes.jar"))
                refs.append(target)
                if coord.startswith("com.microsoft.onnxruntime/"):
                    bundled.append(target)
    compiler = resolved["org.jetbrains.kotlin/kotlin-compiler-embeddable"]
    compose = resolved["org.jetbrains.kotlin/kotlin-compose-compiler-plugin-embeddable"]
    return refs, bundled, compiler, compose
