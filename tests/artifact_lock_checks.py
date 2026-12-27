"""Deterministic tests of the dependency lock, including duplicate/missing or altered cache files."""
from pathlib import Path
import hashlib
import sys
import tempfile
sys.path.insert(0,str(Path(__file__).resolve().parents[1]))
from build_artifacts import verified_artifact

with tempfile.TemporaryDirectory(prefix="ae-lock-check-") as tmp:
    base=Path(tmp); coord="org.example/artifact"; entry={
        "version":"1","file":"artifact-1.jar","sha256":hashlib.sha256(b"official-fixture").hexdigest()
    }
    folder=base/"org.example"/"artifact"/"1"
    def put(name,data):
        p=folder/name/entry["file"];p.parent.mkdir(parents=True,exist_ok=True)
        p.write_bytes(data);return p
    def rejects():
        try:verified_artifact(base,coord,entry)
        except RuntimeError:return
        raise AssertionError("Invalid artifact cache accepted")
    rejects()
    p=put("a",b"official-fixture")
    assert verified_artifact(base,coord,entry)==p
    q=put("b",b"official-fixture")
    assert verified_artifact(base,coord,entry)==p
    q.write_bytes(b"changed-fixture");rejects()
    q.unlink();p.write_bytes(b"changed-fixture");rejects()
    p.unlink()
    assert verified_artifact(base,"org.example/metadata",{"version":"1","packaging":"pom-only"}) is None
print("6 pinned artifact lock checks passed")
