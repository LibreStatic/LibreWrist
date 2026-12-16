package shminterop.shmbridge.common;

import static shminterop.shmbridge.common.TestKit.check;
import static shminterop.shmbridge.common.TestKit.eq;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import shminterop.shmbridge.common.LinkPolicy.Verdict;

/** Host tests of {@link LinkPolicy} and {@link Hello}. */
public final class LinkPolicyTest {

    static final List<String> ALL = Arrays.asList("notif", "alarm", "call", "dnd");

    static Hello hello(int v, String role, String... caps) {
        return Hello.of(v, role, 42, 0, Arrays.asList(caps));
    }

    static LinkPolicy ready(String self, List<String> own, String... peerCaps) {
        LinkPolicy p = new LinkPolicy(self);
        p.setOwnCaps(own);
        String peer = LinkPolicy.ROLE_PHONE.equals(self) ? LinkPolicy.ROLE_WATCH : LinkPolicy.ROLE_PHONE;
        eq(null, p.acceptHello(hello(1, peer, peerCaps), 1), "hello accepted");
        return p;
    }

    static void framesBeforeHelloDropped() {
        for (String role : new String[] {LinkPolicy.ROLE_PHONE, LinkPolicy.ROLE_WATCH}) {
            LinkPolicy p = new LinkPolicy(role);
            p.setOwnCaps(ALL);
            check(!p.isReady(), "not ready");
            eq(Verdict.ALLOW, p.incoming("hello"), role + ": hello in");
            eq(Verdict.ALLOW, p.outgoing("hello"), role + ": hello out");
            String in = role.equals(LinkPolicy.ROLE_PHONE) ? "notif/dismiss" : "notif/post";
            String out = role.equals(LinkPolicy.ROLE_PHONE) ? "alarm/next" : "call/answer";
            eq(Verdict.DROP_NOT_READY, p.incoming(in), role + ": " + in + " before hello");
            eq(Verdict.DROP_NOT_READY, p.outgoing(out), role + ": " + out + " before hello (no state push)");
            check(p.effectiveCaps().isEmpty(), "E empty before hello");
        }
    }

    static void effectiveIsIntersection() {
        LinkPolicy p = ready(LinkPolicy.ROLE_PHONE, Arrays.asList("alarm", "notif"), "notif", "call", "bogus");
        eq("notif", LinkPolicy.csv(p.effectiveCaps()), "E = own ∩ peer");
        eq("notif,call", LinkPolicy.csv(p.peerCaps()), "unknown peer caps dropped");
        p.setOwnCaps(ALL);
        eq("notif,call", LinkPolicy.csv(p.effectiveCaps()), "E recomputed on own change");
        eq(null, p.acceptHello(hello(1, "watch", "alarm"), 1), "second hello");
        eq("alarm", LinkPolicy.csv(p.effectiveCaps()), "E recomputed on every hello");
    }

    static void phoneMatrix() {
        // Phone with every cap, watch with alarm only: notif/call ops from the watch are refused.
        LinkPolicy p = ready(LinkPolicy.ROLE_PHONE, ALL, "alarm");
        for (String s : new String[] {"notif/dismiss", "notif/action", "notif/reply", "notif/open",
                "call/answer", "call/reject", "call/pulled"}) {
            eq(Verdict.DROP_CAP, p.incoming(s), "phone in " + s + " with cap off");
        }
        for (String s : new String[] {"alarm/snooze", "alarm/dismiss"}) eq(Verdict.ALLOW, p.incoming(s), "phone in " + s);
        for (String s : new String[] {"notif/post", "notif/sync", "call/state"}) {
            eq(Verdict.DROP_CAP, p.outgoing(s), "phone out " + s + " with cap off");
        }
        for (String s : new String[] {"alarm/next", "alarm/ring", "alarm/stop"}) eq(Verdict.ALLOW, p.outgoing(s), "phone out " + s);
        eq(Verdict.DROP_CAP, p.incoming("dnd/state"), "phone in dnd/state with cap off");
        eq(Verdict.DROP_CAP, p.outgoing("dnd/state"), "phone out dnd/state with cap off");
        // Wrong direction / unknown paths.
        for (String s : new String[] {"notif/post", "alarm/ring", "call/state", "x/y", "", "hello/x"}) {
            eq(Verdict.DROP_UNKNOWN, p.incoming(s), "phone in unknown " + s);
        }
        for (String s : new String[] {"notif/dismiss", "call/answer", "zzz"}) {
            eq(Verdict.DROP_UNKNOWN, p.outgoing(s), "phone out unknown " + s);
        }
        eq(Verdict.DROP_UNKNOWN, p.incoming(null), "null path");
    }

    static void watchMatrix() {
        // Watch with alarm sync off, phone with everything: alarm frames are refused both ways.
        LinkPolicy w = ready(LinkPolicy.ROLE_WATCH, Arrays.asList("notif", "call"), "notif", "alarm", "call");
        for (String s : new String[] {"alarm/next", "alarm/ring", "alarm/stop"}) eq(Verdict.DROP_CAP, w.incoming(s), "watch in " + s);
        for (String s : new String[] {"alarm/snooze", "alarm/dismiss"}) eq(Verdict.DROP_CAP, w.outgoing(s), "watch out " + s);
        for (String s : new String[] {"notif/post", "notif/remove", "notif/sync", "call/state"}) eq(Verdict.ALLOW, w.incoming(s), "watch in " + s);
        for (String s : new String[] {"notif/reply", "call/answer", "call/pulled"}) eq(Verdict.ALLOW, w.outgoing(s), "watch out " + s);
        eq(Verdict.DROP_UNKNOWN, w.incoming("notif/reply"), "watch in phone-bound path");
        eq(Verdict.DROP_UNKNOWN, w.outgoing("notif/post"), "watch out phone-only path");
        eq(Verdict.DROP_CAP, w.incoming("dnd/state"), "watch in dnd/state with cap off");
        eq(Verdict.DROP_CAP, w.outgoing("dnd/state"), "watch out dnd/state with cap off");
    }

