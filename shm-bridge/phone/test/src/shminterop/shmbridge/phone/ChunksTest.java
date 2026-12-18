package shminterop.shmbridge.phone;

import static shminterop.shmbridge.common.TestKit.check;
import static shminterop.shmbridge.common.TestKit.eq;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Random;
import java.util.function.Function;
import java.util.function.LongSupplier;

import shminterop.shmbridge.common.TestKit;

/**
 * Host tests of the chunked transport of the watch link: the phone bridge's {@link WatchChunks} and
 * the copy that Health+ carries ({@code shminterop.shmbridge.shealth.Chunks}); both run the same
 * cases, and a check keeps the two sources identical apart from the package and class name.
 */
public final class ChunksTest {

    interface Joined {
        String add(String id, int index, int count, String part);
        void expire();
        int open();
        long buffered();
    }

    /** One implementation under test. */
    static final class Impl {
        final String name;
        final Function<String, List<String>> split;
        final Function<Object[], Joined> joiner; // {maxChars, maxSets, ttl, clock}
        final int partChars;
        final String idExtra, indexExtra, countExtra;

        Impl(String name, Function<String, List<String>> split, Function<Object[], Joined> joiner, int partChars,
                String idExtra, String indexExtra, String countExtra) {
            this.name = name;
            this.split = split;
            this.joiner = joiner;
            this.partChars = partChars;
            this.idExtra = idExtra;
            this.indexExtra = indexExtra;
            this.countExtra = countExtra;
        }
    }

    static Impl phone() {
        return new Impl("WatchChunks", WatchChunks::split, a -> {
            WatchChunks.Joiner j = new WatchChunks.Joiner((Long) a[0], (Integer) a[1], (Long) a[2], (LongSupplier) a[3]);
            return new Joined() {
                public String add(String id, int i, int c, String p) { return j.add(id, i, c, p); }
                public void expire() { j.expire(); }
                public int open() { return j.openSets(); }
                public long buffered() { return j.bufferedChars(); }
            };
        }, WatchChunks.PART_CHARS, WatchChunks.EXTRA_ID, WatchChunks.EXTRA_INDEX, WatchChunks.EXTRA_COUNT);
    }

    static Impl health() {
        return new Impl("Chunks", shminterop.shmbridge.shealth.Chunks::split, a -> {
            shminterop.shmbridge.shealth.Chunks.Joiner j = new shminterop.shmbridge.shealth.Chunks.Joiner(
                    (Long) a[0], (Integer) a[1], (Long) a[2], (LongSupplier) a[3]);
            return new Joined() {
                public String add(String id, int i, int c, String p) { return j.add(id, i, c, p); }
                public void expire() { j.expire(); }
                public int open() { return j.openSets(); }
                public long buffered() { return j.bufferedChars(); }
            };
        }, shminterop.shmbridge.shealth.Chunks.PART_CHARS, shminterop.shmbridge.shealth.Chunks.EXTRA_ID,
                shminterop.shmbridge.shealth.Chunks.EXTRA_INDEX, shminterop.shmbridge.shealth.Chunks.EXTRA_COUNT);
    }

    static String big(int n) {
        Random r = new Random(7);
        StringBuilder sb = new StringBuilder(n);
        for (int i = 0; i < n; i++) sb.append((char) ('a' + r.nextInt(26)));
        // Non-ASCII too: parts split on chars, never lose them.
        sb.setCharAt(n / 2, '\u00e9');
        sb.setCharAt(n - 1, '\u4e2d');
        return sb.toString();
    }

    static Joined joiner(Impl im, long max, int sets, long ttl, LongSupplier clock) {
        return im.joiner.apply(new Object[] {max, sets, ttl, clock});
    }

