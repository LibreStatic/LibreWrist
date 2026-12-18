package shminterop.shmbridge.phone;

/**
 * Handles the wearable messages Health+ sends to one receiver (feature) of the emulated watch.
 * Register it with {@link WatchDispatcher#register}; see {@code ShealthWatch#registerHandlers}.
 */
interface WatchMessageHandler {

    /**
     * @return true when the message was handled (reply sent or deliberately none); false to let
     *         the next handler, and finally the default drop, see it. Must not block for long: it
     *         runs on the link worker thread.
     */
    boolean handle(WatchEnvelope request, WatchReplier replier);
}
