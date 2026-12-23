package dev.vexelray.knowledge.runtime;

import dev.vexelray.knowledge.txn.ReplicaEvent;
import dev.vexelray.knowledge.txn.ReplicaSettings;
import dev.vexelray.knowledge.txn.Replication;
import sibarum.probe.Level;
import sibarum.probe.Log;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * What a replica logs (slice 7 plan §6.8, N-19), under {@code knowledge.replica}: every change of leader and every wait
 * worth noticing, one line each, the numbers first and then what may be done about it. A line that would repeat within
 * {@link #EVERY} is held and counted.
 *
 * <p>It is given facts and the time, so a test can make up both. Not thread-safe: the {@link Replicator}'s own.
 */
final class ReplicaLog {

    static final String NAME = "knowledge.replica";
    /** Two lines of a kind about the same replica are at least this far apart. */
    static final long EVERY = 10_000;
    /** A follower this far behind is worth a line. */
    static final long BEHIND = 5_000;
    /** A replica not heard for this long is missing. */
    static final long MISSING = 10_000;
    /** One that is linked and says nothing for this long, though it is asked once a second, is stuck. */
    static final long SILENT = 3_000;
    /** A failover this short needs no advice: a handover, or a leader gone before it had granted a lease. */
    static final long SHORT = 100;
    static final long MINUTE = 60_000;
    static final long HOUR = 60 * MINUTE;
    /** This many elections in a minute are too many. */
    static final int ELECTIONS = 3;
    /** Standing still for this long is worth telling. */
    static final long PAUSE = 200;

    private static final Log LOG = Log.of(NAME);

    /** What is known of another replica beside what the core knows; all of it by its links and answers. */
    static final class Other {
        final int number;
        /** Whether there is a link to it on which it has proved itself. */
        boolean linked;
        /** When it was last heard on one, or else when this replica started. */
        long heardAt;
        /** When its last answer to a ping came; 0 if none did. */
        long answeredAt;
        /** The way there and back, in microseconds: the shortest of late, as an answer may also have waited its turn. */
        long there;
        /** The longest its disk took of late, in microseconds. */
        long forced;
        /** The longest it stood still of late, in milliseconds. */
        long paused;
        /** How far its clock is ahead of this one's, in microseconds, and by how much that may be wrong. */
        long ahead;
        long unsure;

        private final ArrayDeque<Long> trips = new ArrayDeque<>();
        private final ArrayDeque<long[]> behind = new ArrayDeque<>();
        private boolean lagging;
        private boolean missed;
        private long missedAt;

        Other(int number, long now) {
            this.number = number;
            this.heardAt = now;
        }

        /** An answer to a ping, all in microseconds but {@code paused}. */
        void answered(long now, long trip, long clock, long mine, long forced, long paused) {
            answeredAt = now;
            this.forced = forced;
            this.paused = paused;
            ahead = clock + trip / 2 - mine;
            unsure = trip / 2;
            trips.addLast(trip);
            if (trips.size() > 8) {
                trips.removeFirst();
            }
            there = trips.stream().mapToLong(Long::longValue).min().orElse(0);
        }
    }

    private static final class Held {
        long nextAt;
        int more;
        Level level;
        String last;
    }

    private record Election(long at, int replica, long term, long silent) {
    }

    private final int self;
    private final int members;
    private final ReplicaSettings settings;
    private final long maxOffset;
    private final Map<Integer, Other> others;
    private final Map<String, Held> held = new HashMap<>();
    private final ArrayDeque<Election> elections = new ArrayDeque<>();
    /** The leader's last record at each tick of the last minutes, to say how old what a follower lacks is. */
    private final ArrayDeque<long[]> ends = new ArrayDeque<>();
    private ReplicaEvent.SlowBatch slowest;
    private long slowAt;
    private int slow;
    private long pausedFor;
    private long pausedAt;
    private long noLeaderSince = -1;
    private long noLeaderAt;
    private long noLeaderWait;

    /**
     * @param maxOffset {@code knowledge.maxOffset}, in microseconds
     * @param others    what the {@link Replicator} knows of the other replicas, by number
     */
    ReplicaLog(int self, int members, ReplicaSettings settings, long maxOffset, Map<Integer, Other> others) {
        this.self = self;
        this.members = members;
        this.settings = settings;
        this.maxOffset = maxOffset;
        this.others = others;
    }

    // ---- what happened ----

    void event(ReplicaEvent event, long now) {
        switch (event) {
            // A failover is a warning, so that a console that shows no more than those shows it.
            case ReplicaEvent.Leads l -> say(l.before() == 0 || l.before() == self ? Level.INFO : Level.WARN, leads(l));
            case ReplicaEvent.Follows f -> say(Level.INFO, "replica " + f.leader() + " leads in term " + f.term()
                    + "; this one, " + self + ", follows it");
            case ReplicaEvent.Stopped s -> say(Level.WARN, "replica " + self + " leads no more in term " + s.term()
                    + ": " + s.why() + (paused(now) == 0 ? "" : ". It had stood still for " + paused(now) + " ms")
                    + ". Its open transactions have ended");
            case ReplicaEvent.Stood s -> {
                elections.addLast(new Election(now, s.replica(), s.term(), s.silent()));
                elections(now);
            }
            case ReplicaEvent.SlowBatch b -> {
                slow++;
                if (slowest == null || b.waited() > slowest.waited()) {
                    slowest = b;
                    slowAt = now;
                }
            }
            case ReplicaEvent.LeaseWait w -> once("lease", Level.WARN, now, "a read waited " + w.waited()
                    + " ms for the lease to be renewed. A renewal is committed like any write, so it is as slow as the"
                    + " majority is" + slowest() + ". If this comes often, and no disk or link is slow, a longer"
                    + " knowledge.replica.lease than " + settings.leaseMicros() / 1_000
                    + " ms is renewed earlier, and makes a failover as much longer");
            case ReplicaEvent.Copying c -> say(Level.WARN, "replica " + c.to() + " lacks more than the log still has"
                    + " (knowledge.replica.keep is " + bytes(settings.keepBytes()) + "), so it is being sent a copy of the"
                    + " segments: " + bytes(c.bytes()));
            case ReplicaEvent.Copied c -> say(Level.WARN, "a copy of replica " + c.from() + "'s segments, "
                    + bytes(c.bytes()) + ", has taken the place of this one's store, which was too far behind for the log."
                    + " This process ends, and goes on from the copy when it is started again");
        }
    }

    /** This replica stood still for {@code millis}: it ran that much later than it had asked to. */
    void paused(long millis, long now) {
        if (millis < PAUSE) {
            return;
        }
        if (millis >= paused(now)) {
            pausedFor = millis;
            pausedAt = now;
        }
        once("paused", Level.WARN, now, "replica " + self + " stood still for " + millis + " ms: its machine was"
                + " suspended or overloaded, or its memory full" + (millis < settings.electionMinMillis() ? ""
                : ". The others give a leader up after " + settings.electionMinMillis() + " to "
                + settings.electionMaxMillis() + " ms (knowledge.replica.election)"));
    }

    /** The longest it stood still in the last minute; 0 if it did not. */
    long paused(long now) {
        return pausedFor > 0 && now - pausedAt < MINUTE ? pausedFor : 0;
    }

    /** Something about the link to another. */
    void link(String about, String line, long now) {
        once("link " + about, Level.ERROR, now, line);
    }

    void linked(int number) {
        say(Level.INFO, "replica " + self + " and replica " + number + " are linked");
    }

    private String leads(ReplicaEvent.Leads l) {
        long total = l.total();
        String line = "replica " + self + " leads in term " + l.term() + ", " + total + " ms after "
                + (l.before() == 0 ? "it started" : l.before() == self ? "it stopped leading"
                : "replica " + l.before() + " was last heard")
                + ": " + l.noticing() + " ms until that was noticed, " + l.electing() + " ms to be elected, "
                + l.applying() + " ms to commit and apply what it inherited, " + l.lease()
                + " ms to wait out the last lease, " + l.opening() + " ms to open";
        if (l.before() != 0) {
            Other was = others.get(l.before());
            line += ". The last leader was given up because " + l.why()
                    + (was == null ? "" : was.linked ? "; its link is up" : "; its link is down");
        }
        long most = Math.max(Math.max(Math.max(l.noticing(), l.electing()), Math.max(l.applying(), l.lease())),
                l.opening());
        if (total < SHORT) {
            return line;
        }
        String advice;
        if (most == l.lease()) {
            advice = "waiting out the lease, at most knowledge.replica.lease (" + settings.leaseMicros() / 1_000
                    + " ms) and knowledge.maxOffset (" + maxOffset / 1_000 + " ms): a shorter lease shortens it, and is"
                    + " renewed more often";
        } else if (most == l.noticing() || most == l.electing()) {
            advice = (most == l.noticing() ? "noticing" : "electing") + ": a shorter knowledge.replica.election than "
                    + settings.electionMinMillis() + " ms shortens it, and gives up sooner a leader that only paused";
        } else if (most == l.applying()) {
            advice = "applying: a disk was slow, this one's or that of the majority";
        } else {
            advice = "opening: the first batch waited for its majority, so a disk or a link was slow";
        }
        return line + ". Most of it went into " + advice;
    }

    private void elections(long now) {
        while (!elections.isEmpty() && now - elections.peekFirst().at > MINUTE) {
            elections.removeFirst();
        }
        if (elections.size() < ELECTIONS) {
            return;
        }
        StringBuilder who = new StringBuilder();
        for (Election e : elections.stream().skip(Math.max(0, elections.size() - 5)).toList()) {
            who.append(who.isEmpty() ? "" : ", ").append("replica ").append(e.replica).append(" for term ")
                    .append(e.term);
            if (e.silent >= 0) {
                who.append(e.replica == self ? " (it had heard no leader for " : " (this one last heard one ")
                        .append(e.silent).append(e.replica == self ? " ms)" : " ms before)");
            }
        }
        String why = "";
        if (paused(now) > 0) {
            why = ". This replica stood still for " + paused(now) + " ms";
        }
        long longest = paused(now);
        for (Other o : others.values()) {
            if (o.paused > 0 && now - o.answeredAt < MINUTE) {
                why += ". Replica " + o.number + " stood still for " + o.paused + " ms";
                longest = Math.max(longest, o.paused);
            }
        }
        why += longest > 0 ? ": a knowledge.replica.election longer than that, now " + settings.electionMinMillis()
                + " ms, would not take such a pause for a failure"
                : ". No replica says that it stood still, so look for links that drop or lose what is sent";
        once("elections", Level.WARN, now, elections.size() + " elections in a minute: " + who + why);
    }

    private String slowest() {
        return slowest == null ? "" : ", and a batch has just waited " + slowest.waited() + " ms for it";
    }

    // ---- how it stands, about once a second ----

    /** How many bytes of log there are from a record on. */
    interface LogSize {
        long from(long index);
    }

    /** Looks at how things stand, and says what is worth it. */
    void tick(Replication r, LogSize log, long now) {
        flush(now);
        slow(now);
        clocks(now);
        leader(r, now);
        if (r.elected()) {
            ends.addLast(new long[]{now, r.last()});
            while (now - ends.peekFirst()[0] > HOUR || ends.size() > 4_000) {
                ends.removeFirst();
            }
            for (Replication.Follower f : r.followers()) {
                follower(r, f, log, now);
            }
        } else {
            ends.clear();
        }
    }

    private void slow(long now) {
        if (slowest == null) {
            return;
        }
        Other by = others.get(slowest.by());
        // What the other replica says of itself is asked once a second: wait for an answer from after the batch.
        if (by != null && by.linked && by.answeredAt < slowAt && now - slowAt < 3_000) {
            return;
        }
        String line = slow + (slow == 1 ? " batch" : " batches") + " waited over " + settings.slowMillis()
                + " ms (knowledge.replica.slow) for a majority, the longest " + slowest.waited() + " ms: ";
        if (by == null) {
            line += "this replica's own disk came last, having taken " + slowest.forced() + " ms. Its disk is slow";
        } else {
            long disk = by.forced / 1_000;
            long way = by.there / 1_000;
            line += "replica " + by.number + " completed it. Its disk took up to " + disk
                    + " ms, and its link takes " + way + " ms there and back. "
                    + (disk * 2 >= slowest.waited() ? "That replica's disk is slow"
                    : way * 2 >= slowest.waited() ? "The link to it is slow"
                    : by.paused * 2 >= slowest.waited() ? "It stood still for " + by.paused + " ms"
                    : "Neither explains it: that replica's machine may be short of processor time");
        }
        once("slow", Level.WARN, now, line);
        slowest = null;
        slow = 0;
    }

    private void clocks(long now) {
        for (Other o : others.values()) {
            if (o.answeredAt == 0 || now - o.answeredAt > EVERY) {
                continue;
            }
            long off = Math.abs(o.ahead) - o.unsure;
            if (off > maxOffset / 2) {
                once("clock " + o.number, Level.WARN, now, "replica " + o.number + "'s clock is "
                        + Math.abs(o.ahead) / 1_000 + " ms " + (o.ahead > 0 ? "ahead of" : "behind") + " this one's, "
                        + self + "'s, which is " + (off > maxOffset ? "more than" : "over half of")
                        + " knowledge.maxOffset (" + maxOffset / 1_000 + " ms). "
                        + (off > maxOffset ? "Past it, a leader may refuse transactions, or read what another has not"
                        + " finished. " : "") + "Set up time synchronisation on both machines");
            }
        }
    }

    private void leader(Replication r, long now) {
        if (r.leader() != 0) {
            if (noLeaderSince >= 0 && noLeaderWait > 0) {
                say(Level.INFO, "there is a leader again, replica " + r.leader() + ", after "
                        + time(now - noLeaderSince) + " without");
            }
            noLeaderSince = -1;
            noLeaderWait = 0;
            return;
        }
        if (noLeaderSince < 0) {
            noLeaderSince = now;
            noLeaderAt = now + 2 * settings.electionMaxMillis();
        }
        if (now < noLeaderAt) {
            return;
        }
        noLeaderWait = Math.min(MINUTE, Math.max(EVERY, 2 * noLeaderWait));
        noLeaderAt = now + noLeaderWait;
        List<Integer> here = new ArrayList<>(List.of(self));
        StringBuilder gone = new StringBuilder();
        for (Other o : new TreeMap<>(others).values()) {
            if (o.linked) {
                here.add(o.number);
            } else {
                gone.append(gone.isEmpty() ? "" : ", ").append("replica ").append(o.number).append(" for ")
                        .append(time(now - o.heardAt));
            }
        }
        int majority = members / 2 + 1;
        say(Level.ERROR, "no replica has led for " + time(now - noLeaderSince) + ", so nothing is read or written. "
                + (here.size() < majority
                ? "It takes " + majority + " of the " + members + ", and this one reaches " + (here.size() - 1)
                + ". Not heard: " + gone + ". Start them, or see to their links. If their disks are lost for good, form"
                + " the replicas again from what is left, adding --accept-loss to --replicas=form." + ReplicaStarter.TOOL
                : "This one reaches replicas " + here.stream().filter(n -> n != self).toList()
                + ", which are enough, and none was elected yet"));
    }

    private void follower(Replication r, Replication.Follower f, LogSize log, long now) {
        Other o = others.get(f.id());
        if (o == null) {
            return;
        }
        long behind = r.last() - f.position();
        long age = age(f.position(), now);
        if (!o.linked && now - o.heardAt >= MISSING) {
            o.behind.clear();
            if (!o.missed || now - o.missedAt >= HOUR) {
                o.missed = true;
                o.missedAt = now;
                int left = 1 + (int) others.values().stream().filter(x -> x.linked).count();
                int spare = left - (members / 2 + 1);
                say(Level.WARN, "replica " + f.id() + " has not been heard for " + time(now - o.heardAt) + ". "
                        + (spare < 0 ? "Without a majority nothing is written"
                        : spare == 0 ? "If one more is lost, nothing is read or written until one is back"
                        : spare + " more may be lost before nothing is written")
                        + ". Start it; it catches up by itself, from a copy of the segments if it lacks more than "
                        + bytes(settings.keepBytes()) + " of log (knowledge.replica.keep; it lacks "
                        + bytes(log.from(f.position() + 1)) + " now). If its disk is lost, it can only be replaced while"
                        + " every replica is stopped." + ReplicaStarter.TOOL);
            }
            return;
        }
        if (o.missed && o.linked) {
            o.missed = false;
            say(Level.INFO, "replica " + f.id() + " is back, and lacks " + behind + " records");
        }
        if (!o.linked || f.copying()) {
            return;
        }
        o.behind.addLast(new long[]{now, behind});
        while (now - o.behind.peekFirst()[0] > EVERY) {
            o.behind.removeFirst();
        }
        if (age < BEHIND) {
            if (o.lagging) {
                o.lagging = false;
                held.remove("behind " + f.id());        // what is held is no longer so
                say(Level.INFO, "replica " + f.id() + " has caught up");
            }
            return;
        }
        o.lagging = true;
        long before = o.behind.peekFirst()[1];
        long lacks = log.from(f.position() + 1);
        once("behind " + f.id(), Level.WARN, now, "replica " + f.id() + " is " + behind + " records and " + time(age)
                + " behind, and " + (behind < before ? "is gaining: it was " + before : "falls further behind: it was "
                + before) + " records behind " + time(now - o.behind.peekFirst()[0]) + " ago. " + (now - o.heardAt >= SILENT
                // A replica answers nothing while it waits for its disk, so what it last said of that is old.
                ? "It has said nothing for " + time(now - o.heardAt) + ", though its link is up: it waits for its disk, or"
                + " its machine stands still"
                : "Its disk takes up to " + o.forced / 1_000 + " ms, its link " + o.there / 1_000 + " ms there and back")
                + (lacks >= settings.keepBytes() / 2 ? ". It lacks " + bytes(lacks) + " of log, and past "
                + bytes(settings.keepBytes()) + " (knowledge.replica.keep) it will be sent a copy of the segments" : ""));
    }

    /** How long ago the first record after {@code position} was written, going by the ticks. */
    private long age(long position, long now) {
        long since = now;
        for (var it = ends.descendingIterator(); it.hasNext(); ) {
            long[] end = it.next();
            if (end[1] <= position) {
                break;
            }
            since = end[0];
        }
        return now - since;
    }

    // ---- lines ----

    private static void say(Level level, String line) {
        switch (level) {
            case ERROR -> LOG.error(line);
            case WARN -> LOG.warn(line);
            default -> LOG.info(line);
        }
    }

    /** Says {@code line}, unless one of its kind was said within {@link #EVERY}: then it is kept, and counted. */
    private void once(String kind, Level level, long now, String line) {
        Held h = held.computeIfAbsent(kind, k -> new Held());
        if (now < h.nextAt) {
            h.more++;
            h.level = level;
            h.last = line;
            return;
        }
        h.nextAt = now + EVERY;
        say(level, line);
    }

    /** Says the last of each kind that was held, once its time has come. */
    private void flush(long now) {
        for (Held h : held.values()) {
            if (h.more > 0 && now >= h.nextAt) {
                h.nextAt = now + EVERY;
                say(h.level, h.last + (h.more == 1 ? "" : " (" + (h.more - 1) + " more like it in " + time(EVERY) + ")"));
                h.more = 0;
                h.last = null;
            }
        }
    }

    static String time(long millis) {
        return millis < 10_000 ? millis + " ms" : millis < 2 * MINUTE ? millis / 1_000 + " s"
                : millis < 2 * HOUR ? millis / MINUTE + " min" : millis / HOUR + " h";
    }

    static String bytes(long n) {
        return n < 10_240 ? n + " bytes" : n < 10L << 20 ? (n >> 10) + " KiB" : n < 10L << 30 ? (n >> 20) + " MiB"
                : (n >> 30) + " GiB";
    }
}