    static void cases(TestKit k, Impl im) {
        final String n = im.name + ": ";
        final long big = 32L * 1024 * 1024;

        k.run(n + "extras names", () -> {
            eq("chunk_id", im.idExtra, "id");
            eq("chunk_index", im.indexExtra, "index");
            eq("chunk_count", im.countExtra, "count");
            eq(100_000, im.partChars, "part size");
        });

        k.run(n + "small payload is one unchunked part", () -> {
            for (String s : new String[] {"", "{\"a\":1}", big(im.partChars)}) {
                List<String> p = im.split.apply(s);
                eq(1, p.size(), "one part for size " + s.length());
                eq(s, p.get(0), "same payload");
            }
            eq("", im.split.apply(null).get(0), "null is empty");
            eq(2, im.split.apply(big(im.partChars + 1)).size(), "one char over splits");
        });

        k.run(n + "2.8M chars split and join, out of order", () -> {
            String s = big(2_800_000);
            List<String> parts = im.split.apply(s);
            eq(28, parts.size(), "parts");
            for (String p : parts) check(p.length() <= im.partChars, "part size " + p.length());
            List<Integer> order = new ArrayList<>();
            for (int i = 0; i < parts.size(); i++) order.add(i);
            Collections.shuffle(order, new Random(3));
            Joined j = joiner(im, big, 16, 60_000L, () -> 0L);
            String got = null;
            for (int t = 0; t < order.size(); t++) {
                int i = order.get(t);
                String r = j.add("m1", i, parts.size(), parts.get(i));
                if (t < order.size() - 1) check(r == null, "incomplete until the last part");
                else got = r;
            }
            check(s.equals(got), "round trip");
            eq(0, j.open(), "set released");
            eq(0L, j.buffered(), "nothing buffered");
        });

        k.run(n + "in-order and a single part set", () -> {
            Joined j = joiner(im, big, 16, 60_000L, () -> 0L);
            eq("x", j.add("one", 0, 1, "x"), "count 1");
            eq(null, j.add("two", 0, 2, "a"), "first of two");
            eq("ab", j.add("two", 1, 2, "b"), "second of two");
        });

        k.run(n + "duplicate part counts once", () -> {
            Joined j = joiner(im, big, 16, 60_000L, () -> 0L);
            eq(null, j.add("d", 0, 3, "a"), "first");
            eq(null, j.add("d", 0, 3, "a"), "duplicate");
            eq(1L, j.buffered(), "duplicate not buffered");
            eq(null, j.add("d", 2, 3, "c"), "third");
            eq("abc", j.add("d", 1, 3, "b"), "complete exactly once");
            eq(null, j.add("d", 1, 3, "b"), "late duplicate opens a new set, no result");
            eq(null, j.add("d", 1, 3, "b"), "and stays duplicate");
        });

        k.run(n + "missing part expires after 60 s", () -> {
            long[] now = {1000};
            Joined j = joiner(im, big, 16, 60_000L, () -> now[0]);
            eq(null, j.add("m", 0, 2, "aaa"), "part 0");
            eq(1, j.open(), "open");
            now[0] += 59_999;
            j.expire();
            eq(1, j.open(), "not yet");
            now[0] += 1;
            j.expire();
            eq(0, j.open(), "expired");
            eq(0L, j.buffered(), "released");
            eq(null, j.add("m", 1, 2, "bbb"), "the late part alone never completes");
            // expiry also runs when a part of another message arrives
            now[0] += 120_000;
            eq(null, j.add("other", 0, 2, "x"), "other set");
            eq(1, j.open(), "only the new set is open");
        });

        k.run(n + "size cap and set cap", () -> {
            Joined j = joiner(im, 10, 3, 60_000L, () -> 0L);
            eq(null, j.add("a", 0, 2, "12345"), "a");
            eq(null, j.add("b", 0, 2, "12345"), "b");
            check(j.buffered() <= 10, "within cap: " + j.buffered());
            eq(null, j.add("c", 0, 2, "12345"), "c pushes the oldest out");
            check(j.buffered() <= 10, "still within cap: " + j.buffered());
            eq(null, j.add("big", 0, 2, "12345678901"), "one part over the cap is dropped");
            check(j.buffered() <= 10, "cap kept: " + j.buffered());
            Joined s = joiner(im, big, 2, 60_000L, () -> 0L);
            s.add("a", 0, 2, "x");
            s.add("b", 0, 2, "x");
            s.add("c", 0, 2, "x");
            eq(2, s.open(), "open sets capped");
            eq(null, s.add("a", 1, 2, "y"), "the oldest set was dropped");
        });

        k.run(n + "invalid parts are ignored", () -> {
            Joined j = joiner(im, big, 16, 60_000L, () -> 0L);
            eq(null, j.add(null, 0, 2, "a"), "no id");
            eq(null, j.add("", 0, 2, "a"), "empty id");
            eq(null, j.add("i", 0, 2, null), "no part");
            eq(null, j.add("i", -1, 2, "a"), "negative index");
            eq(null, j.add("i", 2, 2, "a"), "index out of range");
            eq(null, j.add("i", 0, 0, "a"), "count 0");
            eq(null, j.add("i", 0, 1_000_000, "a"), "count too big");
            eq(0, j.open(), "nothing opened");
            eq(null, j.add("i", 0, 2, "a"), "ok part");
            eq(null, j.add("i", 1, 3, "b"), "count changed drops the set");
            eq(0, j.open(), "dropped");
        });
    }

    static String norm(String s) {
        return s.replace("shminterop.shmbridge.shealth", "PKG").replace("shminterop.shmbridge.phone", "PKG")
                .replace("WatchChunks", "CLS").replace("Chunks", "CLS");
    }

    public static void main(String[] args) throws Exception {
        TestKit k = new TestKit("ChunksTest");
        cases(k, phone());
        cases(k, health());

        k.run("random ids differ", () -> {
            eq(24, WatchChunks.newId().length(), "length");
            check(!WatchChunks.newId().equals(WatchChunks.newId()), "differ");
            check(!shminterop.shmbridge.shealth.Chunks.newId().equals(shminterop.shmbridge.shealth.Chunks.newId()), "differ");
        });

        k.run("the two copies are the same code", () -> {
            Path a = Paths.get("../src/shminterop/shmbridge/phone/WatchChunks.java");
            Path b = Paths.get("../../shealth-link/src/shminterop/shmbridge/shealth/Chunks.java");
            check(Files.exists(a) && Files.exists(b), "sources found from the test directory");
            String sa = norm(new String(Files.readAllBytes(a), StandardCharsets.UTF_8));
            String sb = norm(new String(Files.readAllBytes(b), StandardCharsets.UTF_8));
            check(sa.equals(sb), "WatchChunks and Chunks differ beyond package and class name");
        });

        System.exit(k.finish());
    }
}
