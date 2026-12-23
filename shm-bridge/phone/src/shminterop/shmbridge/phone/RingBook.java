package shminterop.shmbridge.phone;

import java.util.HashMap;
import java.util.Map;

/**
 * The Clock alarms ringing now, by notification id, free of Android (tested on the host JVM). The
 * Clock app reuses an id for its next ring, so each ring has a name: the post time it was first seen
 * with. The watch names it in a Snooze or Dismiss.
 *
 * <p>Only the notification events ({@link #posted}, {@link #removed}) tell an update of a ring from
 * the next ring. The active notifications, read by a sync or before an action, can be ahead of the
 * events still queued, so they never change a known ring.</p>
 */
final class RingBook {

    /** What to do with an alarm action, or its next step. */
    enum Check { RUN, OVER, WAIT }

    private static final class Ring {
        final long name;
        /** The last post handled for it. */
        long posted;

        Ring(long name, long posted) {
            this.name = name;
            this.posted = posted;
        }
    }

    private final Map<String, Ring> rings = new HashMap<>();
    /** The rings of the previous process ({@link #restore}), until they are seen again. */
    private final Map<String, Ring> before = new HashMap<>();

    synchronized boolean rings(String id) { return rings.containsKey(id); }

    /** The name of the ring {@code id} is on, 0 if it does not ring. */
    synchronized long name(String id) {
        Ring r = rings.get(id);
        return r == null ? 0 : r.name;
    }

    /** A post event of a ringing alarm; true when it is a new ring, not an update of the live one. */
    synchronized boolean posted(String id, long at) {
        Ring r = rings.get(id);
        if (r == null) {
            seen(id, at);
            return true;
        }
        r.posted = at;
        return false;
    }

    /**
     * {@code id} is among the active notifications as a ringing alarm, last posted {@code at}. A ring
     * of the previous process with that same post is the same one and keeps its name.
     */
    synchronized void seen(String id, long at) {
        if (rings.containsKey(id)) return;
        Ring b = before.remove(id);
        rings.put(id, b != null && b.posted == at ? b : new Ring(at, at));
    }

    /** {@link #seen}, only for a ring of the previous process that is still the same. */
    synchronized void seenAgain(String id, long at) {
        Ring b = before.get(id);
        if (b != null && b.posted == at) seen(id, at);
    }

    /** {@code id} no longer rings; true when it did. */
    synchronized boolean removed(String id) {
        before.remove(id);
        return rings.remove(id) != null;
    }

    /**
     * Checks an action on the ring {@code named} (0: an older watch bridge names none) of {@code id}
     * against the ring known under that id and the last post of the notification active now. WAIT: the
     * notification is ahead of the events, so it may already be the next ring.
     */
    synchronized Check check(String id, long named, long activePosted) {
        Ring r = rings.get(id);
        if (r == null || named != 0 && named != r.name) return Check.OVER;
        return activePosted == r.posted ? Check.RUN : Check.WAIT;
    }

    /** No event explained the active notification: whether it is the known ring is unknown, so it gets its own name. */
    synchronized void renamed(String id, long at) {
        rings.put(id, new Ring(at, at));
    }

    /** For {@link #restore}: {@code id:name:posted}, comma separated. */
    synchronized String save() {
        StringBuilder b = new StringBuilder();
        for (Map.Entry<String, Ring> e : rings.entrySet()) {
            if (b.length() > 0) b.append(',');
            b.append(e.getKey()).append(':').append(e.getValue().name).append(':').append(e.getValue().posted);
        }
        return b.toString();
    }

    /** Reads what the previous process saved. An entry that cannot be read is dropped. */
    synchronized void restore(String saved) {
        if (saved == null) return;
        for (String e : saved.split(",")) {
            String[] f = e.split(":");
            if (f.length != 3) continue;
            try {
                before.put(f[0], new Ring(Long.parseLong(f[1]), Long.parseLong(f[2])));
            } catch (NumberFormatException ignored) {}
        }
    }
}
