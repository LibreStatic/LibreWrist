package shminterop.shmbridge.phone;

/** Sends the RESPONSE to one request (same sequence number, sender and receiver swapped). */
interface WatchReplier {

    /** RESPONSE with the request's own {@code type}. */
    boolean reply(String body);

    /** RESPONSE with another {@code type}. */
    boolean reply(String type, String body);
}
