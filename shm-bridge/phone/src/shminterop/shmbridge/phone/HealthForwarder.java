package shminterop.shmbridge.phone;

import java.util.Collection;
import java.util.List;
import java.util.function.Consumer;

/** Hands derived records to the consumer (Health+). Implementations answer asynchronously. */
interface HealthForwarder {

    /**
     * Forwards {@code records}; calls {@code accepted} (on the hub thread) with the keys the
     * consumer stored, possibly several times (once per chunk), never for keys it did not accept.
     * No call at all = nothing accepted (retry on the next run).
     */
    void forward(List<HealthRecord> records, Consumer<Collection<String>> accepted);
}
