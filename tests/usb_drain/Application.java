package android.app;

public class Application extends android.content.Context {
    public Object getSystemService(String name) { return null; }
    public int checkSelfPermission(String permission) { return -1; }
}
