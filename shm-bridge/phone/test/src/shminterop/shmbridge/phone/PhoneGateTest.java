package shminterop.shmbridge.phone;

import static shminterop.shmbridge.common.TestKit.check;
import static shminterop.shmbridge.common.TestKit.eq;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

import shminterop.shmbridge.common.TestKit;

/** Host tests of the phone's operation checks ({@link PhoneGate}). */
public final class PhoneGateTest {

    static void notifOpsNeedMirroredId() {
        for (String op : new String[] {"notif/dismiss", "notif/action", "notif/reply", "notif/open"}) {
            check(PhoneGate.check(op, "0123456789abcdef", false, false, false) != null, op + ": unmirrored id refused");
            eq(null, PhoneGate.check(op, "0123456789abcdef", true, false, false), op + ": mirrored id allowed");
            check(PhoneGate.check(op, "0123456789abcdef", true, true, false) != null, op + ": ringing alarm id refused");
            check(PhoneGate.check(op, "", true, false, false) != null, op + ": empty id refused");
            check(PhoneGate.check(op, null, true, false, false) != null, op + ": missing id refused");
        }
    }

    static void alarmOpsNeedRingingAlarm() {
        for (String op : new String[] {"alarm/snooze", "alarm/dismiss"}) {
            check(PhoneGate.check(op, "aa", true, false, false) != null, op + ": not ringing refused");
            eq(null, PhoneGate.check(op, "aa", true, true, false), op + ": ringing allowed");
            check(PhoneGate.check(op, "", false, true, false) != null, op + ": no id refused");
        }
    }

    static void alarmActionNeedsItsRing() {
        PhoneGate.Ring r = new PhoneGate.Ring(100, 100);
        eq(PhoneGate.RingCheck.RUN, PhoneGate.checkRing(r, 100, 100), "the ring the user acted on");
        eq(PhoneGate.RingCheck.OVER, PhoneGate.checkRing(new PhoneGate.Ring(200, 200), 100, 200), "a later ring under the same id");
        eq(PhoneGate.RingCheck.OVER, PhoneGate.checkRing(null, 100, 100), "nothing rings");
        eq(PhoneGate.RingCheck.RUN, PhoneGate.checkRing(r, 0, 100), "an older watch bridge names no ring");
        // The active notification is newer than the last one handled: it may be the next ring.
        eq(PhoneGate.RingCheck.WAIT, PhoneGate.checkRing(r, 100, 150), "wait for its events");
        eq(PhoneGate.RingCheck.RUN, PhoneGate.checkRing(r.postedAgain(150), 100, 150), "it was an update of the same ring");
        eq(PhoneGate.RingCheck.OVER, PhoneGate.checkRing(new PhoneGate.Ring(150, 150), 100, 150), "it was the next ring");
    }

    static void callOpsOnlyWhileRinging() {
        for (String op : new String[] {"call/answer", "call/reject"}) {
            check(PhoneGate.check(op, "", false, false, false) != null, op + ": no ringing call (idle or active) refused");
            eq(null, PhoneGate.check(op, "", false, false, true), op + ": ringing allowed");
        }
        eq(null, PhoneGate.check("call/pulled", "", false, false, false), "call/pulled only shows a notice");
    }

    static void unknownOpsRefused() {
        check(PhoneGate.check("notif/post", "x", true, true, true) != null, "phone-bound only");
        check(PhoneGate.check("zzz", "x", true, true, true) != null, "unknown");
        check(PhoneGate.check(null, "x", true, true, true) != null, "null");
    }

    static void saltedIds() throws Exception {
        String key = "0|com.example.chat|1|null|10123";
        byte[] s1 = PhoneGate.newSalt();
        byte[] s2 = PhoneGate.newSalt();
        String a = PhoneGate.notifId(s1, key);
        eq(16, a.length(), "16 hex");
        check(a.matches("[0-9a-f]{16}"), "lowercase hex");
        eq(a, PhoneGate.notifId(s1, key), "stable for one install");
        check(!a.equals(PhoneGate.notifId(s2, key)), "different per install");
        check(!a.equals(PhoneGate.notifId(s1, key + "x")), "different per key");
        // The old unsalted id (SHA-1 prefix) cannot be used to guess it.
        byte[] h = MessageDigest.getInstance("SHA-1").digest(key.getBytes(StandardCharsets.UTF_8));
        StringBuilder old = new StringBuilder();
        for (int i = 0; i < 8; i++) old.append(String.format("%02x", h[i]));
        check(!a.equals(old.toString()), "not the unsalted SHA-1 id");
    }

    public static void main(String[] args) {
        TestKit k = new TestKit("PhoneGateTest");
        k.run("notification ops need an id this phone mirrored", PhoneGateTest::notifOpsNeedMirroredId);
        k.run("alarm ops need a ringing alarm", PhoneGateTest::alarmOpsNeedRingingAlarm);
        k.run("an alarm action applies only to its own ring", PhoneGateTest::alarmActionNeedsItsRing);
        k.run("call ops only while ringing", PhoneGateTest::callOpsOnlyWhileRinging);
        k.run("unknown ops refused", PhoneGateTest::unknownOpsRefused);
        k.run("salted notification ids", PhoneGateTest::saltedIds);
        System.exit(k.finish());
    }
}