    static void dndBothWays() {
        // Both bridges offer dnd: the state goes each way; one side missing the cap turns it off.
        LinkPolicy phone = ready(LinkPolicy.ROLE_PHONE, ALL, "notif", "alarm", "call", "dnd");
        LinkPolicy watch = ready(LinkPolicy.ROLE_WATCH, ALL, "alarm", "dnd");
        eq(Verdict.ALLOW, phone.outgoing("dnd/state"), "phone out dnd/state");
        eq(Verdict.ALLOW, phone.incoming("dnd/state"), "phone in dnd/state");
        eq(Verdict.ALLOW, watch.outgoing("dnd/state"), "watch out dnd/state");
        eq(Verdict.ALLOW, watch.incoming("dnd/state"), "watch in dnd/state");
        LinkPolicy watchOldPhone = ready(LinkPolicy.ROLE_WATCH, ALL, "alarm");
        eq(Verdict.DROP_CAP, watchOldPhone.outgoing("dnd/state"), "older phone without dnd: watch does not send");
    }

    static void disabledCapsBothDirections() {
        // Phone default caps (alarm) vs watch with everything: the phone refuses call ops even though
        // the watch offers calls, and the watch does not send them in the first place.
        LinkPolicy phone = ready(LinkPolicy.ROLE_PHONE, Collections.singletonList("alarm"), "notif", "alarm", "call");
        LinkPolicy watch = ready(LinkPolicy.ROLE_WATCH, ALL, "alarm");
        eq(Verdict.DROP_CAP, phone.incoming("call/answer"), "phone refuses call/answer");
        eq(Verdict.DROP_CAP, watch.outgoing("call/answer"), "watch does not send call/answer");
        eq(Verdict.DROP_CAP, phone.outgoing("notif/post"), "phone does not send notif/post");
        eq(Verdict.DROP_CAP, watch.incoming("notif/post"), "watch refuses notif/post");
    }

    static void helloValidation() {
        LinkPolicy p = new LinkPolicy(LinkPolicy.ROLE_PHONE);
        p.setOwnCaps(ALL);
        check(p.acceptHello(null, 1) != null, "unparsable refused");
        check(p.acceptHello(hello(1, "phone", "notif"), 1) != null, "own role refused (reflection)");
        check(p.acceptHello(hello(1, "", "notif"), 1) != null, "missing role refused");
        check(p.acceptHello(hello(2, "watch", "notif"), 1) != null, "v2 hello on a v1 link refused");
        check(p.acceptHello(hello(1, "watch", "notif"), 2) != null, "v1 hello on a v2 link refused");
        check(!p.isReady(), "still not ready");
        eq(null, p.acceptHello(hello(2, "watch", "notif"), 2), "v2 on v2");
        check(p.isReady(), "ready");
        eq(42, p.peerHello().app, "peer app");
        p.reset();
        check(!p.isReady() && p.effectiveCaps().isEmpty(), "reset clears the session");
        Hello h = Hello.of(1, "watch", -1, 2, Arrays.asList("call"));
        eq(2, h.proto, "proto = max(v, proto)");
        eq(1, Hello.of(1, "watch", -1, 0, null).proto, "v1 hello without proto");
    }

    static void capsParsing() {
        eq("notif,alarm,call", LinkPolicy.csv(LinkPolicy.parseCsv(" call ,alarm,notif,x")), "canonical order");
        eq("notif,alarm,call,dnd", LinkPolicy.csv(LinkPolicy.parseCsv("dnd,call,alarm,notif")), "dnd is a known cap, last");
        eq("", LinkPolicy.csv(LinkPolicy.parseCsv("")), "empty");
        eq("", LinkPolicy.csv(LinkPolicy.parseCsv(null)), "null");
        eq(null, LinkPolicy.sub("/other/x"), "outside the channel");
        eq("notif/post", LinkPolicy.sub("/__bridge__/notif/post"), "sub");
    }

    public static void main(String[] args) {
        TestKit k = new TestKit("LinkPolicyTest");
        k.run("frames before hello dropped both ways", LinkPolicyTest::framesBeforeHelloDropped);
        k.run("effective caps = own ∩ peer", LinkPolicyTest::effectiveIsIntersection);
        k.run("phone incoming/outgoing matrix", LinkPolicyTest::phoneMatrix);
        k.run("watch incoming/outgoing matrix", LinkPolicyTest::watchMatrix);
        k.run("dnd/state allowed both ways only with the cap", LinkPolicyTest::dndBothWays);
        k.run("disabled caps enforced in both directions", LinkPolicyTest::disabledCapsBothDirections);
        k.run("hello role/version validation", LinkPolicyTest::helloValidation);
        k.run("caps parsing", LinkPolicyTest::capsParsing);
        System.exit(k.finish());
    }
}
