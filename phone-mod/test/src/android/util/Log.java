package android.util;

/** Minimal host test double for android.util.Log. */
public final class Log {
    public static final java.util.List<String> LINES = new java.util.concurrent.CopyOnWriteArrayList<>();
    private Log() {}
    public static int i(String tag, String msg) { LINES.add(msg); return 0; }
    public static int w(String tag, String msg) { LINES.add(msg); return 0; }
}
