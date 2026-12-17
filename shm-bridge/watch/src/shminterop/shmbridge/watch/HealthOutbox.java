package shminterop.shmbridge.watch;

import shminterop.shmbridge.watch.EpochAggregator.Epoch;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Pure Java directory-backed outbox of epoch batches (docs/shealth-local-sync.md, "Protocol").
 * Each batch is a file {@code <seq>.json} holding exactly the {@code health/epochs} frame body
 * {@code {"v":1,"seq":N,"e":[[m,s,h,hn,hl,hh,a,w],...]}}. The next sequence number is persisted in
 * the file {@code next-seq} of the same directory. Thread-safe. Also tracks which batches are in
 * flight (sent, not acked) in memory, capped by the caller's limit.
 */
public final class HealthOutbox {

    public static final int MAX_EPOCHS = 240;
    public static final int IN_FLIGHT_LIMIT = 8;
    public static final long RETENTION_MS = 7L * 24 * 60 * 60 * 1000;

    /** A stored batch: sequence number, wire body and its newest minute (used for retention). */
    public static final class Batch {
        public final long seq;
        public final String body;
        public final long maxMinute;
        public final int count;

        Batch(long seq, String body, long maxMinute, int count) {
            this.seq = seq; this.body = body; this.maxMinute = maxMinute; this.count = count;
        }
    }

    private final File dir;
    private final File seqFile;
    private final Set<Long> inFlight = new HashSet<>();

    public HealthOutbox(File dir) {
        this.dir = dir;
        this.seqFile = new File(dir, "next-seq");
        dir.mkdirs();
    }

    /** Writes the epochs as one or more batches (at most {@value #MAX_EPOCHS} each). Returns the batches created. */
    public synchronized List<Batch> append(List<Epoch> epochs) throws IOException {
        List<Batch> made = new ArrayList<>();
        if (epochs == null || epochs.isEmpty()) return made;
        dir.mkdirs();
        for (int i = 0; i < epochs.size(); i += MAX_EPOCHS) {
            List<Epoch> part = epochs.subList(i, Math.min(epochs.size(), i + MAX_EPOCHS));
            long seq = takeSeq();
            String body = encode(seq, part);
            writeAtomic(new File(dir, seq + ".json"), body);
            made.add(new Batch(seq, body, maxMinute(part), part.size()));
        }
        return made;
    }

