package shminterop.ecg;

import com.samsung.android.hardware.sensormanager.SemEcgSensorEvent;
import com.samsung.android.hardware.sensormanager.SemSensorEvent;
import com.samsung.android.hardware.sensormanager.SemSensorListener;
import shminterop.hsdk.EcgBatch;
import shminterop.hsdk.EcgSample;
import shminterop.hsdk.EcgTracker;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Host tests of the lead flag EcgAdapter puts into the raw events, and of batches that arrive after
 * their measurement ended. The keepalive is stopped in each test, so only the batches make events.
 */
public final class EcgAdapterTest {
    private static int failures;

    private static final class Sink implements SemSensorListener {
        final List<Integer> leads = new ArrayList<Integer>();

        @Override public void onEventChanged(SemSensorEvent event) {
            leads.add((((SemEcgSensorEvent) event).getRawValueList()[14] >> 16) & 0xff);
        }

        @Override public void onStatusChanged(int status, String s) {}

        /** Whether [count] events arrived and all carry [lead]. */
        boolean all(int count, int lead) {
            for (int l : leads) if (l != lead) return false;
            return leads.size() == count;
        }
    }

    private static void check(boolean ok, String what) {
        System.out.println((ok ? "PASS " : "FAIL ") + what);
        if (!ok) failures++;
    }

    /** Stops the keepalive and waits for a run that already started, which could still add an event. */
    private static void endKeepalive() throws InterruptedException {
        ScheduledExecutorService keepalive = EcgAdapter.keepalive;
        EcgAdapter.stopKeepalive();
        if (!keepalive.awaitTermination(5, TimeUnit.SECONDS)) throw new IllegalStateException("keepalive still runs");
    }

    private static EcgAdapter.Conn start(Sink sink) throws InterruptedException {
        EcgAdapter.start(sink, EcgAdapter.TYPE_ECG);
        endKeepalive();
        synchronized (EcgAdapter.DELIVERY_LOCK) { sink.leads.clear(); }
        return new EcgAdapter.Conn(EcgAdapter.session.get());
    }

    private static EcgBatch batch(int leadOff) {
        EcgSample[] samples = new EcgSample[EcgAdapter.BATCH];
        for (int i = 0; i < samples.length; i++) samples[i] = new EcgSample(1L, -140f);
        return new EcgBatch(samples, leadOff, 1, 745f, -745f);
    }

    /** The lead of the events that 60 batches with [leadOff] make; SHM accepts contact after 50. */
    private static Sink feed(int leadOff) throws InterruptedException {
        Sink sink = new Sink();
        EcgAdapter.Conn conn = start(sink);
        for (int i = 0; i < 60; i++) conn.onBatch(batch(leadOff));
        return sink;
    }

    public static void main(String[] args) throws InterruptedException {
        check(feed(0).all(60, 0), "flag 0 is contact");
        check(feed(5).all(60, 5), "flag 5 is no contact");
        check(feed(EcgBatch.ABSENT).all(60, 5), "an absent flag does not start a measurement");
        check(feed(1).all(60, 5), "an unknown flag does not start a measurement");

        Sink first = new Sink();
        EcgAdapter.Conn old = start(first);
        Sink second = new Sink();
        EcgAdapter.Conn current = start(second);
        old.onBatch(batch(0));
        check(first.leads.isEmpty() && second.leads.isEmpty(), "a late batch does not reach a new measurement");
        check(!EcgAdapter.everReal.get(), "a late batch does not end the keepalive of a new measurement");
        current.onBatch(batch(0));
        check(second.all(1, 0), "the new measurement gets its own batches");

        // A batch can also arrive while start() stops the earlier tracker, before the new one exists.
        EcgTracker stopping = new EcgTracker(null, current);
        stopping.duringStop = () -> current.onBatch(batch(0));
        EcgAdapter.tracker = stopping;
        Sink third = new Sink();
        EcgAdapter.start(third, EcgAdapter.TYPE_ECG);
        endKeepalive();
        synchronized (EcgAdapter.DELIVERY_LOCK) {
            check(!third.leads.contains(0), "a batch during the stop of the earlier tracker is dropped");
        }

        second.leads.clear();
        EcgAdapter.Conn last = start(second);
        last.onBatch(batch(0));
        EcgAdapter.stop(second, EcgAdapter.TYPE_ECG);
        last.onBatch(batch(0));
        check(second.leads.size() == 1, "a stopped measurement gets no batches");

        System.out.println(failures == 0 ? "ALL PASSED" : failures + " FAILED");
        System.exit(failures == 0 ? 0 : 1);
    }
}
