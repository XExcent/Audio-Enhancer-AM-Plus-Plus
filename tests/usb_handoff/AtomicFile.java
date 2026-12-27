package android.util;

public final class AtomicFile {
    private final java.io.File path;
    public AtomicFile(java.io.File path) { this.path=path; }
    public byte[] readFully() throws java.io.IOException {
        if (!path.isFile()) throw new java.io.FileNotFoundException(path.toString());
        return java.nio.file.Files.readAllBytes(path.toPath());
    }
    public java.io.FileOutputStream startWrite() throws java.io.IOException { return new java.io.FileOutputStream(path); }
    public void finishWrite(java.io.FileOutputStream s) { try { s.close(); } catch(java.io.IOException e) { throw new AssertionError(e); } }
    public void failWrite(java.io.FileOutputStream s) { finishWrite(s); }
}
