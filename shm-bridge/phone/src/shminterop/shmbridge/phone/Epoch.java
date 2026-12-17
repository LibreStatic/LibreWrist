package shminterop.shmbridge.phone;

/**
 * One minute epoch from the watch (docs/shealth-local-sync.md, "Watch: collection"). Pure Java.
 * {@code m} unix minute, {@code s} steps, {@code h} mean heart rate x 10 (0 = none), {@code hn}/
 * {@code hl}/{@code hh} sample count/min/max bpm, {@code a} activity count (-1 = accelerometer
 * off), {@code w} 1 on wrist, 0 off wrist, -1 unknown.
 */
final class Epoch {
    final long m;
    final int s, h, hn, hl, hh, a, w;

    Epoch(long m, int s, int h, int hn, int hl, int hh, int a, int w) {
        this.m = m; this.s = s; this.h = h; this.hn = hn; this.hl = hl; this.hh = hh; this.a = a; this.w = w;
    }

    @Override public boolean equals(Object o) {
        if (!(o instanceof Epoch)) return false;
        Epoch e = (Epoch) o;
        return m == e.m && s == e.s && h == e.h && hn == e.hn && hl == e.hl && hh == e.hh
                && a == e.a && w == e.w;
    }

    @Override public int hashCode() {
        return java.util.Objects.hash(m, s, h, hn, hl, hh, a, w);
    }

    @Override public String toString() {
        return "Epoch[m=" + m + " s=" + s + " h=" + h + " hn=" + hn + " hl=" + hl + " hh=" + hh
                + " a=" + a + " w=" + w + "]";
    }
}
