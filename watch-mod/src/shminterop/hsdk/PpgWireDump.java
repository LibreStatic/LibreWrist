package shminterop.hsdk;

import android.util.Log;

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Opt-in diagnostic dump of the raw decoded value elements of PPG data points (tag
 * {@code PpgWire}): for every position the int, float and long fields, or the class of an unknown
 * element that was skipped. Armed with a budget of data points; it does nothing when the budget is
 * spent, and it never influences the parse result.
 */
public final class PpgWireDump {
    static final String TAG = "PpgWire";

    /** Where lines go; tests replace it. */
    interface Out { void line(String s); }

    static volatile Out out = new Out() {
        @Override public void line(String s) { Log.i(TAG, s); }
    };

    private static final AtomicInteger budget = new AtomicInteger(0);
    private static final AtomicInteger index = new AtomicInteger(0);
    private static final AtomicBoolean batchLogged = new AtomicBoolean(true);

    private PpgWireDump() {}

    /** Dumps the next {@code points} data points (restarts the running index). */
    public static void arm(int points) {
        index.set(0);
        batchLogged.set(false);
        budget.set(Math.max(0, points));
    }

    public static void disarm() {
        budget.set(0);
    }

    /** True while data points are left in the budget. */
    public static boolean isArmed() {
        return budget.get() > 0;
    }

    /** Takes one data point off the budget; true when this point is to be dumped. */
    static boolean take() {
        while (true) {
            int b = budget.get();
            if (b <= 0) return false;
            if (budget.compareAndSet(b, b - 1)) return true;
        }
    }

    /** Logs the point count of the first dumped batch, once per arm. */
    static void batchStart(int n) {
        if (batchLogged.compareAndSet(false, true)) out.line("first dumped batch: n=" + n);
    }

    static void record(long ts, int m, boolean[] ok, int[] ints, float[] floats,
                       long[] longs, String[] skipped) {
        out.line(format(index.getAndIncrement(), ts, m, ok, ints, floats, longs, skipped));
    }

    static String format(int idx, long ts, int m, boolean[] ok, int[] ints, float[] floats,
                         long[] longs, String[] skipped) {
        StringBuilder sb = new StringBuilder("wire #").append(idx)
                .append(" ts=").append(ts).append(" m=").append(m);
        for (int k = 0; k < m; k++) {
            sb.append(" [").append(k).append("] ");
            if (!ok[k]) sb.append("skip:").append(skipped[k]);
            else sb.append("i=").append(ints[k]).append(" f=").append(floats[k])
                    .append(" l=").append(longs[k]);
        }
        return sb.toString();
    }
}
