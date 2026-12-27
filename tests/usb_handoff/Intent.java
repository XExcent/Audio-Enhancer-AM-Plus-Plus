package android.content;
/** Minimal real receiver-event values, not Android runtime behavior. */
public class Intent {
    private final String action;
    private final java.util.Map<String,Object> extras = new java.util.HashMap<>();
    public Intent(String action) { this.action=action; }
    public String getAction() { return action; }
    public Intent setPackage(String name) { return this; }
    public Intent putExtra(String key,int value) { extras.put(key,value); return this; }
    public int getIntExtra(String key,int fallback) {
        Object value=extras.get(key); return value instanceof Integer ? (Integer)value : fallback;
    }
    @SuppressWarnings("unchecked")
    public <T extends android.os.Parcelable> T getParcelableExtra(String key) { return (T)extras.get(key); }
}
