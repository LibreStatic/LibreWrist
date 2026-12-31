package shminterop.ecg;

import shminterop.hsdk.EcgBatch;

/**
 * Debounces the per-batch lead-off flag before it reaches the SHM lead state machine.
 *
 * Once SHM has accepted contact (50 consecutive lead=0 events, LEAD_ON_CHECKED), a single
 * lead=5 event cancels the measurement (LEAD_OFF). The HTS lead flag sometimes reports one
 * isolated "no contact" batch right after the finger settles on the key, which aborted
 * otherwise good measurements. A 0 -> 5 transition is therefore forwarded only after
 * {@link #OFF_BATCHES} consecutive lead=5 batches (about 80 ms at 10 samples per batch,
 * 500 Hz); a real finger lift still cancels. 5 -> 0 is forwarded at once, so the contact check
 * itself is unchanged.
 *
 * Only a flag of 0 is contact, as in the stock app, which cancels on any other value. A batch
 * without the flag says nothing about the finger, so it keeps the forwarded state: counting it as
 * contact would start a measurement with no finger on the key.
 *
 * Pure Java (no Android types) so it can be tested on the host. Not thread-safe: the adapter
 * calls it under its delivery lock.
 */
final class LeadDebouncer {

    static final int CONTACT = 0;
    static final int NO_CONTACT = 5;
    static final int OFF_BATCHES = 4;
    /** At most this many raw flag changes are logged per measurement, in case the flag flaps. */
    static final int RAW_LOG_LIMIT = 40;

    /** Receives one line per lead transition (forwarded or ignored), never one per batch. */
    interface Log {
        void log(String s);
    }

    private final Log log;
    private int forwarded = NO_CONTACT;
    private int offRun = 0;
    private int lastRaw = Integer.MIN_VALUE;
    private int rawLogs = 0;

    LeadDebouncer(Log log) {
        this.log = log;
    }

    /** Back to the start state (no contact), e.g. when a new measurement starts. */
    void reset() {
        forwarded = NO_CONTACT;
        offRun = 0;
        lastRaw = Integer.MIN_VALUE;
        rawLogs = 0;
    }

    /**
     * Takes the lead flag of one batch as the service sent it ({@link EcgBatch#ABSENT} when it sent
     * none) and returns the lead to forward. Changes of the raw flag are logged, because the
     * forwarded lead alone does not tell which value the service sent.
     */
    int nextRaw(int leadOff) {
        if (leadOff != lastRaw) {
            lastRaw = leadOff;
            if (rawLogs < RAW_LOG_LIMIT) {
                rawLogs++;
                log.log("lead raw: " + (leadOff == EcgBatch.ABSENT ? "absent" : String.valueOf(leadOff)));
            }
        }
        if (leadOff == EcgBatch.ABSENT) return forwarded;
        return next(leadOff == CONTACT ? CONTACT : NO_CONTACT);
    }

    /** Takes the normalized lead of one batch (0 or 5) and returns the lead to forward. */
    int next(int lead) {
        if (lead == NO_CONTACT) {
            if (forwarded == NO_CONTACT) return NO_CONTACT;
            offRun++;
            if (offRun < OFF_BATCHES) return CONTACT;
            forwarded = NO_CONTACT;
            log.log("lead: no contact (" + offRun + " batches)");
            offRun = 0;
            return NO_CONTACT;
        }
        if (offRun > 0) {
            log.log("lead: ignored a " + offRun + "-batch no-contact blip");
            offRun = 0;
        }
        if (forwarded != CONTACT) {
            forwarded = CONTACT;
            log.log("lead: contact");
        }
        return CONTACT;
    }
}
