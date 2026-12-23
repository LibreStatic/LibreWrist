package shminterop.shmbridge.phone;

import static shminterop.shmbridge.common.TestKit.check;
import static shminterop.shmbridge.common.TestKit.eq;

import shminterop.shmbridge.common.TestKit;

/** {@link RingBook}: an alarm action applies only to the ring it was taken on. */
public final class RingBookTest {

    static RingBook ringingAt(long at) {
        RingBook b = new RingBook();
        check(b.posted("a", at), "a new ring");
        return b;
    }

    static void actionNeedsItsRing() {
        RingBook b = ringingAt(100);
        eq(RingBook.Check.RUN, b.check("a", 100, 100), "the ring the user acted on");
        eq(RingBook.Check.RUN, b.check("a", 0, 100), "an older watch bridge names no ring");
        eq(RingBook.Check.OVER, b.check("b", 100, 100), "nothing rings under that id");
        check(b.removed("a") && !b.removed("a"), "it ends once");
        eq(RingBook.Check.OVER, b.check("a", 100, 100), "the ring is over");
        check(b.posted("a", 200), "the next ring under the same id");
        eq(RingBook.Check.OVER, b.check("a", 100, 200), "an action on the earlier ring");
    }

    static void updateKeepsTheName() {
        RingBook b = ringingAt(100);
        eq(RingBook.Check.WAIT, b.check("a", 100, 150), "the notification is ahead of the events");
        check(!b.posted("a", 150), "its event: an update");
        eq(RingBook.Check.RUN, b.check("a", 100, 150), "the same ring");
    }

    static void syncDoesNotTakeTheNextRingForAnUpdate() {
        // The next ring is active already; the end of the first one is still queued when a sync runs.
        RingBook b = ringingAt(100);
        b.seen("a", 200);
        eq(100L, b.name("a"), "the sync leaves the known ring alone");
        eq(RingBook.Check.WAIT, b.check("a", 100, 200), "a late action waits");
        check(b.removed("a") && b.posted("a", 200), "the events arrive");
        eq(RingBook.Check.OVER, b.check("a", 100, 200), "and it was for the earlier ring");
        eq(RingBook.Check.RUN, b.check("a", 200, 200), "the next ring has its own name");
    }

    static void unexplainedChangeIsAnotherRing() {
        RingBook b = ringingAt(100);
        b.renamed("a", 200);
        eq(RingBook.Check.OVER, b.check("a", 100, 200), "the action is not applied");
        eq(RingBook.Check.RUN, b.check("a", 200, 200), "the user can act on the ring sent again");
    }

    static void nameSurvivesTheProcess() {
        RingBook b = ringingAt(100);
        b.posted("a", 150);
        b.posted("b", 160);
        String saved = b.save();
        RingBook c = new RingBook();
        c.restore(saved);
        check(!c.rings("a"), "nothing rings until it is seen");
        c.seenAgain("a", 150);
        c.seenAgain("b", 170);
        check(c.rings("a") && !c.rings("b"), "only the same post is the same ring");
        check(!c.posted("a", 180), "its next post is an update");
        eq(RingBook.Check.RUN, c.check("a", 100, 180), "the action still names it");
        c.seen("b", 170);
        eq(170L, c.name("b"), "a post missed while the process was dead: a ring of its own");
        RingBook d = new RingBook();
        for (String bad : new String[] {null, "", "a", "a:x:1", ":::"}) d.restore(bad);
        d.seen("a", 5);
        eq(5L, d.name("a"), "unreadable entries are dropped");
    }

    public static void main(String[] args) {
        TestKit k = new TestKit("RingBookTest");
        k.run("an action applies only to its own ring", RingBookTest::actionNeedsItsRing);
        k.run("an update keeps the ring's name", RingBookTest::updateKeepsTheName);
        k.run("a sync does not take the next ring for an update", RingBookTest::syncDoesNotTakeTheNextRingForAnUpdate);
        k.run("a change without an event is another ring", RingBookTest::unexplainedChangeIsAnotherRing);
        k.run("a ring keeps its name when the process dies", RingBookTest::nameSurvivesTheProcess);
        System.exit(k.finish());
    }
}
