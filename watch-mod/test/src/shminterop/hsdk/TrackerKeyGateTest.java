package shminterop.hsdk;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/** Plain main-based tests of the tracker key hand-over; exits non-zero on failure. */
public final class TrackerKeyGateTest {
    private static int failures;

    static final String KEY = "PPG_ON_DEMAND";

    public static void main(String[] args) throws Exception {
        freeKeyIsTakenAtOnce();
        ownerTakesItsKeyAgain();
        otherKeysDoNotWait();
        nextOwnerWaitsForRelease();
        waitEndsWhenNoLongerWanted();
        releaseByNonOwnerIsIgnored();
        System.out.println(failures == 0 ? "ALL PASSED" : failures + " FAILED");
        System.exit(failures == 0 ? 0 : 1);
    }

    static void check(boolean ok, String what) {
        if (!ok) {
            failures++;
            System.out.println("FAIL: " + what);
        }
    }

    static final TrackerKeyGate.Wanted ALWAYS = new TrackerKeyGate.Wanted() {
        @Override public boolean stillWanted() { return true; }
    };

    static void freeKeyIsTakenAtOnce() throws Exception {
        TrackerKeyGate gate = new TrackerKeyGate();
        Object a = new Object();
        check(gate.acquire(KEY, a, ALWAYS), "a free key is taken");
        check(gate.isHeld(KEY), "the key is held after acquire");
        gate.release(KEY, a);
        check(!gate.isHeld(KEY), "the key is free after release");
    }

    /** A re-arm after a service restart takes the key it already holds without waiting. */
    static void ownerTakesItsKeyAgain() throws Exception {
        TrackerKeyGate gate = new TrackerKeyGate();
        Object a = new Object();
        gate.acquire(KEY, a, ALWAYS);
        check(gate.acquire(KEY, a, ALWAYS), "the owner takes its own key again");
        check(!gate.heldByOther(KEY, a), "the owner is not 'another' owner");
    }

    /** The recording on PPG_CONTINUOUS does not hold up BP on PPG_ON_DEMAND. */
    static void otherKeysDoNotWait() throws Exception {
        TrackerKeyGate gate = new TrackerKeyGate();
        Object recording = new Object();
        Object bp = new Object();
        gate.acquire("PPG_CONTINUOUS", recording, ALWAYS);
        check(gate.acquire(KEY, bp, ALWAYS), "another tracker type is not blocked");
    }

    /**
     * A stopped tracker whose code 2 is still in flight keeps the key; the next tracker of the same
     * type registers only after that tracker undid its registration and gave the key back.
     */
    static void nextOwnerWaitsForRelease() throws Exception {
        final TrackerKeyGate gate = new TrackerKeyGate();
        final Object stale = new Object();
        final Object next = new Object();
        gate.acquire(KEY, stale, ALWAYS);
        check(gate.heldByOther(KEY, next), "the stale tracker holds the key");

        final AtomicBoolean acquired = new AtomicBoolean();
        final CountDownLatch done = new CountDownLatch(1);
        Thread t = new Thread(new Runnable() {
            @Override public void run() {
                try {
                    acquired.set(gate.acquire(KEY, next, ALWAYS));
                } catch (InterruptedException ignored) {
                }
                done.countDown();
            }
        });
        t.start();
        check(!done.await(3 * TrackerKeyGate.RECHECK_MS, TimeUnit.MILLISECONDS),
                "the next tracker waits while the stale one holds the key");
        gate.release(KEY, stale);
        check(done.await(5, TimeUnit.SECONDS), "the next tracker goes on after the release");
        check(acquired.get(), "the next tracker holds the key");
        check(gate.heldByOther(KEY, stale), "the key moved to the next tracker");
        t.join();
    }

    /** A tracker stopped while it waits gives up instead of waiting for ever. */
    static void waitEndsWhenNoLongerWanted() throws Exception {
        final TrackerKeyGate gate = new TrackerKeyGate();
        Object holder = new Object();
        final Object waiter = new Object();
        gate.acquire(KEY, holder, ALWAYS);

        final AtomicBoolean wanted = new AtomicBoolean(true);
        final AtomicInteger result = new AtomicInteger(-1);
        final CountDownLatch done = new CountDownLatch(1);
        Thread t = new Thread(new Runnable() {
            @Override public void run() {
                try {
                    boolean got = gate.acquire(KEY, waiter, new TrackerKeyGate.Wanted() {
                        @Override public boolean stillWanted() { return wanted.get(); }
                    });
                    result.set(got ? 1 : 0);
                } catch (InterruptedException ignored) {
                }
                done.countDown();
            }
        });
        t.start();
        Thread.sleep(TrackerKeyGate.RECHECK_MS);
        wanted.set(false);
        check(done.await(5, TimeUnit.SECONDS), "the wait ends once the key is no longer wanted");
        check(result.get() == 0, "acquire reports that the key was not taken");
        check(gate.heldByOther(KEY, waiter), "the holder keeps the key");
        t.join();
    }

    static void releaseByNonOwnerIsIgnored() throws Exception {
        TrackerKeyGate gate = new TrackerKeyGate();
        Object owner = new Object();
        gate.acquire(KEY, owner, ALWAYS);
        gate.release(KEY, new Object());
        check(gate.heldByOther(KEY, new Object()), "a release by another tracker leaves the key held");
    }
}
