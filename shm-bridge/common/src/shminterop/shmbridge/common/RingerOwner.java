package shminterop.shmbridge.common;

import java.util.ArrayList;
import java.util.List;

/**
 * Whose ring the bridge's own ringer sounds, free of Android ({@code AlarmRinger} makes the sound
 * and shows the buttons). A phone ring takes over a sounding ringer, so a button pressed just before
 * can arrive after the owner changed: each owner has a number, the buttons carry it, and the action
 * goes to the owner they showed. Invariants: {@code docs/alarm-state-machine.md}.
 */
public final class RingerOwner {

    /** An owner: a phone ring ({@link #id}, {@link #ring}) or the watch's own ring ({@link #phone} false). */
    public static final class Owner {
        public final long number;
        public final boolean phone;
        public final String id;
        /** The phone's name for that ring of the id (0: not named). */
        public final long ring;

        Owner(long number, boolean phone, String id, long ring) {
            this.number = number;
            this.phone = phone;
            this.id = phone ? id : null;
            this.ring = phone ? ring : 0;
        }

        private boolean is(String id, long ring) {
            return phone && id != null && id.equals(this.id) && ring == this.ring;
        }
    }

    /** The owners since the ringer last started; the last one is the current one. Empty: silent. */
    private final List<Owner> owners = new ArrayList<>();
    private boolean ringing;
    private long lastNumber;

    public synchronized boolean ringing() { return ringing; }

    /** The current owner, or null when silent. */
    public synchronized Owner current() { return ringing ? owners.get(owners.size() - 1) : null; }

    /**
     * A ring arrives. Returns true when the ringer has to start; while it sounds, a phone ring takes
     * it over and one of the watch's own changes nothing.
     */
    public synchronized boolean ring(boolean phone, String id, long ring, long now) {
        boolean start = !ringing;
        if (start) owners.clear();
        else if (!phone || current().is(id, ring)) return false;
        // Numbers do not repeat after a process death: an old notification's button finds no owner.
        lastNumber = Math.max(lastNumber + 1, now);
        owners.add(new Owner(lastNumber, phone, id, ring));
        ringing = true;
        return start;
    }

    /**
     * The user's action on the buttons of owner {@code number} (0: the current one). Returns that owner, or null when it is
     * over. The ringer stops only if it is the current one: an earlier owner's action leaves the ring
     * that took over.
     */
    public synchronized Owner userAction(long number) {
        if (!ringing) return null;
        for (Owner o : owners) {
            if (number == 0 ? o != current() : o.number != number) continue;
            if (o == current()) ringing = false;
            else owners.remove(o);
            return o;
        }
        return null;
    }

    /** A phone {@code alarm/stop} for {@code id} (null or empty: any). Returns whether the ringer has to stop. */
    public synchronized boolean stopFromPhone(String id) {
        Owner o = current();
        if (o == null || !o.phone) return false;
        if (id != null && !id.isEmpty() && o.id != null && !o.id.equals(id)) return false;
        ringing = false;
        return true;
    }

    /** The ringer went silent (its time limit). */
    public synchronized void silenced() {
        ringing = false;
    }
}
