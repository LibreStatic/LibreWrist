package shminterop.shmbridge.phone;

import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.function.LongSupplier;

/**
 * Chunked transport for the watch-link broadcasts (docs/shealth-watch-link.md). A broadcast extra
 * travels through one binder transaction (about 1 MB shared per process, and a String is stored as
 * UTF-16), so a big {@code json} extra is split into parts of at most {@link #PART_CHARS}
 * characters, one broadcast per part, and put together again by the receiver.
 *
 * <p>Each part carries the extras of the message plus {@link #EXTRA_ID} (String, random per
 * message), {@link #EXTRA_INDEX} (int, 0-based) and {@link #EXTRA_COUNT} (int). A payload that
 * fits in one part is sent as before, without these extras.</p>
 *
 * <p>Plain Java with no dependencies, so the same logic is unit-tested on the host. The Health+ side
 * and the phone bridge each carry a copy of this file ({@code shminterop.shmbridge.shealth.Chunks}
 * and {@code shminterop.shmbridge.phone.WatchChunks}) because injected code cannot share classes
 * with the bridge; keep the two identical apart from the package and the class name. Nothing here
 * logs or exposes payload values.</p>
 */
public final class WatchChunks {
    public static final String EXTRA_ID = "chunk_id";
    public static final String EXTRA_INDEX = "chunk_index";
    public static final String EXTRA_COUNT = "chunk_count";

    /** Largest part, in characters (200 KB as UTF-16, well under the binder buffer). */
    public static final int PART_CHARS = 100_000;
    /** Upper bound of parts in one message; more is refused. */
    public static final int MAX_PARTS = 1000;
    /** Incomplete sets are dropped after this long. */
    public static final long TTL_MS = 60_000L;
    /** Default cap of buffered characters over all open sets (32 Mi chars). */
    public static final long MAX_BUFFERED_CHARS = 32L * 1024 * 1024;
    /** Default cap of open sets. */
    public static final int MAX_SETS = 16;

    private static final SecureRandom RANDOM = new SecureRandom();

    private WatchChunks() {}

    /** A random id for one message. */
    public static String newId() {
        byte[] b = new byte[12];
        RANDOM.nextBytes(b);
        StringBuilder sb = new StringBuilder(24);
        for (byte x : b) {
            sb.append(Character.forDigit((x >> 4) & 15, 16)).append(Character.forDigit(x & 15, 16));
        }
        return sb.toString();
    }

    /**
     * Splits a payload into parts of at most {@link #PART_CHARS} characters. A payload that fits
     * (including null and empty) comes back as one element, the payload itself, and is sent
     * without chunk extras. Null is treated as the empty string.
     */
    public static List<String> split(String json) {
        List<String> out = new ArrayList<>();
        if (json == null) json = "";
        if (json.length() <= PART_CHARS) {
            out.add(json);
            return out;
        }
        for (int at = 0; at < json.length(); at += PART_CHARS) {
            out.add(json.substring(at, Math.min(json.length(), at + PART_CHARS)));
        }
        return out;
    }

    /** Reassembles parts by id, in any order. Thread-safe. */
    public static final class Joiner {
        private static final class Set {
            final String[] parts;
            final long firstSeen;
            int have;
            long chars;
            Set(int count, long now) {
                parts = new String[count];
                firstSeen = now;
            }
        }

        private final long maxChars;
        private final int maxSets;
        private final long ttlMs;
        private final LongSupplier clock;
        private final Map<String, Set> sets = new HashMap<>();
        private long buffered;

        public Joiner() {
            this(MAX_BUFFERED_CHARS, MAX_SETS, TTL_MS, System::currentTimeMillis);
        }

        public Joiner(long maxChars, int maxSets, long ttlMs, LongSupplier clock) {
            this.maxChars = maxChars;
            this.maxSets = maxSets;
            this.ttlMs = ttlMs;
            this.clock = clock;
        }

        /**
         * Adds one part. Returns the whole payload when this part completes its set, otherwise
         * null (also for a duplicate part, an invalid part, or a set dropped for the caps).
         */
        public synchronized String add(String id, int index, int count, String part) {
            long now = clock.getAsLong();
            expire(now);
            if (id == null || id.isEmpty() || part == null || count < 1 || count > MAX_PARTS
                    || index < 0 || index >= count) {
                return null;
            }
            Set s = sets.get(id);
            if (s != null && s.parts.length != count) {
                drop(id, s);
                return null;
            }
            if (s != null && s.parts[index] != null) return null; // duplicate
            if (s == null) {
                // Make room for a new set: oldest first.
                while (sets.size() >= maxSets) dropOldest();
                s = new Set(count, now);
                sets.put(id, s);
            }
            if (part.length() > maxChars) {
                drop(id, s);
                return null;
            }
            s.parts[index] = part;
            s.have++;
            s.chars += part.length();
            buffered += part.length();
            if (s.have == count) {
                StringBuilder sb = new StringBuilder((int) Math.min(Integer.MAX_VALUE, s.chars));
                for (String p : s.parts) sb.append(p);
                drop(id, s);
                return sb.toString();
            }
            // Over the size cap: shed the oldest other sets, then this one if it alone is too big.
            while (buffered > maxChars && sets.size() > 1) dropOldest(id);
            if (buffered > maxChars) drop(id, s);
            return null;
        }

        /** Drops the incomplete sets older than the time limit. */
        public synchronized void expire() {
            expire(clock.getAsLong());
        }

        /** Number of open (incomplete) sets. */
        public synchronized int openSets() {
            return sets.size();
        }

        /** Characters held in open sets. */
        public synchronized long bufferedChars() {
            return buffered;
        }

        private void expire(long now) {
            for (Iterator<Map.Entry<String, Set>> it = sets.entrySet().iterator(); it.hasNext(); ) {
                Set s = it.next().getValue();
                if (now - s.firstSeen >= ttlMs) {
                    buffered -= s.chars;
                    it.remove();
                }
            }
        }

        private void drop(String id, Set s) {
            if (sets.remove(id) != null) buffered -= s.chars;
        }

        private void dropOldest() {
            dropOldest(null);
        }

        private void dropOldest(String keep) {
            String oldest = null;
            long at = Long.MAX_VALUE;
            for (Map.Entry<String, Set> e : sets.entrySet()) {
                if (e.getKey().equals(keep)) continue;
                if (e.getValue().firstSeen < at) {
                    at = e.getValue().firstSeen;
                    oldest = e.getKey();
                }
            }
            if (oldest != null) drop(oldest, sets.get(oldest));
        }
    }
}
