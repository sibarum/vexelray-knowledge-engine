package dev.vexelray.knowledge.wire;

import java.util.List;

/**
 * The protocol between a client and the server (slice 5 plan §6.1): what crosses the link each way, and the sizes it
 * keeps to.
 *
 * <p><b>Sizes (G4).</b> The runtime sends a message over TCP or UDS in one frame of at most {@link #MAX_FRAME} bytes,
 * and refuses a larger one as it is sent, keeping the link up; the in-VM link has no limit. Nothing is fragmented. So
 * every message here is bounded below a frame:
 * <ul>
 *   <li>A row is written in one commit, whose log record is at most 16 MiB ({@code LogConfig.DEFAULT}), so a stored
 *   row, a micro-commit's write set and a feed's commit are each under it.</li>
 *   <li>A {@link Page} holds at most the rows asked for ({@link #PAGE_ROWS} by default, C-14) and stops once its rows
 *   pass {@link #PAGE_BYTES}, always holding at least one. A page of a thousand 16 MiB rows would not fit a frame; a
 *   page is therefore at most {@code PAGE_BYTES} and one row, well under {@code MAX_FRAME}.</li>
 *   <li>A {@link WorkList} stops once its sources pass {@code PAGE_BYTES}, as a page does.</li>
 *   <li>Definitions, plans, IR and outcomes are small. A query whose IR or output row is over a frame by itself is
 *   refused, as the runtime refuses any message too large.</li>
 * </ul>
 */
public final class Wire {

    /**
     * The largest frame the runtime sends over TCP or UDS: its {@code Link.MAX_FRAME}, written here rather than named,
     * so this module needs only the runtime's annotations. {@code WireTest} checks a worst-case page against it.
     */
    public static final int MAX_FRAME = 64 << 20;

    /** The rows a page holds by default ({@code knowledge.client.page}, C-14). */
    public static final int PAGE_ROWS = 1_000;

    /** A page stops once its rows pass this many bytes, so a page of large rows still fits a frame (G4). */
    public static final int PAGE_BYTES = 16 << 20;

    /** What a client sends: requests, each with a request id and a deadline. BACKWARD (C-15). */
    public static final List<Class<? extends Record>> UP = List.of(Begin.class, Get.class, Scan.class, ScanIndex.class, ScanUnder.class, Insert.class, Update.class, Delete.class, Embed.class,
            Unembed.class, Vector.class, SpaceAt.class, Query.class, Explain.class, NextPage.class, CloseCursor.class, Commit.class,
            Abandon.class, Alter.class, Register.class, Describe.class, Ids.class, Subscribe.class, Unsubscribe.class,
            Stream.class, Reparent.class, Snapshot.class, Settle.class, Hello.class, Proof.class, Secure.class,
            Inspect.class, ReadAudit.class, Priorities.class, EndPriority.class, TakeWork.class, AskCoverage.class,
            AskReplicas.class, Received.class, Leave.class, HandOver.class);

    /** What a server sends: replies, each naming its request, and feed records. FULL (C-15). */
    public static final List<Class<? extends Record>> DOWN = List.of(Challenge.class, Welcome.class, Done.class,
            Began.class, Got.class, Inserted.class, Page.class, Planned.class, VectorFound.class, Ended.class,
            Described.class, IdBlock.class, Streamed.class, Refused.class, Changes.class, Watermark.class, FeedLost.class,
            Inspected.class, Audited.class, PriorityList.class, WorkList.class, CoverageFound.class,
            ReplicaList.class);

    /**
     * What the replicas of a shard say to each other, both ways, on an end of their own (slice 7 plan N-14). FULL, so
     * that they can be brought to another build one at a time.
     */
    public static final List<Class<? extends Record>> PEERS = List.of(PeerHello.class, PeerChallenge.class,
            PeerProof.class, PeerAskVote.class, PeerVoted.class, PeerAppend.class, PeerAppended.class,
            PeerStandNow.class, PeerOffer.class, PeerAskPiece.class, PeerPiece.class, PeerPing.class, PeerPong.class);

    private Wire() {
    }

    /** What a reply without rows is counted as by {@link #weight}. */
    public static final int SMALL = 64;

    /** About how many bytes a reply holds: its rows, which are all that can make one large. For what is kept. */
    public static long weight(Record reply) {
        return SMALL + switch (reply) {
            case Page p -> weight(p.rows()) + weight(p.fetchedRows());
            case Got g -> weight(g.row());
            case WorkList w -> w.work().stream().mapToLong(x -> weight(x.sources())).sum();
            case Audited a -> (long) SMALL * a.events().size();
            default -> 0;
        };
    }

    private static long weight(List<RowBytes> rows) {
        long n = 0;
        for (RowBytes r : rows) {
            n += weight(r);
        }
        return n;
    }

    private static long weight(RowBytes row) {
        return row == null ? 0 : row.types().length + row.row().length;
    }

    /**
     * How full a page is as rows are added to it: it is full at the rows asked for, or once past {@link #PAGE_BYTES}.
     * Not thread-safe.
     */
    public static final class PageFill {

        private final int rows;
        private int count;
        private long bytes;

        /** A page of at most {@code rows} rows; at least one, whatever is asked. */
        public PageFill(int rows) {
            this.rows = Math.max(1, rows);
        }

        /** Counts a row added, with its ID. */
        public void add(RowBytes row, byte[] id) {
            count++;
            bytes += row.types().length + row.row().length + id.length;
        }

        /** Whether the page takes no more rows. */
        public boolean full() {
            return count >= rows || bytes >= PAGE_BYTES;
        }

        /** The rows added. */
        public int count() {
            return count;
        }

        /** Their bytes, as counted. */
        public long bytes() {
            return bytes;
        }
    }
}
