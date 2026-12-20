package android.os;

/** Host-test double of the framework Handler (run-tests.sh only, never dexed): runs posts at once. */
public class Handler {
    public Handler(Looper looper) {}

    public boolean post(Runnable r) {
        r.run();
        return true;
    }
}
