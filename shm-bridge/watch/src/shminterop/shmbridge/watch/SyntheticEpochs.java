package shminterop.shmbridge.watch;

import shminterop.shmbridge.watch.EpochAggregator.Epoch;

import java.util.ArrayList;
import java.util.List;

/**
 * Deterministic synthetic minute epochs for end-to-end tests of the local health sync
 * (docs/shealth-local-sync.md, debug hook {@code DEBUG_HEALTH_SYNTH}). Pure Java and
 * deterministic: the output depends only on the profile, the start minute and the count.
 *
 * <p>{@code night}: on wrist, accelerometer on, zero steps, activity zero except a few short
 * wake bursts, heart rate 50-60 bpm with slow variation and higher-variance REM-like stretches,
 * so the phone's {@code SleepStager} has a night to stage. {@code day}: on wrist, accelerometer
 * off ({@code a = -1}), steps in walking bursts, heart rate 70-110 bpm.</p>
 */
public final class SyntheticEpochs {

    /** Upper bound on a synthetic run: the outbox retention window (one week). */
    public static final int MAX_MINUTES = 7 * 24 * 60;

    private SyntheticEpochs() {}

    /**
     * @param profile {@code night} or {@code day}
     * @param startMinute unix minute of the first epoch ({@code >= 0})
     * @param minutes number of consecutive minutes, {@code 1..MAX_MINUTES}
     * @return the epochs oldest first
     * @throws IllegalArgumentException for an unknown profile or out-of-range parameters
     */
    public static List<Epoch> generate(String profile, long startMinute, int minutes) {
        if (startMinute < 0) throw new IllegalArgumentException("start must be >= 0");
        if (minutes < 1 || minutes > MAX_MINUTES) {
            throw new IllegalArgumentException("minutes must be 1.." + MAX_MINUTES);
        }
        boolean night;
        if ("night".equals(profile)) night = true;
        else if ("day".equals(profile)) night = false;
        else throw new IllegalArgumentException("unknown profile");
        List<Epoch> out = new ArrayList<>(minutes);
        for (int i = 0; i < minutes; i++) {
            long m = startMinute + i;
            out.add(night ? night(m, i) : day(m, i));
        }
        return out;
    }

    /** Night minute at offset {@code i}: asleep on the wrist, accelerometer on, no steps. */
    private static Epoch night(long m, long i) {
        boolean burst = (i % 97) == 40 || (i % 97) == 41;
        int a = burst ? 300 : 0;
        int h;
        if (i >= 60 && (i % 90) >= 60 && (i % 90) < 85) {
            // REM-like stretch: higher mean and variance, still inside 50-60 bpm.
            h = 570 + (hash(i, 1) % 61) - 30;
        } else {
            // Slow variation, 52-58 bpm, held across each 5-minute staging window.
            h = 550 + wave(i / 5, 36) * 30 / 100;
        }
        if (h < 500) h = 500;
        if (h > 600) h = 600;
        return epoch(m, 0, h, a, 1);
    }

    /** Day minute at offset {@code i}: on the wrist, accelerometer off, steps in 10-min walks. */
    private static Epoch day(long m, long i) {
        long pos = Math.floorMod(i, 60L);
        boolean walk = pos >= 5 && pos < 15;
        int steps = walk ? 60 + hash(i, 2) % 61 : 0;
        int h = 900 + wave(i, 120) * 120 / 100 + (walk ? 80 : 0);
        if (h < 700) h = 700;
        if (h > 1100) h = 1100;
        return epoch(m, steps, h, -1, 1);
    }

    /** Epoch with 3 heart-rate samples around the mean {@code h10} (bpm x 10). */
    private static Epoch epoch(long m, int steps, int h10, int activity, int wear) {
        return new Epoch(m, steps, h10, 3, h10 / 10, (h10 + 9) / 10, activity, wear);
    }

    /** Deterministic triangle wave in [-100, 100] with the given period in minutes. */
    private static int wave(long i, int period) {
        long p = Math.floorMod(i, (long) period);
        long mid = period / 2;
        if (p < mid) return (int) (p * 200 / mid - 100);
        return (int) (100 - (p - mid) * 200 / (period - mid));
    }

    /** Deterministic 31-bit mix of a minute offset and a salt (pure integer, no platform variance). */
    private static int hash(long i, int salt) {
        long x = i * 0x9E3779B97F4A7C15L + salt * 0xBF58476D1CE4E5B9L;
        x ^= x >>> 33;
        x *= 0xFF51AFD7ED558CCDL;
        x ^= x >>> 33;
        x *= 0xC4CEB9FE1A85EC53L;
        x ^= x >>> 33;
        return (int) (x & 0x7FFFFFFFL);
    }
}