    /** Stored batches, oldest (lowest seq) first. Unreadable files are skipped. */
    public synchronized List<Batch> pending() {
        List<Batch> out = new ArrayList<>();
        File[] files = dir.listFiles();
        if (files == null) return out;
        for (File f : files) {
            long seq = seqOf(f);
            if (seq < 0) continue;
            try {
                String body = new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8);
                List<Epoch> e = decode(body);
                out.add(new Batch(seq, body, maxMinute(e), e.size()));
            } catch (IOException | RuntimeException ex) {
                // corrupt batch: ignored here, removed by prune()
            }
        }
        Collections.sort(out, (a, b) -> Long.compare(a.seq, b.seq));
        return out;
    }

    /** Deletes batch {@code seq} and every older one (duplicate or unknown acks are harmless). */
    public synchronized void ack(long seq) {
        File[] files = dir.listFiles();
        if (files != null) {
            for (File f : files) {
                long s = seqOf(f);
                if (s >= 0 && s <= seq) f.delete();
            }
        }
        inFlight.removeIf(s -> s <= seq);
    }

    /** Deletes batches whose newest minute is older than 7 days (and unreadable files). Returns how many. */
    public synchronized int prune(long nowMs) {
        long limitMinute = Math.floorDiv(nowMs - RETENTION_MS, EpochAggregator.MINUTE_MS);
        int n = 0;
        File[] files = dir.listFiles();
        if (files == null) return 0;
        for (File f : files) {
            long seq = seqOf(f);
            if (seq < 0) continue;
            boolean drop;
            try {
                List<Epoch> e = decode(new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8));
                drop = maxMinute(e) < limitMinute;
            } catch (IOException | RuntimeException ex) {
                drop = true;
            }
            if (drop && f.delete()) {
                inFlight.remove(seq);
                n++;
            }
        }
        return n;
    }

    /**
     * Batches to send now: oldest first, not already in flight, at most {@code limit - inFlight} of
     * them. They are marked in flight; {@link #ack} or {@link #resetInFlight} clears the mark.
     */
    public synchronized List<Batch> nextToSend(int limit) {
        List<Batch> out = new ArrayList<>();
        int room = limit - inFlight.size();
        if (room <= 0) return out;
        for (Batch b : pending()) {
            if (inFlight.contains(b.seq)) continue;
            out.add(b);
            inFlight.add(b.seq);
            if (--room == 0) break;
        }
        return out;
    }

    /** The link dropped: nothing is in flight any more. */
    public synchronized void resetInFlight() { inFlight.clear(); }

    public synchronized int inFlightCount() { return inFlight.size(); }

    // ------------------------------------------------------------------ wire format

    public static String encode(long seq, List<Epoch> epochs) {
        StringBuilder sb = new StringBuilder(32 + epochs.size() * 40);
        sb.append("{\"v\":1,\"seq\":").append(seq).append(",\"e\":[");
        for (int i = 0; i < epochs.size(); i++) {
            Epoch e = epochs.get(i);
            if (i > 0) sb.append(',');
            sb.append('[').append(e.m).append(',').append(e.s).append(',').append(e.h).append(',')
                    .append(e.hn).append(',').append(e.hl).append(',').append(e.hh).append(',')
                    .append(e.a).append(',').append(e.w).append(']');
        }
        return sb.append("]}").toString();
    }

    /** Parses a batch body; throws IllegalArgumentException when it is not this exact shape. */
    public static List<Epoch> decode(String body) {
        int e = body.indexOf("\"e\":[");
        if (e < 0) throw new IllegalArgumentException("no epochs");
        List<Epoch> out = new ArrayList<>();
        long[] row = new long[8];
        int n = 0;
        int i = e + 5;
        int depth = 0;
        while (i < body.length()) {
            char c = body.charAt(i);
            if (c == '[') {
                if (depth != 0) throw new IllegalArgumentException("nesting");
                depth = 1;
                n = 0;
                i++;
            } else if (c == ']') {
                if (depth == 0) break; // end of the "e" array
                if (n != 8) throw new IllegalArgumentException("row of " + n);
                out.add(new Epoch(row[0], (int) row[1], (int) row[2], (int) row[3], (int) row[4],
                        (int) row[5], (int) row[6], (int) row[7]));
                depth = 0;
                i++;
            } else if (c == '-' || (c >= '0' && c <= '9')) {
                if (depth == 0 || n >= 8) throw new IllegalArgumentException("stray number");
                int j = i + 1;
                while (j < body.length() && body.charAt(j) >= '0' && body.charAt(j) <= '9') j++;
                row[n++] = Long.parseLong(body.substring(i, j));
                i = j;
            } else if (c == ',') {
                i++;
            } else {
                throw new IllegalArgumentException("unexpected '" + c + "'");
            }
        }
        return out;
    }

    // ------------------------------------------------------------------ internals

    private static long maxMinute(List<Epoch> es) {
        long m = Long.MIN_VALUE;
        for (Epoch e : es) if (e.m > m) m = e.m;
        return m;
    }

    private static long seqOf(File f) {
        String n = f.getName();
        if (!n.endsWith(".json")) return -1;
        try { return Long.parseLong(n.substring(0, n.length() - 5)); } catch (NumberFormatException e) { return -1; }
    }

    private long takeSeq() throws IOException {
        long next = 1;
        if (seqFile.exists()) {
            try {
                next = Long.parseLong(new String(Files.readAllBytes(seqFile.toPath()), StandardCharsets.UTF_8).trim());
            } catch (NumberFormatException e) {
                // fall back below
            }
        }
        // Never reuse a number still on disk, even if the counter file was lost.
        File[] files = dir.listFiles();
        if (files != null) for (File f : files) next = Math.max(next, seqOf(f) + 1);
        writeAtomic(seqFile, Long.toString(next + 1));
        return next;
    }

    private void writeAtomic(File target, String content) throws IOException {
        File tmp = new File(dir, target.getName() + ".tmp");
        Files.write(tmp.toPath(), content.getBytes(StandardCharsets.UTF_8));
        Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING);
    }
}
