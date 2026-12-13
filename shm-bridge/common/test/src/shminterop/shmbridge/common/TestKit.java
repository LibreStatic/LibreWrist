package shminterop.shmbridge.common;

/** Minimal test runner for the bridges' host tests (no JUnit): PASS/FAIL per test and a summary. */
public final class TestKit {

    public static final boolean VERBOSE = System.getenv("MUX_TEST_VERBOSE") != null;

    public interface T { void run() throws Exception; }

    private final String suite;
    private int pass, fail;

    public TestKit(String suite) { this.suite = suite; }

    public void run(String name, T t) {
        long t0 = System.currentTimeMillis();
        try {
            t.run();
            pass++;
            System.out.println("PASS " + name + " (" + (System.currentTimeMillis() - t0) + " ms)");
        } catch (Throwable e) {
            fail++;
            System.out.println("FAIL " + name + ": " + e);
            if (VERBOSE) e.printStackTrace(System.out);
        }
    }

    /** Prints the summary; returns the process exit code. */
    public int finish() {
        System.out.println();
        System.out.println(suite + ": " + pass + " PASS, " + fail + " FAIL");
        return fail == 0 ? 0 : 1;
    }

    public static void check(boolean cond, String what) {
        if (!cond) throw new AssertionError(what);
    }

    public static void eq(Object want, Object got, String what) {
        if (want == null ? got != null : !want.equals(got)) {
            throw new AssertionError(what + ": want <" + want + "> got <" + got + ">");
        }
    }

    public interface Thrower { void run() throws Exception; }

    /** The block must throw {@code type}; returns the exception. */
    public static <E extends Throwable> E expect(Class<E> type, Thrower t, String what) {
        try {
            t.run();
        } catch (Throwable e) {
            if (type.isInstance(e)) return type.cast(e);
            throw new AssertionError(what + ": expected " + type.getSimpleName() + ", got " + e);
        }
        throw new AssertionError(what + ": expected " + type.getSimpleName() + ", nothing thrown");
    }
}
