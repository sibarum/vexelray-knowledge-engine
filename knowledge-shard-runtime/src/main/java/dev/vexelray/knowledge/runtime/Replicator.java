package dev.vexelray.knowledge.runtime;

import dev.vexelray.knowledge.api.Timestamp;
import dev.vexelray.knowledge.raft.Entry;
import dev.vexelray.knowledge.raft.Message;
import dev.vexelray.knowledge.storage.store.Replicas;
import dev.vexelray.knowledge.time.SecretEntropy;
import dev.vexelray.knowledge.txn.PeerMessage;
import dev.vexelray.knowledge.txn.ReplicaEvent;
import dev.vexelray.knowledge.txn.Replication;
import dev.vexelray.knowledge.txn.Shard;
import dev.vexelray.knowledge.wire.PeerAppend;
import dev.vexelray.knowledge.wire.PeerAppended;
import dev.vexelray.knowledge.wire.PeerAskPiece;
import dev.vexelray.knowledge.wire.PeerAskVote;
import dev.vexelray.knowledge.wire.PeerChallenge;
import dev.vexelray.knowledge.wire.PeerEntry;
import dev.vexelray.knowledge.wire.PeerHello;
import dev.vexelray.knowledge.wire.PeerOffer;
import dev.vexelray.knowledge.wire.PeerPiece;
import dev.vexelray.knowledge.wire.PeerPing;
import dev.vexelray.knowledge.wire.PeerPong;
import dev.vexelray.knowledge.wire.PeerProof;
import dev.vexelray.knowledge.wire.PeerStandNow;
import dev.vexelray.knowledge.wire.PeerVoted;
import dev.vexelray.runtime.api.Daemon;
import dev.vexelray.runtime.api.Local;
import dev.vexelray.runtime.api.Started;
import dev.vexelray.runtime.api.Stopping;
import dev.vexelray.runtime.api.Subscribe;
import dev.vexelray.runtime.core.Timer;
import dev.vexelray.runtime.link.LinkState;
import dev.vexelray.runtime.link.Peer;
import dev.vexelray.runtime.link.PeerSender;
import sibarum.atchung.Sender;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Hosts a shard's replica (slice 7 plan §6.5): it hears the others and the time, gives both to
 * {@link Shard#replicate}, sends what that asks for, and logs what happened ({@link ReplicaLog}). For a shard with one
 * replica it does nothing.
 *
 * <p><b>Links</b> (N-14, N-15). A replica connects to those with lower numbers, and each link is used both ways. Whoever
 * opened it says hello, and each side proves to the other that it has the key they share; before that nothing else it
 * sends is heard. Nor is anything a replica says heard from any other end: {@link #link} is what every handler asks. A
 * replica of another forming is refused, and so is one with this one's number.
 */
@Daemon(name = Replicator.NAME, frame = SequencerDaemon.FRAME)
public final class Replicator {

    static final String NAME = "replicator";
    /** The end the replicas with higher numbers connect to. */
    public static final String PEERS = "peers";
    /** The end that connects to those with lower ones. */
    public static final String BELOW = "below";
    /** How long each queue between replicas is. A message past it is dropped, which the core makes good. */
    public static final int OUTBOX = 4096;
    /** The wake that says it is time to look at how things stand. */
    static final String LOOK = "replicator-looks";
    private static final Duration LOOKS = Duration.ofSeconds(1);
    private static final int MAILBOX = 16_384;

    /** A link to another replica. */
    private static final class Link {
        final Peer peer;
        final boolean opened;
        byte[] nonce;
        PeerKey.Side other;
        /** Which replica it has proved to be; 0 while it has not. */
        int number;

        Link(Peer peer) {
            this.peer = peer;
            this.opened = peer.end().equals(BELOW);
        }
    }

    private final Shard shard;
    private final PeerKey key;
    private final SecretEntropy entropy;
    private final Timer timer;
    private final Sender<Wake> wakes;
    private final Wake self = new Wake(NAME);
    private final PeerSender<PeerHello> hellos;
    private final PeerSender<PeerChallenge> challenges;
    private final PeerSender<PeerProof> proofs;
    private final PeerSender<PeerAskVote> askVotes;
    private final PeerSender<PeerVoted> voteds;
    private final PeerSender<PeerAppend> appends;
    private final PeerSender<PeerAppended> appendeds;
    private final PeerSender<PeerStandNow> standNows;
    private final PeerSender<PeerOffer> offers;
    private final PeerSender<PeerAskPiece> askPieces;
    private final PeerSender<PeerPiece> pieces;
    private final PeerSender<PeerPing> pings;
    private final PeerSender<PeerPong> pongs;

    private final Replication as;
    private final UUID forming;
    private final Map<String, Link> links = new HashMap<>();
    /** The link each replica is reached by. Read by the sequencer's thread, which sends the leader's records. */
    private final Map<Integer, Peer> routes = new ConcurrentHashMap<>();
    private final Map<Integer, ReplicaLog.Other> others = new HashMap<>();
    private final AtomicLong seq = new AtomicLong();
    private final ReplicaLog log;
    private List<PeerMessage> heard = new ArrayList<>();
    /** When the step was asked for, and that wake is not here yet; 0 if none is. */
    private boolean asked;
    private Timer.Scheduled due;
    private long dueAt = Long.MAX_VALUE;
    private Timer.Scheduled looks;
    /** When it last had nothing left to do. */
    private long idleAt;
    private boolean led;
    private long term = -1;
    private final WhenReplaced whenReplaced;
    /** Its store was replaced, so that nothing here may touch it any more. */
    private boolean over;
    /** The longest its disk took in each of the last seconds, in microseconds: every other replica is told the same. */
    private final long[] forced = new long[4];
    private int second;

    public Replicator(@Local Shard shard, @Local ReplicaLinks out, @Local SecretEntropy entropy, @Local Timer timer,
                      @Local WhenReplaced whenReplaced,
                      Sender<Wake> wakes, PeerSender<PeerHello> hellos, PeerSender<PeerChallenge> challenges,
                      PeerSender<PeerProof> proofs, PeerSender<PeerAskVote> askVotes, PeerSender<PeerVoted> voteds,
                      PeerSender<PeerAppend> appends, PeerSender<PeerAppended> appendeds,
                      PeerSender<PeerStandNow> standNows, PeerSender<PeerOffer> offers,
                      PeerSender<PeerAskPiece> askPieces, PeerSender<PeerPiece> pieces, PeerSender<PeerPing> pings,
                      PeerSender<PeerPong> pongs) {
        this.shard = shard;
        this.whenReplaced = whenReplaced;
        this.key = out.key;
        this.entropy = entropy;
        this.timer = timer;
        this.wakes = wakes;
        this.hellos = hellos;
        this.challenges = challenges;
        this.proofs = proofs;
        this.askVotes = askVotes;
        this.voteds = voteds;
        this.appends = appends;
        this.appendeds = appendeds;
        this.standNows = standNows;
        this.offers = offers;
        this.askPieces = askPieces;
        this.pieces = pieces;
        this.pings = pings;
        this.pongs = pongs;
        this.as = shard.replication();
        Replicas of = shard.replicas();
        this.forming = of == null ? null : of.forming();
        this.log = new ReplicaLog(as.self(), as.members().size(), shard.settings().replica(),
                shard.settings().maxOffsetMicros(), others);
        out.through(this::send);
    }

    /** The clock of elections: milliseconds that do not go back. */
    static long millis() {
        return System.nanoTime() / 1_000_000;
    }

    private boolean alone() {
        return as.members().size() == 1;
    }

    @Started
    public void started() {
        if (alone()) {
            return;
        }
        idleAt = millis();
        for (int m : as.members()) {
            if (m != as.self()) {
                others.put(m, new ReplicaLog.Other(m, idleAt));
            }
        }
        looks = timer.every(LOOKS, Wake.TOPIC, new Wake(LOOK));
        step();
    }

    @Stopping
    public void stopping() {
        if (looks != null) {
            looks.cancel();
        }
        if (due != null) {
            due.cancel();
        }
    }

    // ---- the step ----

    @Subscribe(key = NAME)
    public void wake(Wake wake) {
        if (!alone() && !over) {
            step();
        }
    }

    /** Has the step called once everything that is here already has been taken: many messages, one force. */
    private void soon() {
        if (!asked) {
            asked = true;
            wakes.send(self);
        }
    }

    private void step() {
        asked = false;
        long now = millis();
        // Later than the timer was set for, and it was not busy: it did not run.
        long late = now - Math.max(dueAt, idleAt);
        if (dueAt != Long.MAX_VALUE && late > 0) {
            log.paused(late, now);
        }
        List<PeerMessage> taken = heard;
        heard = new ArrayList<>();
        boolean goesOn;
        try {
            goesOn = shard.replicate(taken);
        } catch (IOException e) {
            throw new UncheckedIOException("the replica failed", e);
        }
        now = millis();
        for (ReplicaEvent e : shard.replicaEvents()) {
            log.event(e, now);
        }
        if (!goesOn) {
            over = true;
            whenReplaced.replaced("replica " + as.self() + " was too far behind for the log, and has been sent a copy of"
                    + " the store: it is to be started again, on the copy");
            return;
        }
        status();
        arm(now);
        idleAt = millis();
    }

    /** Has the timer wake it when the shard's replica next wants to be called. */
    private void arm(long now) {
        long at = shard.replicateAt();
        if (at <= now) {
            dueAt = Long.MAX_VALUE;
            soon();
            return;
        }
        if (due != null && dueAt > now && dueAt <= at) {
            return;                             // that one comes first, and sees
        }
        if (due != null) {
            due.cancel();
        }
        dueAt = at;
        due = timer.after(Duration.ofMillis(at - now), Wake.TOPIC, self);
    }

    /** Has the {@link StatusDaemon} say so if it began or ceased to lead, or the term is another. */
    private void status() {
        Replication r = shard.replication();
        if (r.leads() != led || r.term() != term) {
            led = r.leads();
            term = r.term();
            wakes.send(new Wake(StatusDaemon.NAME));
        }
    }

    /** About once a second: asks the others how they are, and says what is worth it. */
    @Subscribe(key = LOOK)
    public void look(Wake wake) {
        if (over) {
            return;
        }
        long now = millis();
        second = (second + 1) % forced.length;
        forced[second] = shard.slowestForce();
        for (Peer p : routes.values()) {
            pings.send(p, new PeerPing(seq.incrementAndGet(), System.nanoTime() / 1_000));
        }
        log.tick(shard.replication(), from -> {
            try {
                return shard.logBytesFrom(from);
            } catch (IOException e) {
                throw new UncheckedIOException("could not see how long the log is", e);
            }
        }, now);
    }

    // ---- links ----

    @Subscribe(capacity = MAILBOX)
    public void link(LinkState state) {
        if (alone()) {
            return;
        }
        String name = state.runtime();
        if (state.state().equals(LinkState.CONNECTED) && name.startsWith(BELOW + "-")) {
            Peer peer = Peer.at(BELOW, Integer.parseInt(name.substring(BELOW.length() + 1)));
            Link l = new Link(peer);
            l.nonce = entropy.bytes(PeerKey.NONCE);
            links.put(name, l);
            hellos.send(peer, new PeerHello(seq.incrementAndGet(), forming.getMostSignificantBits(),
                    forming.getLeastSignificantBits(), as.self(), l.nonce));
        } else if (!state.state().equals(LinkState.CONNECTED) && !state.state().equals(LinkState.CONNECTING)) {
            Link l = links.remove(name);
            if (l != null && l.number != 0 && routes.remove(l.number, l.peer)) {
                ReplicaLog.Other o = others.get(l.number);
                o.linked = false;
                o.heardAt = millis();
            }
            if (state.state().equals(LinkState.REFUSED) && name.startsWith(BELOW + "-")) {
                log.link(name, "replica " + as.self() + " was refused by the one at " + name + " (of"
                        + " connect.below.addresses, counted from 0): " + state.why(), millis());
            }
        }
    }

    /**
     * The link that {@code peer} is, if it is one between replicas; {@code null} for a peer of any other end, such as a
     * client's, whatever it sends.
     */
    private Link link(Peer peer) {
        if (alone() || !peer.end().equals(PEERS) && !peer.end().equals(BELOW)) {
            return null;
        }
        return links.computeIfAbsent(peer.name(), n -> new Link(peer));
    }

    private PeerKey.Side side(byte[] nonce) {
        return new PeerKey.Side(forming, as.self(), nonce);
    }

    @Subscribe(capacity = MAILBOX)
    public void hello(PeerHello h, Peer from) {
        Link l = link(from);
        if (l == null || l.opened || l.nonce != null) {
            return;
        }
        l.nonce = entropy.bytes(PeerKey.NONCE);
        l.other = new PeerKey.Side(new UUID(h.formingHigh(), h.formingLow()), h.from(), h.nonce());
        challenges.send(from, new PeerChallenge(seq.incrementAndGet(), forming.getMostSignificantBits(),
                forming.getLeastSignificantBits(), as.self(), l.nonce, key.proof(false, l.other, side(l.nonce))));
    }

    @Subscribe(capacity = MAILBOX)
    public void challenge(PeerChallenge c, Peer from) {
        Link l = link(from);
        if (l == null || !l.opened || l.nonce == null || l.other != null) {
            return;
        }
        l.other = new PeerKey.Side(new UUID(c.formingHigh(), c.formingLow()), c.from(), c.nonce());
        if (!key.proves(c.proof(), false, side(l.nonce), l.other)) {
            noKey(l);
            return;
        }
        // It is told who this is even if it is not wanted, so that it says so too.
        proofs.send(from, new PeerProof(seq.incrementAndGet(), key.proof(true, side(l.nonce), l.other)));
        proved(l);
    }

    @Subscribe(capacity = MAILBOX)
    public void proof(PeerProof p, Peer from) {
        Link l = link(from);
        if (l == null || l.opened || l.other == null || l.number != 0) {
            return;
        }
        if (!key.proves(p.proof(), true, l.other, side(l.nonce))) {
            noKey(l);
            return;
        }
        proved(l);
    }

    private void noKey(Link l) {
        log.link(l.peer.end(), "whoever is at the other end of " + l.peer + ", and calls itself replica "
                + l.other.number() + ", does not have this one's key, so it is not heard. Every replica's"
                + " knowledge.replica.key.file must hold the same text", millis());
        hellos.close(l.peer);
    }

    /** The other side has the key. Whether it is one of these replicas, and another than this one, is left. */
    private void proved(Link l) {
        int n = l.other.number();
        if (!l.other.forming().equals(forming)) {
            log.link("forming " + n, "a replica " + n + " of another forming, " + l.other.forming() + ", is refused: this"
                    + " one is replica " + as.self() + " of " + forming + ". One of the two is left from before the"
                    + " replicas were last formed, and must not run with the others. Give it a copy of the others'"
                    + " directory as it was formed, or leave it off." + ReplicaStarter.TOOL, millis());
            hellos.close(l.peer);
            return;
        }
        if (n == as.self() || !as.members().contains(n)) {
            log.link("number " + n, "a second replica " + n + " is refused, by replica " + as.self() + " of "
                    + as.members() + ": two directories have the same number, or an address of"
                    + " connect.below.addresses leads back here. Each copy is to be given its own with --replicas=adopt,"
                    + " once, before it is started", millis());
            hellos.close(l.peer);
            return;
        }
        l.number = n;
        routes.put(n, l.peer);                  // a new link takes an old one's place: the old one may not know it is dead
        ReplicaLog.Other o = others.get(n);
        o.linked = true;
        o.heardAt = millis();
        log.linked(n);
        soon();
    }

    // ---- what the others say ----

    /** Keeps {@code m} for the step, if it comes from who it says it does. */
    private void heard(Peer from, PeerMessage m) {
        Link l = link(from);
        if (l == null || l.number == 0 || m.from() != l.number || m.to() != as.self()) {
            return;
        }
        others.get(l.number).heardAt = millis();
        heard.add(m);
        soon();
    }

    @Subscribe(capacity = MAILBOX)
    public void askVote(PeerAskVote m, Peer from) {
        heard(from, new PeerMessage.Core(new Message.AskVote(m.from(), m.to(), m.term(), m.trial(), m.lastIndex(),
                m.lastTerm())));
    }

    @Subscribe(capacity = MAILBOX)
    public void voted(PeerVoted m, Peer from) {
        heard(from, new PeerMessage.Core(new Message.Voted(m.from(), m.to(), m.term(), m.trial(), m.granted())));
    }

    @Subscribe(capacity = MAILBOX)
    public void append(PeerAppend m, Peer from) {
        List<Entry> entries = new ArrayList<>(m.entries().size());
        long index = m.prevIndex();
        for (PeerEntry e : m.entries()) {
            entries.add(new Entry(++index, e.term(), e.type(), e.payload()));
        }
        heard(from, new PeerMessage.Core(new Message.Append(m.from(), m.to(), m.term(), m.prevIndex(), m.prevTerm(),
                m.committed(), entries)));
    }

    @Subscribe(capacity = MAILBOX)
    public void appended(PeerAppended m, Peer from) {
        heard(from, new PeerMessage.Core(new Message.Appended(m.from(), m.to(), m.term(), m.matches(), m.prev(),
                m.index())));
    }

    @Subscribe(capacity = MAILBOX)
    public void standNow(PeerStandNow m, Peer from) {
        heard(from, new PeerMessage.Core(new Message.StandNow(m.from(), m.to(), m.term())));
    }

    @Subscribe(capacity = MAILBOX)
    public void offer(PeerOffer m, Peer from) {
        heard(from, new PeerMessage.Offer(m.from(), m.to(), m.copy(), m.index(), m.term(),
                new Timestamp(m.leaseWall(), m.leaseLogical()), m.sizes()));
    }

    @Subscribe(capacity = MAILBOX)
    public void askPiece(PeerAskPiece m, Peer from) {
        heard(from, new PeerMessage.Ask(m.from(), m.to(), m.copy(), m.file(), m.offset()));
    }

    @Subscribe(capacity = MAILBOX)
    public void piece(PeerPiece m, Peer from) {
        heard(from, new PeerMessage.Piece(m.from(), m.to(), m.copy(), m.file(), m.offset(), m.bytes()));
    }

    @Subscribe(capacity = MAILBOX)
    public void ping(PeerPing p, Peer from) {
        Link l = link(from);
        if (l == null || l.number == 0) {
            return;
        }
        // Asked once a second by each of the others, and the figure begins anew when it is read: so it is added here.
        forced[second] = Math.max(forced[second], shard.slowestForce());
        pongs.send(from, new PeerPong(seq.incrementAndGet(), p.sent(), shard.settings().clock().nowMicros(),
                Arrays.stream(forced).max().orElse(0), log.paused(millis())));
    }

    @Subscribe(capacity = MAILBOX)
    public void pong(PeerPong p, Peer from) {
        Link l = link(from);
        if (l == null || l.number == 0) {
            return;
        }
        long now = millis();
        ReplicaLog.Other o = others.get(l.number);
        o.heardAt = now;
        // Its clock is read half the way back ago, as far as anyone can tell.
        o.answered(now, Math.max(0, System.nanoTime() / 1_000 - p.sent()), p.clock(),
                shard.settings().clock().nowMicros(), p.forced(), p.paused());
    }

    // ---- what it says to them ----

    /** Sends {@code m}, or drops it if there is no link. Called by this daemon's thread and by the sequencer's. */
    private void send(PeerMessage m) {
        Peer to = routes.get(m.to());
        if (to == null) {
            return;
        }
        long n = seq.incrementAndGet();
        switch (m) {
            case PeerMessage.Core(Message.AskVote a) -> askVotes.send(to, new PeerAskVote(n, a.from(), a.to(), a.term(),
                    a.trial(), a.lastIndex(), a.lastTerm()));
            case PeerMessage.Core(Message.Voted v) -> voteds.send(to, new PeerVoted(n, v.from(), v.to(), v.term(),
                    v.trial(), v.granted()));
            case PeerMessage.Core(Message.Append a) -> appends.send(to, new PeerAppend(n, a.from(), a.to(), a.term(),
                    a.prevIndex(), a.prevTerm(), a.committed(), a.entries().stream()
                    .map(e -> new PeerEntry(e.term(), e.type(), e.payload())).toList()));
            case PeerMessage.Core(Message.Appended a) -> appendeds.send(to, new PeerAppended(n, a.from(), a.to(),
                    a.term(), a.matches(), a.prev(), a.index()));
            case PeerMessage.Core(Message.StandNow s) -> standNows.send(to, new PeerStandNow(n, s.from(), s.to(),
                    s.term()));
            case PeerMessage.Offer o -> offers.send(to, new PeerOffer(n, o.from(), o.to(), o.copy(), o.index(), o.term(),
                    o.lease().wallMicros(), o.lease().logical(), o.sizes()));
            case PeerMessage.Ask a -> askPieces.send(to, new PeerAskPiece(n, a.from(), a.to(), a.copy(), a.file(),
                    a.offset()));
            case PeerMessage.Piece p -> pieces.send(to, new PeerPiece(n, p.from(), p.to(), p.copy(), p.file(),
                    p.offset(), p.bytes()));
        }
    }
}
