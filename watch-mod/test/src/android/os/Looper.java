package android.os;

/** Host-test double of the framework Looper (run-tests.sh only, never dexed). */
public class Looper {
    private static final Looper MAIN = new Looper();

    public static Looper getMainLooper() {
        return MAIN;
    }
}
