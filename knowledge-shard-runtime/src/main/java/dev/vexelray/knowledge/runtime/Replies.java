package dev.vexelray.knowledge.runtime;

import dev.vexelray.knowledge.wire.Wire;
import dev.vexelray.runtime.link.Peer;
import dev.vexelray.runtime.link.PeerSender;

import java.util.List;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * One session's way to its client (slice 7 plan §6.6): the link its replies go by now, which requests it has heard, and,
 * if the session outlives its link, each reply until the client says it has had it. A client whose link dropped sends
 * again, by its number, each request it has no reply to. One not heard before is run; one that is answered is answered
 * the same again; one still being worked on is answered once, when it is done. So nothing is done twice.
 *
 * <p>Replies come from any thread, so this is thread-safe. A reply is sent outside its lock.
 */
final class Replies {

    /** A client keeps far below these: it says what it has had every 64 replies or so. */
    static final int MOST = 16_384;
    static final long MOST_BYTES = 128L << 20;

    private record Kept<T>(PeerSender<T> to, T message, long weight) {
        void send(Peer at) {
            to.send(at, message);
        }
    }

    private final TreeSet<Long> heard = new TreeSet<>();
    private final TreeMap<Long, Kept<?>> kept = new TreeMap<>();
    private long below;
    private long bytes;
    private boolean keeps;
    private Peer at;

    Replies(Peer at) {
        this.at = at;
    }

    /** From now on, keeps each reply until {@link #received}. */
    synchronized void keep() {
        keeps = true;
    }

    /** Whether it can go on by another link: it was asked to keep its replies, and they were not too many. */
    synchronized boolean keeps() {
        return keeps;
    }

    /** The link it goes by, or null while its client is away. */
    synchronized Peer at() {
        return at;
    }

    /** Goes by {@code peer} from now on, or by nothing if null. */
    synchronized void at(Peer peer) {
        at = peer;
    }

    /**
     * Request {@code id} came: whether it is to be done. If not, it came before, and is answered again here if it has
     * been answered.
     */
    boolean fresh(long id) {
        Kept<?> again;
        Peer to;
        synchronized (this) {
            if (!keeps) {
                return true;
            }
            if (id < below) {
                return false;                       // its client has had the reply
            }
            if (heard.add(id)) {
                return true;
            }
            again = kept.get(id);
            to = at;
        }
        if (again != null && to != null) {
            again.send(to);
        }
        return false;
    }

    /** Answers request {@code id}. */
    <T> void send(PeerSender<T> by, long id, T message) {
        Peer to;
        synchronized (this) {
            if (keeps && id >= below) {
                Kept<T> k = new Kept<>(by, message, message instanceof Record r ? Wire.weight(r) : Wire.SMALL);
                Kept<?> was = kept.put(id, k);
                bytes += k.weight() - (was == null ? 0 : was.weight());
                if (kept.size() > MOST || bytes > MOST_BYTES) {
                    forget();
                }
            }
            to = at;
        }
        if (to != null) {
            by.send(to, message);
        }
    }

    /** The client has had the reply to each request below {@code all}, and to each of {@code more}. */
    synchronized void received(long all, List<Long> more) {
        for (Long id : more) {
            Kept<?> k = kept.remove(id);
            bytes -= k == null ? 0 : k.weight();
        }
        below = Math.max(below, all);
        heard.headSet(below).clear();
        var had = kept.headMap(below);
        had.values().forEach(k -> bytes -= k.weight());
        had.clear();
    }

    /** How many replies it keeps now. */
    synchronized int kept() {
        return kept.size();
    }

    /** Keeps no more: the session ends with its link again. */
    private void forget() {
        keeps = false;
        kept.clear();
        heard.clear();
        bytes = 0;
    }
}
