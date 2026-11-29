package shminterop.hsdk;

import java.util.HashMap;
import java.util.Map;

/**
 * Hands the service's listener key to one tracker of this process at a time.
 *
 * The Health Tracking Service keeps one listener per appId and tracker type: a code 2 replaces the
 * entry of that key and a code 3 removes it, whichever tracker object sent it (protocol §4). Every
 * tracker of this process shares the appId, so the tracker type is the key. A tracker takes the key
 * before its code 1 and gives it back only after its own code 3, or once it knows it registered
 * nothing. A tracker stopped while its code 2 is still in flight therefore keeps the key until that
 * call returns and it has undone it, and the next tracker of the same type (blood pressure taking
 * the sensor from the apnea recording) registers only afterwards.
 *
 * Pure Java (no Android types), so the host tests cover it.
 */
final class TrackerKeyGate {
    /** Whether the tracker still wants the key; checked while it waits, so a stop ends the wait. */
    interface Wanted {
        boolean stillWanted();
    }

    /** The gate shared by every tracker of this process. */
    static final TrackerKeyGate SHARED = new TrackerKeyGate();

    /** How often a waiting tracker re-checks {@link Wanted#stillWanted()}. */
    static final long RECHECK_MS = 200L;

    private final Map<String, Object> owners = new HashMap<String, Object>();

    /**
     * Takes {@code key} for {@code owner}, waiting while another owner holds it. Returns true once
     * {@code owner} holds the key (at once if it already did), false when {@code wanted} says the
     * key is no longer needed. Never call it with a lock held that the current owner may need to
     * finish its cleanup.
     */
    boolean acquire(String key, Object owner, Wanted wanted) throws InterruptedException {
        synchronized (owners) {
            while (true) {
                Object current = owners.get(key);
                if (current == null || current == owner) {
                    owners.put(key, owner);
                    return true;
                }
                if (!wanted.stillWanted()) return false;
                owners.wait(RECHECK_MS);
            }
        }
    }

    /** Gives {@code key} back if {@code owner} holds it; a waiting tracker then takes it. */
    void release(String key, Object owner) {
        synchronized (owners) {
            if (owners.get(key) == owner) {
                owners.remove(key);
                owners.notifyAll();
            }
        }
    }

    /** True when some owner holds {@code key}. */
    boolean isHeld(String key) {
        synchronized (owners) {
            return owners.containsKey(key);
        }
    }

    /** True when another owner than {@code owner} holds {@code key}. */
    boolean heldByOther(String key, Object owner) {
        synchronized (owners) {
            Object current = owners.get(key);
            return current != null && current != owner;
        }
    }
}
