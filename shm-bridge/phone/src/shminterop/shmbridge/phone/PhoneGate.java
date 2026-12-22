package shminterop.shmbridge.phone;

import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import shminterop.shmbridge.common.Hello;
import shminterop.shmbridge.common.LinkPolicy;
import shminterop.shmbridge.common.LinkStatus;

/**
 * Operation checks on watch → phone frames, on top of the capability policy (pure Java, tested on
 * the host JVM by {@code shm-bridge/phone/test/run-tests.sh}).
 *
 * <ul>
 *   <li>{@code notif/dismiss|action|reply|open}: the id must be one this phone mirrored to the watch
 *   (in its id → key map) and not a ringing alarm; ids are never resolved by hashing active
 *   notifications.</li>
 *   <li>{@code alarm/snooze|dismiss}: the id must be a ringing alarm.</li>
 *   <li>{@code call/answer|reject}: only while a call is ringing; an active call is never answered
 *   or ended from the watch.</li>
 *   <li>{@code call/pulled}: only shows a local notice.</li>
 * </ul>
 */
final class PhoneGate {

    private PhoneGate() {}

    /**
     * A watch hello on a link speaking {@code linkProto}: null when accepted (the session is ready
     * and the status learns the peer's version), else the reason. On a secure link (2) a refused
     * hello must end the session (no downgrade inside TLS); on a legacy link it is only ignored.
     */
    static String acceptHello(LinkPolicy policy, LinkStatus status, Hello h, int linkProto) {
        String why = policy.acceptHello(h, linkProto);
        if (why == null) status.peerHello(h);
        return why;
    }

    /** Full check of a non-hello frame from the watch: capability policy, then {@link #check}. */
    static String admit(LinkPolicy policy, String sub, String id, boolean mirrored, boolean ringingAlarm,
                        boolean callRinging) {
        LinkPolicy.Verdict v = policy.incoming(sub);
        if (v != LinkPolicy.Verdict.ALLOW) return v.toString();
        return check(sub, id, mirrored, ringingAlarm, callRinging);
    }

    /** A live ring as the hub has seen it: its name (the post time it was first seen with) and its last post. */
    static final class Ring {
        final long name, posted;

        Ring(long name, long posted) {
            this.name = name;
            this.posted = posted;
        }

        /** The same ring, posted again (the Clock app updates its notification). */
        Ring postedAgain(long posted) { return new Ring(name, posted); }
    }

    /** What to do with an alarm action, or its next step. */
    enum RingCheck { RUN, OVER, WAIT }

    /**
     * Checks an action on the ring {@code named} (0: an older watch bridge names none) against the
     * ring the hub knows under that id and the post time of the notification active now. The
     * notification can be newer than the hub's record, whose events are still queued: it may already
     * be the next ring, so the action waits until they were handled.
     */
    static RingCheck checkRing(Ring known, long named, long activePosted) {
        if (known == null || named != 0 && named != known.name) return RingCheck.OVER;
        return activePosted == known.posted ? RingCheck.RUN : RingCheck.WAIT;
    }

    /** Null when the operation may run, else the reason it is refused (for the log). */
    static String check(String sub, String id, boolean mirrored, boolean ringingAlarm, boolean callRinging) {
        if (sub == null) return "outside the channel";
        switch (sub) {
            case "notif/dismiss":
            case "notif/action":
            case "notif/reply":
            case "notif/open":
                if (id == null || id.isEmpty()) return "no id";
                if (ringingAlarm) return "id is a ringing alarm";
                return mirrored ? null : "id was not mirrored";
            case "alarm/snooze":
            case "alarm/dismiss":
                if (id == null || id.isEmpty()) return "no id";
                return ringingAlarm ? null : "alarm is not ringing";
            case "call/answer":
            case "call/reject":
                return callRinging ? null : "no ringing call";
            case "call/pulled":
                return null;
            default:
                return "unknown operation";
        }
    }

    /** Fresh per-install salt for {@link #notifId}. */
    static byte[] newSalt() {
        byte[] s = new byte[16];
        new SecureRandom().nextBytes(s);
        return s;
    }

    /**
     * Notification id sent to the watch: first 8 bytes of HMAC-SHA256(salt, key) as 16 hex
     * characters. The salt is random per install, so ids cannot be computed from a notification
     * key by anyone else.
     */
    static String notifId(byte[] salt, String key) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(salt, "HmacSHA256"));
            byte[] h = mac.doFinal(key.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(16);
            for (int i = 0; i < 8; i++) {
                sb.append(Character.forDigit((h[i] >> 4) & 0xf, 16)).append(Character.forDigit(h[i] & 0xf, 16));
            }
            return sb.toString();
        } catch (Exception e) {
            throw new IllegalStateException("HmacSHA256 unavailable", e);
        }
    }
}
